package mobile

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/session/v1/sessionv1connect"
)

func verifyAndroidResolvePullRequestScoped(t *testing.T, core *Core, session *sessionv1.Session) {
	t.Helper()
	const (
		host  = "github.com"
		owner = "android-fixture"
		repo  = "session-info"
		num   = 137
		title = "Show the selected pull request"
		token = "android-fixture-not-a-credential"
		url   = "https://" + host + "/" + owner + "/" + repo + "/pull/137"
	)
	var lookups atomic.Int32
	provider := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		lookups.Add(1)
		var body struct {
			Query     string            `json:"query"`
			Variables map[string]string `json:"variables"`
		}
		if r.Method != http.MethodPost || r.Header.Get("Authorization") != "Bearer "+token ||
			json.NewDecoder(r.Body).Decode(&body) != nil || !strings.HasPrefix(body.Query, "query(") ||
			!strings.Contains(body.Query, "pullRequest(number: 137)") ||
			len(body.Variables) != 2 || body.Variables["o0"] != owner || body.Variables["n0"] != repo {
			t.Error("unexpected request to the isolated pull-request provider")
			http.Error(w, "unexpected request", http.StatusBadRequest)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		fmt.Fprintf(w, `{"data":{"r0":{"q0":{"number":%d,"url":%q,"title":%q,"state":"OPEN","baseRefName":"main","headRefName":"feature/session-info"}}}}`, num, url, title)
	}))
	t.Cleanup(provider.Close)
	t.Setenv("HERMESH_GITHUB_GRAPHQL_URL", provider.URL)
	t.Setenv("HERMESH_GITHUB_TEST_TOKEN", token)

	var status localv1.GetStatusResponse
	if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &status); err != nil {
		t.Fatal(err)
	}
	exact := &sessionv1.ResolvePullRequestsRequest{
		MachineId: session.GetMachineId(), SessionId: session.GetSessionId(),
		Refs: []*sessionv1.PullRequestRef{{Host: host, Owner: owner, Repo: repo, Number: num}},
	}
	invoke := func(t *testing.T, ownerID, deviceID string, req *sessionv1.ResolvePullRequestsRequest) ([]byte, string, string) {
		t.Helper()
		body, err := protojson.Marshal(req)
		if err != nil {
			t.Fatal(err)
		}
		scoped, err := json.Marshal(map[string]any{
			"ownerId": ownerID, "deviceKeyId": deviceID, "request": json.RawMessage(body),
		})
		if err != nil {
			t.Fatal(err)
		}
		return core.InvokeUnaryJSON(sessionv1connect.SessionServiceResolvePullRequestsProcedure+"Scoped", scoped, 10*time.Second)
	}
	for _, tc := range []struct {
		name, code string
		change     func(*string, *string, *sessionv1.ResolvePullRequestsRequest)
	}{
		{"WrongOwner", "failed_precondition", func(o, _ *string, _ *sessionv1.ResolvePullRequestsRequest) {
			*o = "o_" + strings.Repeat("z", 24)
		}},
		{"WrongDevice", "failed_precondition", func(_, d *string, _ *sessionv1.ResolvePullRequestsRequest) {
			*d = strings.Repeat("z", 52)
		}},
		{"WrongMachine", "failed_precondition", func(_, _ *string, req *sessionv1.ResolvePullRequestsRequest) {
			req.MachineId = "m_" + strings.Repeat("z", 24)
		}},
		{"MissingMachine", "invalid_argument", func(_, _ *string, req *sessionv1.ResolvePullRequestsRequest) {
			req.MachineId = ""
		}},
		{"MissingSession", "invalid_argument", func(_, _ *string, req *sessionv1.ResolvePullRequestsRequest) {
			req.SessionId = ""
		}},
		{"MissingRefs", "invalid_argument", func(_, _ *string, req *sessionv1.ResolvePullRequestsRequest) {
			req.Refs = nil
		}},
		{"ExtraRef", "invalid_argument", func(_, _ *string, req *sessionv1.ResolvePullRequestsRequest) {
			req.Refs = append(req.Refs, &sessionv1.PullRequestRef{Host: host, Owner: owner, Repo: repo, Number: num + 1})
		}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ownerID, deviceID := status.GetOwnerId(), status.GetDeviceKeyId()
			req := proto.CloneOf(exact)
			tc.change(&ownerID, &deviceID, req)
			body, code, detail := invoke(t, ownerID, deviceID, req)
			if code != tc.code || len(body) != 0 {
				t.Fatalf("got code %q (%s) with %d body bytes; want %q", code, detail, len(body), tc.code)
			}
		})
	}
	if got := lookups.Load(); got != 0 {
		t.Fatalf("rejected requests reached the provider %d times", got)
	}

	body, code, detail := invoke(t, status.GetOwnerId(), status.GetDeviceKeyId(), exact)
	if code != "" {
		t.Fatalf("read from the session's machine: %s: %s", code, detail)
	}
	var response sessionv1.ResolvePullRequestsResponse
	if err := protojson.Unmarshal(body, &response); err != nil {
		t.Fatal(err)
	}
	if got := lookups.Load(); got != 1 || len(response.GetPullRequests()) != 1 {
		t.Fatalf("expected exactly one provider lookup and response, got %d calls and %v", got, &response)
	}
	pr := response.GetPullRequests()[0]
	if !pr.GetFound() || pr.GetHost() != host || pr.GetOwner() != owner || pr.GetRepo() != repo ||
		pr.GetNumber() != num || pr.GetUrl() != url || pr.GetTitle() != title ||
		pr.GetState() != sessionv1.PullRequestState_PULL_REQUEST_STATE_OPEN ||
		pr.GetBaseRef() != "main" || pr.GetHeadRef() != "feature/session-info" {
		t.Fatalf("Android did not receive the exact selected pull request: %v", pr)
	}
}
