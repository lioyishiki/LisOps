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
