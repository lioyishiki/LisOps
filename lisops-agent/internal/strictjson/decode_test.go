package strictjson

import (
	"encoding/json"
	"strings"
	"testing"
)

// TestRejectsAmbiguousJSON 验证重复键、尾随 JSON、残缺输入与非法编码均被拒绝，合法嵌套可通过。
func TestRejectsAmbiguousJSON(t *testing.T) {
	for _, encoded := range []string{`{"name":1,"name":2}`, `{"payload":{"a":1,"a":2}}`, `{"a":1} {}`, `{"a":`, string([]byte{'"', 255, '"'})} {
		if Validate([]byte(encoded)) == nil {
			t.Fatalf("accepted invalid JSON %q", encoded)
		}
	}
	if Validate([]byte(`{"a":[{},1,true,null,"text"]}`)) != nil {
		t.Fatal("valid nested JSON rejected")
	}
}

// TestLibraryBoundaryConstraints 验证库之外的 UTF-8、深度边界及 RawMessage 内重复键仍受约束。
func TestLibraryBoundaryConstraints(t *testing.T) {
	if err := Validate([]byte(strings.Repeat("[", 32) + "0" + strings.Repeat("]", 32))); err != nil {
		t.Fatal("depth 32 rejected", err)
	}
	if Validate([]byte(strings.Repeat("[", 33)+"0"+strings.Repeat("]", 33))) == nil {
		t.Fatal("depth 33 accepted")
	}
	var document struct {
		Payload json.RawMessage `json:"payload"`
	}
	for _, encoded := range [][]byte{[]byte(`{"payload":{"name":1,"na\u006de":2}}`), []byte{'{', '"', 'p', 'a', 'y', 'l', 'o', 'a', 'd', '"', ':', '"', 255, '"', '}'}} {
		if Decode(encoded, &document) == nil {
			t.Fatal("unsafe raw payload accepted")
		}
	}
}

// TestRejectsNestedCaseAndUnknownProperties 验证结构、数组及 map 内对象的属性大小写均精确匹配。
func TestRejectsNestedCaseAndUnknownProperties(t *testing.T) {
	type child struct {
		Name string `json:"name"`
	}
	type document struct {
		Child    child            `json:"child"`
		Children []child          `json:"children"`
		Entries  map[string]child `json:"entries"`
	}
	for _, encoded := range []string{`{"child":{"Name":"wrong-case"}}`, `{"children":[{"extra":"unknown"}]}`, `{"entries":{"approved":{"NAME":"wrong-case"}}}`} {
		var value document
		if Decode([]byte(encoded), &value) == nil {
			t.Fatal("nested invalid property accepted", encoded)
		}
	}
	var value document
	if err := Decode([]byte(`{"child":{"name":"ok"},"children":[{"name":"ok"}],"entries":{"approved":{"name":"ok"}}}`), &value); err != nil {
		t.Fatal(err)
	}
}
