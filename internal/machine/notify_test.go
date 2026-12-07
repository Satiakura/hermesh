package machine

import (
	"fmt"
	"strings"
	"testing"
	"time"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

// Notices the relay did not take wait per thread: the newest of a thread
// replaces the one waiting, a late older one does not; an answered
// question's notice is dropped; and no more than noticesKept threads wait,
// the oldest giving way.
func TestWaitingNotices(t *testing.T) {
	n := &Machine{}
	waiting := func(thread string) string {
		n.notices.mu.Lock()
		defer n.notices.mu.Unlock()
		return n.notices.waiting[thread].kind
	}
	base := time.Now()
	n.keepNotice("s_1", waitingNotice{at: base, kind: "question"})
	n.keepNotice("s_1", waitingNotice{at: base.Add(time.Second), kind: "turn_done"})
	n.keepNotice("s_1", waitingNotice{at: base.Add(-time.Second), kind: "session_started"}) // sent late
	if got := waiting("s_1"); got != "turn_done" {
		t.Fatalf("waiting for s_1: %q, want the newest (turn_done)", got)
	}

	n.keepNotice("s_2", waitingNotice{at: base, kind: "question"})
	n.dropWaitingNotice("s_1", "question") // not a question: stays
	n.dropWaitingNotice("s_2", "question")
	if waiting("s_1") != "turn_done" || waiting("s_2") != "" {
		t.Fatalf("after the answer: s_1 %q, s_2 %q", waiting("s_1"), waiting("s_2"))
	}

	for i := range noticesKept + 5 {
		n.keepNotice(fmt.Sprintf("t_%d", i), waitingNotice{at: base.Add(time.Duration(i+2) * time.Second), kind: "failure"})
	}
	n.notices.mu.Lock()
	count := len(n.notices.waiting)
	n.notices.mu.Unlock()
	if count != noticesKept {
		t.Fatalf("%d threads wait, want %d", count, noticesKept)
	}
	if waiting("s_1") != "" || waiting("t_0") != "" || waiting(fmt.Sprintf("t_%d", noticesKept+4)) != "failure" {
		t.Fatal("the oldest threads did not give way to the newest")
	}
}

func TestCleanNoticeTextAndSessionNotices(t *testing.T) {
	if got := cleanNoticeText("\n\n  \t \n", 720); got != "" {
		t.Fatalf("whitespace-only result must collapse to empty, got %q", got)
	}
	raw := "\n\n## 改动说明\n\n**已完成** [Canvas.tsx](file:///tmp/Canvas.tsx) 与 `gesture` 重构。\n\n```ts\nconst ok = true;\n```\n"
	want := "改动说明\n已完成 Canvas.tsx 与 gesture 重构。\nconst ok = true;"
	if got := cleanNoticeText(raw, 720); got != want {
		t.Fatalf("cleanNoticeText:\ngot:  %q\nwant: %q", got, want)
	}
	if got := cleanNoticeText("synthetic final reply", 720); got != "synthetic final reply" {
		t.Fatalf("plain text altered: %q", got)
	}
}

func TestAndroidCodingNoticeMarksOnlyExactUntrimmedRequest(t *testing.T) {
	const machine = "m_aaaaaaaaaaaaaaaaaaaaaaaa"
	const session, request, run = "s_aaaaaaaa_fixture", "req_fixture", "run_fixture"
	makeEvent := func() (*sessionv1.Session, *sessionv1.SessionEvent) {
		items := []*sessionv1.QuestionItem{{Id: "choice", Options: []*sessionv1.QuestionOption{{Label: "First"}}},
			{Id: "note1", Optional: true}, {Id: "note2", Optional: true}}
		q := &sessionv1.Question{QuestionId: request, Turn: 1, Items: items, LocalAnswerAvailable: true, ScopedQuickAnswerAvailable: true}
		sess := &sessionv1.Session{MachineId: machine, SessionId: session, ActiveRunId: run, PendingRequestId: request,
			Status:   sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT,
			Progress: &sessionv1.SessionProgress{PendingQuestion: q}}
		ev := &sessionv1.SessionEvent{Type: "request.created", SessionId: session,
			Request: &sessionv1.RuntimeRequest{RequestId: request, SessionId: session, RunId: run,
				Kind: sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_USER_INPUT, Status: sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_PENDING,
				ResponseMode: sessionv1.ResponseMode_RESPONSE_MODE_LIVE_RPC, UserInput: &sessionv1.UserInputPayload{Questions: items}},
			Run: &sessionv1.Run{RunId: run, SessionId: session, Status: sessionv1.RunStatus_RUN_STATUS_WAITING_REQUEST, Ordinal: 1}}
		return sess, ev
	}
	sess, ev := makeEvent()
	now := time.Now()
	if q := codingNoticeQuestion(machine, sess, ev, now); !q.GetScopedQuickAnswerAvailable() || q.GetQuestionId() != request {
		t.Fatal("confirmed coding question did not carry its route hint")
	}
	if q := codingNoticeQuestion("m_bbbbbbbbbbbbbbbbbbbbbbbb", sess, ev, now); q.GetScopedQuickAnswerAvailable() {
		t.Fatal("wrong machine issued a quick review hint")
	}
	ev.Request.RequestId = "req_other"
	if q := codingNoticeQuestion(machine, sess, ev, now); q.GetScopedQuickAnswerAvailable() {
		t.Fatal("stale event issued a quick review hint")
	}
	sess, ev = makeEvent()
	original := sess.GetProgress().GetPendingQuestion()
	original.Items = append(original.Items, &sessionv1.QuestionItem{Id: "hidden-required"})
	ev.Request.UserInput.Questions = original.Items
	got := codingNoticeQuestion(machine, sess, ev, now)
	if len(got.GetItems()) != 3 || got.GetScopedQuickAnswerAvailable() || !original.GetScopedQuickAnswerAvailable() {
		t.Fatal("trimmed required question changed notice eligibility or modified the live projection")
	}
	sess, ev = makeEvent()
	ev.Request.UserInput.Questions[0].Options[0].Label = strings.Repeat("a", 513)
	got = codingNoticeQuestion(machine, sess, ev, now)
	if len(got.GetItems()[0].GetOptions()[0].GetLabel()) != 60 || got.GetScopedQuickAnswerAvailable() {
		t.Fatal("shortening an invalid label made the question appear actionable")
	}
}
