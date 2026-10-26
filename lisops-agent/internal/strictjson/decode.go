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

// Decode rejects duplicate names before decoding into a typed boundary model.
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

func exactPropertyNames(encoded []byte, model reflect.Type) error {
	var properties map[string]json.RawMessage
	if err := json.Unmarshal(encoded, &properties); err != nil {
		return errors.New("JSON object required")
	}
	allowed := make(map[string]bool)
	collectPropertyNames(model, allowed)
	for name := range properties {
		if !allowed[name] {
			return errors.New("unknown JSON property")
		}
	}
	return nil
}

func collectPropertyNames(model reflect.Type, names map[string]bool) {
	for index := 0; index < model.NumField(); index++ {
		field := model.Field(index)
		if field.Anonymous {
			collectPropertyNames(field.Type, names)
			continue
		}
		name := strings.Split(field.Tag.Get("json"), ",")[0]
		if name != "" && name != "-" {
			names[name] = true
		}
	}
}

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
