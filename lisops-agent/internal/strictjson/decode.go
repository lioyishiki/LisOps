// Package strictjson 在协议边界拒绝重复键、未知字段及不符合模型的 JSON 内容。
package strictjson

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"unicode/utf8"

	kjson "sigs.k8s.io/json"
)

// Decode 使用成熟严格解析器检查精确字段名、重复键和未知字段。
// target 必须是非空目标指针；失败时对象可能已部分填充，调用方不得使用。
func Decode(encoded []byte, target any) error {
	if err := Validate(encoded); err != nil {
		return err
	}
	strictErrors, err := kjson.UnmarshalStrict(encoded, target)
	if err != nil || len(strictErrors) != 0 {
		return errors.New("invalid JSON fields")
	}
	return nil
}

// Validate 拒绝无效 UTF-8、重复键、过深嵌套及尾随内容，不检查业务字段白名单。
func Validate(encoded []byte) error {
	if err := validateBoundary(encoded); err != nil {
		return err
	}
	var document any
	strictErrors, err := kjson.UnmarshalStrict(encoded, &document, kjson.DisallowDuplicateFields)
	if err != nil || len(strictErrors) != 0 {
		return errors.New("invalid JSON")
	}
	return nil
}

// validateBoundary 补充库默认行为未提供的 UTF-8 拒绝和项目深度上限。
func validateBoundary(encoded []byte) error {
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

// consume 只约束语法与深度，重复键和精确字段匹配统一交给严格解析器。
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
	return consumeMembers(decoder, delimiter, depth)
}

// consumeMembers 保留对象与数组的相同深度定义，字段合法性继续由标准解析器检查。
func consumeMembers(decoder *json.Decoder, delimiter json.Delim, depth int) error {
	for decoder.More() {
		if delimiter == '{' {
			if _, err := decoder.Token(); err != nil {
				return errors.New("invalid JSON property")
			}
		}
		if err := consume(decoder, depth+1); err != nil {
			return err
		}
	}
	_, err := decoder.Token()
	return err
}
