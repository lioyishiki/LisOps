// Package strictjson 在协议边界拒绝重复键、未知字段及不符合模型的 JSON 内容。
package strictjson

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"reflect"
	"strings"
	"unicode/utf8"
)

// Decode 先拒绝重复键和大小写歧义，再按类型模型解码并拒绝未知字段。
//
// target 必须是指向结构体的非空指针；所有受控对象属性名逐字匹配 JSON 标签。
// 成功时将内容写入 target 并返回 nil；失败时 target 可能已部分填充，调用方不得使用。
func Decode(encoded []byte, target any) error {
	if err := Validate(encoded); err != nil {
		return err
	}
	if err := exactPropertyNames(encoded, reflect.TypeOf(target).Elem()); err != nil {
		return err
	}
	decoder := json.NewDecoder(bytes.NewReader(encoded))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(target); err != nil {
		return errors.New("invalid JSON fields")
	}
	return nil
}

// exactPropertyNames 按 JSON 标签逐字匹配属性名，避免标准解码器接受不同大小写的同义键。
func exactPropertyNames(encoded []byte, model reflect.Type) error {
	for model.Kind() == reflect.Pointer {
		model = model.Elem()
	}
	if reflect.PointerTo(model).Implements(reflect.TypeOf((*json.Unmarshaler)(nil)).Elem()) {
		return nil
	}
	if string(encoded) == "null" {
		return nil
	}
	switch model.Kind() {
	case reflect.Slice, reflect.Array:
		return exactArrayProperties(encoded, model.Elem())
	case reflect.Map:
		return exactMapProperties(encoded, model.Elem())
	case reflect.Struct:
		return exactStructProperties(encoded, model)
	}
	return nil
}

// exactArrayProperties 对数组中每个类型化对象递归核对精确属性名。
func exactArrayProperties(encoded []byte, memberType reflect.Type) error {
	var members []json.RawMessage
	if json.Unmarshal(encoded, &members) != nil {
		return errors.New("JSON array required")
	}
	for _, member := range members {
		if err := exactPropertyNames(member, memberType); err != nil {
			return err
		}
	}
	return nil
}

// exactMapProperties 保留业务允许的映射键，但核对映射中的受控对象类型。
func exactMapProperties(encoded []byte, memberType reflect.Type) error {
	var properties map[string]json.RawMessage
	if json.Unmarshal(encoded, &properties) != nil {
		return errors.New("JSON object required")
	}
	for _, member := range properties {
		if err := exactPropertyNames(member, memberType); err != nil {
			return err
		}
	}
	return nil
}

// exactStructProperties 只接受当前声明的精确 JSON 标签并继续检查嵌套结构。
func exactStructProperties(encoded []byte, model reflect.Type) error {
	var properties map[string]json.RawMessage
	if err := json.Unmarshal(encoded, &properties); err != nil {
		return errors.New("JSON object required")
	}
	allowed := make(map[string]reflect.Type)
	collectPropertyTypes(model, allowed)
	for name, member := range properties {
		fieldType, exists := allowed[name]
		if !exists {
			return errors.New("unknown JSON property")
		}
		if err := exactPropertyNames(member, fieldType); err != nil {
			return err
		}
	}
	return nil
}

// collectPropertyTypes 递归保留嵌入字段类型，嵌套受控对象也必须精确匹配 JSON 标签。
func collectPropertyTypes(model reflect.Type, names map[string]reflect.Type) {
	for index := 0; index < model.NumField(); index++ {
		field := model.Field(index)
		if field.Anonymous {
			collectPropertyTypes(field.Type, names)
			continue
		}
		name := strings.Split(field.Tag.Get("json"), ",")[0]
		if name != "" && name != "-" {
			names[name] = field.Type
		}
	}
}

// Validate 校验 UTF-8、重复键、嵌套深度及尾随内容，确保输入只有一个合法 JSON 值。
//
// encoded 是完整 JSON 字节；校验通过返回 nil，编码、语法或深度等约束失败返回错误。
// 本方法不检查业务模型和字段白名单，结构体解码应使用 Decode。
func Validate(encoded []byte) error {
	if !utf8.Valid(encoded) {
		return errors.New("invalid JSON encoding")
	}
	decoder := json.NewDecoder(bytes.NewReader(encoded))
	decoder.UseNumber()
	if err := consume(decoder, 0); err != nil {
		return err
	}
	if _, err := decoder.Token(); err != io.EOF {
		return errors.New("invalid trailing JSON")
	}
	return nil
}

// consume 递归消费 JSON 值，并以深度上限约束不可信输入的解析成本。
func consume(decoder *json.Decoder, depth int) error {
	if depth > 32 {
		return errors.New("JSON nesting exceeds limit")
	}
	token, err := decoder.Token()
	if err != nil {
		return errors.New("invalid JSON")
	}
	delimiter, compound := token.(json.Delim)
	if !compound {
		return nil
	}
	if delimiter == '{' {
		return consumeObject(decoder, depth)
	}
	if delimiter != '[' {
		return errors.New("invalid JSON delimiter")
	}
	for decoder.More() {
		if err := consume(decoder, depth+1); err != nil {
			return err
		}
	}
	_, err = decoder.Token()
	return err
}

// consumeObject 逐项记录对象键名并拒绝重复键，再递归校验属性值。
func consumeObject(decoder *json.Decoder, depth int) error {
	names := make(map[string]struct{})
	for decoder.More() {
		token, err := decoder.Token()
		if err != nil {
			return errors.New("invalid JSON object")
		}
		name, isName := token.(string)
		if !isName {
			return errors.New("invalid JSON property")
		}
		if _, exists := names[name]; exists {
			return errors.New("duplicate JSON property")
		}
		names[name] = struct{}{}
		if err := consume(decoder, depth+1); err != nil {
			return err
		}
	}
	_, err := decoder.Token()
	return err
}
