package strictjson

import "testing"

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
