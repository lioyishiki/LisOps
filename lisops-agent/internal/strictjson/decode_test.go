package strictjson

import "testing"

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
