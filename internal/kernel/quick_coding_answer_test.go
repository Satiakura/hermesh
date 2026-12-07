package kernel

import (
	"context"
	"testing"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/runtime"
	"github.com/hermeshai/hermesh/internal/runtime/scripted"
)

func TestAndroidQuickCodingQuestionChoiceMatchesTheReview(t *testing.T) {
	choice := func(id string) *sessionv1.QuestionItem {
		return &sessionv1.QuestionItem{Id: id, Options: []*sessionv1.QuestionOption{{Label: "Go ahead"}, {Label: "Wait"}}}
	}
	answer := choice("question:1")
	note := &sessionv1.QuestionItem{Id: "note", Optional: true}
	optional := choice(answer.GetId())
	optional.Optional = true
	secret := choice(answer.GetId())
	secret.Secret = true
	multi := choice(answer.GetId())
	multi.MultiSelect = true
	ambiguous := choice(answer.GetId())
	ambiguous.Options = append(ambiguous.Options, &sessionv1.QuestionOption{Label: "Go ahead"})
	for _, tc := range []struct {
		name  string
		items []*sessionv1.QuestionItem
		label string
		want  bool
	}{
		{"sole optional", []*sessionv1.QuestionItem{optional}, "Go ahead", true},
		{"preceding optional note", []*sessionv1.QuestionItem{note, answer}, "Go ahead", true},
		{"two required", []*sessionv1.QuestionItem{answer, choice("second")}, "Go ahead", false},
		{"only optional", []*sessionv1.QuestionItem{optional, note}, "Go ahead", false},
		{"duplicate item ID", []*sessionv1.QuestionItem{answer, optional}, "Go ahead", false},
		{"duplicate label", []*sessionv1.QuestionItem{ambiguous}, "Go ahead", false},
		{"secret", []*sessionv1.QuestionItem{secret}, "Go ahead", false},
		{"multiselect", []*sessionv1.QuestionItem{multi}, "Go ahead", false},
		{"changed label", []*sessionv1.QuestionItem{answer}, "Go Ahead", false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if got := quickCodingChoice(tc.items, "question:1", tc.label); got != tc.want {
				t.Fatalf("eligible=%v, want %v", got, tc.want)
			}
		})
	}
}

func TestAndroidQuickCodingQuestionCannotSettleAfterExpiryWhileWaitingOnSessionLock(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	eng, owner, _ := openLivenessTestEngine(t, Config{
		Drivers: map[string]runtime.Driver{"scripted": scripted.NewDriver()}, IncludeScripted: true,
	})
	defer eng.Close()
	started, err := eng.StartSession(ctx, owner, &sessionv1.StartSessionRequest{
		ProjectId: "repo", RuntimeMode: identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
		ModelSelection:         &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
		InitialPrompt:          "ask q1|Review|Which option?|First,Second",
		QuestionTimeoutSeconds: proto.Uint32(2),
	})
	if err != nil {
		t.Fatal(err)
	}
	id := started.GetSession().GetSessionId()
	waiting := waitForSessionStatus(t, eng, owner, id, sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT).GetSession()
	question := waiting.GetProgress().GetPendingQuestion()
	if !question.GetScopedQuickAnswerAvailable() || question.GetExpiresAt() == nil {
		t.Fatalf("no expiring live question to answer: %v", question)
	}
	ask := &sessionv1.AnswerQuickCodingQuestionRequest{
		Target: &sessionv1.QuickCodingQuestionTarget{
			MachineId: waiting.GetMachineId(), SessionId: id, RunId: waiting.GetActiveRunId(),
			RequestId: question.GetQuestionId(), ItemId: "q1",
		},
		OptionLabel: "First",
	}
	answer := make(chan quickCodingResult, 1)
	unlock := eng.lockSession(id)
	go func() {
		receipt, err := eng.AnswerQuickCodingQuestion(ctx, owner, ask)
		answer <- quickCodingResult{response: receipt, err: err}
	}()
	time.Sleep(time.Until(question.GetExpiresAt().AsTime()) + 30*time.Millisecond)
	unlock()
	select {
	case settled := <-answer:
		if settled.response != nil || connect.CodeOf(settled.err) != connect.CodeFailedPrecondition {
			t.Fatalf("expired answer mutated the question: %v (%v)", settled.response, settled.err)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	proj := waitForSessionStatus(t, eng, owner, id, sessionv1.SessionStatus_SESSION_STATUS_IDLE)
	for _, request := range proj.GetRequests() {
		if request.GetRequestId() == question.GetQuestionId() {
			if request.GetStatus() != sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_EXPIRED ||
				request.GetQuestionResolution() != sessionv1.QuestionResolution_QUESTION_RESOLUTION_TIMED_OUT ||
				len(request.GetResolvedAnswers()) != 0 {
				t.Fatalf("timed out gate did not keep its only outcome: %v", request)
			}
			return
		}
	}
	t.Fatal("the expired question was not projected")
}
