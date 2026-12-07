package mobile

import (
	"context"
	"encoding/json"
	"fmt"
	"os/exec"
	"slices"
	"strings"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	machinev1 "github.com/hermeshai/hermesh/gen/go/hermesh/machine/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

// Exercise the catalog, repository lookup and Android JSON StartSession payload
// through the same owner, paired relay and machine as the surrounding test.
func verifyAndroidStartOptions(t *testing.T, core *Core, machine string) {
	t.Helper()
	if _, err := exec.LookPath("git"); err != nil {
		t.Skip("start options fixture requires Git")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	defer cancel()
	repo, origin := t.TempDir(), t.TempDir()
	git := func(dir string, args ...string) string {
		t.Helper()
		cmd := exec.CommandContext(ctx, "git", args...)
		cmd.Dir = dir
		output, err := cmd.CombinedOutput()
		if err != nil {
			t.Fatalf("git %v: %v\n%s", args, err, output)
		}
		return strings.TrimSpace(string(output))
	}
	commit := func(message string) {
		t.Helper()
		git(repo, "-c", "user.name=Hermesh test", "-c", "user.email=test@example.invalid", "commit", "--allow-empty", "-m", message)
	}
	git(origin, "init", "--bare", "-b", "main")
	git(repo, "init", "-b", "main")
	commit("Baseline")
	base := git(repo, "rev-parse", "HEAD")
	git(repo, "switch", "-c", "topic")
	commit("Remote tip")
	tip := git(repo, "rev-parse", "HEAD")
	git(repo, "remote", "add", "origin", origin)
	git(repo, "push", "origin", "main", "topic")
	git(repo, "switch", "main")
	git(repo, "branch", "-f", "topic", base)
	git(repo, "update-ref", "-d", "refs/remotes/origin/topic")
	git(repo, "worktree", "add", "-b", "occupied", t.TempDir())

	const project = "start-options-fixture"
	if err := androidTestJSONCall(core, "AddProject", &localv1.AddProjectRequest{
		MachineId: machine, ProjectId: project, Path: repo, DefaultBaseRef: "main",
		Workspace: identityv1.Workspace_WORKSPACE_WORKTREE,
	}, &localv1.AddProjectResponse{}); err != nil {
		t.Fatal(err)
	}
	var refs machinev1.ListFoldersResponse
	if err := androidTestJSONCall(core, "ListMachineFolders", &localv1.ListMachineFoldersRequest{
		MachineId: machine, Path: repo,
	}, &refs); err != nil {
		t.Fatal(err)
	}
	if !refs.Repo || refs.Branch != "main" || refs.DefaultBranch != "main" ||
		!slices.Contains(refs.Branches, "topic") || !slices.Contains(refs.WorktreeBranches, "occupied") {
		t.Fatalf("Android did not receive the branch catalog: %v", &refs)
	}

	const svc = "/hermesh.session.v1.SessionService/"
	var phone localv1.GetStatusResponse
	if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &phone); err != nil {
		t.Fatal(err)
	}
	var catalog sessionv1.ListProvidersResponse
	if err := androidTestJSONCall(core, svc+"ListProviders", &sessionv1.ListProvidersRequest{
		MachineId: machine, ProjectId: project,
	}, &catalog); err != nil {
		t.Fatal(err)
	}
	advertised := false
	for _, provider := range catalog.Providers {
		if provider.InstanceId != "scripted" {
			continue
		}
		for _, model := range provider.Models {
			if model.Slug != "scripted-fast" {
				continue
			}
			for _, option := range model.OptionDescriptors {
				if option.Id == "effort" && option.Role == "reasoning" && option.Type == sessionv1.OptionDescriptorType_OPTION_DESCRIPTOR_TYPE_SELECT {
					advertised = slices.ContainsFunc(option.Choices, func(choice *sessionv1.OptionChoice) bool {
						return choice.Id == "high"
					})
				}
			}
		}
	}
	if !advertised {
		t.Fatal("the host did not advertise the selected reasoning option")
	}

	start := func(t *testing.T, command, workspace string) *sessionv1.SessionProjection {
		t.Helper()
		body := []byte(fmt.Sprintf(`{"commandId":%q,"machineId":%q,"projectId":%q,
			"modelSelection":{"instanceId":"scripted","model":"scripted-fast","options":{"effort":{"stringValue":"high"}}},
			"workspace":%s,"runtimeMode":"RUNTIME_MODE_SUPERVISED","initialPrompt":"Read the project."}`,
			command, machine, project, workspace))
		envelope, err := json.Marshal(map[string]any{"ownerId": phone.GetOwnerId(), "deviceKeyId": phone.GetDeviceKeyId(),
			"request": json.RawMessage(body)})
		if err != nil {
			t.Fatal(err)
		}
		data, code, message := core.InvokeUnaryJSON(svc+"StartSessionScoped", envelope, 15*time.Second)
		if code != "" {
			t.Fatalf("StartSession: %s: %s", code, message)
		}
		var reply sessionv1.StartSessionResponse
		if err := protojson.Unmarshal(data, &reply); err != nil {
			t.Fatal(err)
		}
		session := reply.GetSession()
		if session.GetSessionId() == "" || session.GetModelSelection().GetOptions()["effort"].GetStringValue() != "high" {
			t.Fatalf("selected effort did not reach the session: %v", session)
		}
		for {
			var latest sessionv1.GetSessionResponse
			if err := androidTestJSONCall(core, svc+"GetSession", &sessionv1.GetSessionRequest{
				MachineId: machine, SessionId: session.SessionId, Compact: true,
			}, &latest); err != nil {
				t.Fatal(err)
			}
			if current := latest.GetProjection().GetSession(); !latest.FromCache && current.GetProgress().GetTurnCount() > 0 &&
				(current.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE || current.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_CRASHED) {
				return latest.GetProjection()
			}
			select {
			case <-ctx.Done():
				t.Fatalf("session did not finish its first turn: %v", &latest)
			case <-time.After(50 * time.Millisecond):
			}
		}
	}
	startOK := func(t *testing.T, command, workspace string) *sessionv1.Session {
		t.Helper()
		result := start(t, command, workspace)
		if result.GetSession().GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE {
			t.Fatalf("session failed to start: %v", result)
		}
		return result.GetSession()
	}

	tree := startOK(t, "android-start-remote", `{"mode":"WORKSPACE_WORKTREE","baseRef":"topic","fromRemote":true}`)
	strategy := tree.GetWorkspaceStrategy()
	worktree := strategy.GetWorktreePath()
	if worktree == "" || worktree == repo || !strategy.GetFromRemote() || strategy.GetBaseRef() != "origin/topic" ||
		git(worktree, "rev-parse", "HEAD") != tip || git(repo, "branch", "--show-current") != "main" {
		t.Fatalf("worktree did not fetch the remote tip while leaving the project checkout intact: %v", strategy)
	}
	inPlace := startOK(t, "android-start-in-place", `{"mode":"WORKSPACE_IN_PLACE","branch":"topic"}`)
	strategy = inPlace.GetWorkspaceStrategy()
	if strategy.GetWorktreePath() != "" || strategy.GetBaseRef() != "" || strategy.GetFromRemote() ||
		strategy.GetBranch() != "topic" || git(repo, "branch", "--show-current") != "topic" ||
		git(repo, "rev-parse", "HEAD") != base {
		t.Fatalf("in-place start did not switch to the existing local branch: %v", strategy)
	}
	t.Run("ModelSettings", func(t *testing.T) {
		verifyAndroidSessionModel(t, core, inPlace)
	})
	t.Run("SessionMode", func(t *testing.T) {
		verifyAndroidSessionMode(t, core, inPlace)
	})
	t.Run("ArchiveGrace", func(t *testing.T) {
		verifyAndroidArchiveGrace(t, core, machine, tree.SessionId, worktree)
	})
	t.Run("ManualCleanRelease", func(t *testing.T) {
		selected := startOK(t, "android-clean-release", `{"mode":"WORKSPACE_WORKTREE","baseRef":"main"}`)
		verifyAndroidCleanWorktreeRelease(t, core, machine, repo, selected, git)
	})
	t.Run("RememberedWorkspace", func(t *testing.T) {
		// An in-place branch override is one-shot. If the user later switches the
		// checkout on the computer, starting in-place again leaves it there.
		git(repo, "switch", "-c", "android-other-checkout")
		commit("New checkout state")
		checkout := git(repo, "rev-parse", "HEAD")
		next := startOK(t, "android-start-in-place-again", `{"mode":"WORKSPACE_IN_PLACE"}`).GetWorkspaceStrategy()
		if next.GetBranch() != "android-other-checkout" || next.GetWorktreePath() != "" ||
			next.GetBaseRef() != "" || next.GetFromRemote() || git(repo, "rev-parse", "HEAD") != checkout {
			t.Fatalf("an in-place start without a checkout override switched branches: %v", next)
		}

		// The same literal base can resolve to different commits. Without the
		// remote option, a worktree uses the existing local topic even though
		// the earlier session fetched a newer origin/topic.
		local := startOK(t, "android-start-local-topic", `{"mode":"WORKSPACE_WORKTREE","baseRef":"topic"}`).GetWorkspaceStrategy()
		if local.GetWorktreePath() == "" || local.GetWorktreePath() == worktree ||
			local.GetFromRemote() || local.GetBaseRef() != "topic" ||
			git(local.GetWorktreePath(), "rev-parse", "HEAD") != base ||
			git(repo, "rev-parse", "refs/remotes/origin/topic") != tip {
			t.Fatalf("the local base was replaced by the previous fetched tip: %v", local)
		}

		fallback := startOK(t, "android-start-project-default-base", `{"mode":"WORKSPACE_WORKTREE"}`).GetWorkspaceStrategy()
		if fallback.GetWorktreePath() == "" || fallback.GetFromRemote() || fallback.GetBaseRef() != "main" ||
			git(fallback.GetWorktreePath(), "rev-parse", "HEAD") != git(repo, "rev-parse", "refs/heads/main") ||
			git(repo, "rev-parse", "HEAD") != checkout || git(repo, "branch", "--show-current") != "android-other-checkout" {
			t.Fatalf("without a base override the worktree should follow the project's configured base: %v", fallback)
		}

		// The user chose the existing local topic, but it disappeared before
		// replay. Git must not create a new local branch from origin/topic.
		git(repo, "branch", "-D", "topic")
		git(repo, "config", "checkout.guess", "true")
		missing := start(t, "android-start-missing-local-branch", `{"mode":"WORKSPACE_IN_PLACE","branch":"topic"}`)
		if missing.GetSession().GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_CRASHED ||
			!slices.ContainsFunc(missing.GetRuns(), func(run *sessionv1.Run) bool {
				return run.GetStatus() == sessionv1.RunStatus_RUN_STATUS_FAILED && run.GetErrorCode() == "workspace_error" &&
					strings.Contains(run.GetErrorMessage(), "topic")
			}) ||
			git(repo, "for-each-ref", "--format=%(refname)", "refs/heads/topic") != "" ||
			git(repo, "rev-parse", "refs/remotes/origin/topic") != tip ||
			git(repo, "rev-parse", "HEAD") != checkout || git(repo, "branch", "--show-current") != "android-other-checkout" {
			t.Fatalf("a missing local checkout must fail visibly and leave both Git refs alone: %v", missing)
		}
	})
}
