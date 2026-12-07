package mobile

import (
	"fmt"
	"strings"
	"testing"
	"time"

	"github.com/hermeshai/hermesh/pkg/identity"
)

func TestAndroidHerMemoryClearRejectsRawOrUnscopedMutation(t *testing.T) {
	scope := fmt.Sprintf(`{"owner":%q,"device":%q,"machine":%q,"bot":"bot","session":"session","connection":"connection"`,
		identity.OwnerID([]byte("owner")), strings.Repeat("a", 52), identity.MachineID([]byte("machine")))
	token := `,"token":"` + strings.Repeat("1", 64) + `"`
	c := &Core{}
	for _, tc := range []struct{ method, suffix, want string }{
		{"AndroidPrepareHerMemoryClear", `}`, "unavailable"},
		{"AndroidPrepareHerMemoryClear", token + `}`, "invalid_argument"},
		{"AndroidPrepareHerMemoryClear", `,"token":null}`, "invalid_argument"},
		{"AndroidPrepareHerMemoryClear", `,"path":"/private/memory"}`, "invalid_argument"},
		{"AndroidCommitHerMemoryClear", token + `}`, "unavailable"},
		{"AndroidCommitHerMemoryClear", `}`, "invalid_argument"},
		{"AndroidCommitHerMemoryClear", `,"token":"not-a-review"}`, "invalid_argument"},
		{"AndroidCommitHerMemoryClear", token + `,"digest":"upstream"}`, "invalid_argument"},
		{"AndroidCommitHerMemoryClear", token + `,"method":"bots/memory_clear"}`, "invalid_argument"},
		{"AndroidCommitHerMemoryClear", token + `}{}`, "invalid_argument"},
	} {
		data, code, _ := c.InvokeUnaryJSON(tc.method, []byte(scope+tc.suffix), time.Second)
		if data != nil || code != tc.want {
			t.Errorf("%s: got %s, wanted %s", tc.method, code, tc.want)
		}
	}
}
