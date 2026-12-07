package mobile

import (
	"testing"
	"time"
)

func TestAndroidHerMemoryPageAcceptsOnlyLivePageScope(t *testing.T) {
	c := &Core{}
	const scope = `{"owner":"a","device":"b","machine":"c","bot":"d","session":"e","connection":"f","name":"page.md"`
	for _, raw := range []string{
		scope + `,"path":"/somewhere/page.md"}`,
		scope + `,"method":"files/read"}`,
		scope + `} {}`,
		`{"owner":"a","device":"b","machine":"c","bot":"d","session":"e","name":"page.md"}`,
	} {
		if _, code, _ := c.InvokeUnaryJSON("AndroidHerMemoryPage", []byte(raw), time.Second); code != "invalid_argument" {
			t.Fatalf("a missing stream or arbitrary path was accepted: %s", code)
		}
	}
	if _, code, _ := c.InvokeUnaryJSON("AndroidHerMemoryPage", []byte(scope+`}`), time.Second); code != "unavailable" {
		t.Fatalf("memory preview read during pause: %s", code)
	}
}
