package mobile

import (
	"strings"
	"testing"
	"time"
)

func TestAndroidHerModelProvidersAcceptsOnlyTrustedReadScope(t *testing.T) {
	c := &Core{}
	const scope = `{"owner":"a","device":"b","machine":"c","locale":"en"`
	for _, raw := range []string{
		scope + `,"method":"models/refresh"}`,
		scope + `,"api_key":"fixture"}`,
		scope + `,"url":"https://example.invalid"}`,
		scope + `} {}`,
	} {
		if _, code, _ := c.InvokeUnaryJSON("AndroidHerModelProviders", []byte(raw), time.Second); code != "invalid_argument" {
			t.Fatalf("model status accepted a caller-selected write or service: %s", code)
		}
	}
	if _, code, _ := c.InvokeUnaryJSON("AndroidHerModelProviders", []byte(scope+`}`), time.Second); code != "unavailable" {
		t.Fatalf("model status must fail while paused: %s", code)
	}
}

func TestAndroidHerSetModelVisibilityIsTypedAndScoped(t *testing.T) {
	c := &Core{}
	base := `{"owner":"a","device":"b","machine":"c","locale":"en","visibilityRef":"` + strings.Repeat("a", 64) + `"`
	for _, raw := range []string{
		base + `,"expectedShown":false}`,
		base + `,"expectedShown":null,"shown":false}`,
		base + `,"expectedShown":false,"shown":false}`,
		base + `,"expectedShown":"false","shown":true}`,
		base + `,"expectedShown":false,"shown":true,"model":"other/arbitrary"}`,
		base + `,"expectedShown":false,"shown":true,"method":"models/refresh"}`,
	} {
		if _, code, _ := c.InvokeUnaryJSON("AndroidHerSetModelVisibility", []byte(raw), time.Second); code != "invalid_argument" {
			t.Fatalf("visibility command allowed a missing, stale, or caller-selected method argument: %s", code)
		}
	}
	if _, code, _ := c.InvokeUnaryJSON("AndroidHerSetModelVisibility", []byte(base+`,"expectedShown":false,"shown":true}`), time.Second); code != "unavailable" {
		t.Fatalf("model visibility must fail while paused: %s", code)
	}
}
