package owner

import (
	"context"
	"errors"
	"strings"
	"time"
	"unicode"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
)

func ValidAndroidQuickCodingReview(owner, device, machine, session, request string) bool {
	return screenID(owner, 'o') && mobileBrowserDevice.MatchString(device) && screenID(machine, 'm') &&
		mobileConversationID(session, 128) && mobileConversationID(request, 128)
}

// ReviewAndroidQuickCodingQuestion resolves a notification hint against the
// authenticated execution machine. Only the exact still-pending request is
// sufficient; cache, another session/machine, or a newer request cannot stand in.
func (d *Device) ReviewAndroidQuickCodingQuestion(ctx context.Context, owner, device, machine, session, request string) (*sessionv1.Session, error) {
	if !ValidAndroidQuickCodingReview(owner, device, machine, session, request) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("an exact coding notification question is required"))
	}
	service := &ownerSessionService{d: d}
	scope := WithSessionScope(ctx, owner, device)
	o, err := service.scopedOwner(scope)
	if err != nil {
		return nil, err
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected coding question changed"))
	current := func() bool { return service.currentFileReadOwner(scope, o) }
	if !current() {
		return nil, changed
	}
	// A server-issued coding session has a prefix bound to its own machine.
	// Older sessions are allowed only if this profile already knows that exact
	// machine. Don't dial a different machine using notice data as a hint.
	row := o.cachedSession(session)
	if row != nil {
		if row.GetSessionId() != session || row.GetMachineId() != machine || row.GetOfflineQueued() {
			return nil, changed
		}
	} else if !kernel.OwnsSession(machine, session) {
		return nil, changed
	}
	peer, err := o.dialRemoteSessionMachine(scope, machine)
	if err != nil {
		return nil, err
	}
	if peer.MachineID != machine || !current() {
		return nil, changed
	}
	remote, err := peer.Session.GetSession(scope, &sessionv1.GetSessionRequest{
		MachineId: machine, SessionId: session, Compact: true, ItemLimit: 1,
	})
	if !current() {
		return nil, changed
	}
	if err != nil {
		return nil, err
	}
	proj := remote.GetProjection()
	row = proj.GetSession()
	if remote.GetFromCache() || row.GetMachineId() != machine || row.GetSessionId() != session ||
		row.GetPendingRequestId() != request {
		return nil, changed
	}
	var exact *sessionv1.RuntimeRequest
	for _, candidate := range proj.GetRequests() {
		if candidate.GetRequestId() == request {
			if exact != nil {
				return nil, changed
			}
			exact = candidate
		}
	}
	var run *sessionv1.Run
	for _, candidate := range proj.GetRuns() {
		if row.GetActiveRunId() != "" && candidate.GetRunId() == row.GetActiveRunId() {
			if run != nil {
				return nil, changed
			}
			run = candidate
		}
	}
	item := kernel.QuickCodingNoticeReview(row, exact, run, time.Now())
	if item == nil {
		return nil, changed
	}
	options := make([]*sessionv1.QuestionOption, 0, len(item.GetOptions()))
	for _, option := range item.GetOptions() {
		options = append(options, &sessionv1.QuestionOption{Label: option.GetLabel()})
	}
	title := strings.TrimSpace(reviewQuestionText(item.GetText(), 320))
	if title == "" {
		title = strings.TrimSpace(reviewQuestionText(item.GetHeader(), 320))
	}
	question := row.GetProgress().GetPendingQuestion()
	agent := row.GetAgent()
	if !mobileConversationID(agent, 128) {
		agent = "coding"
	}
	return &sessionv1.Session{
		MachineId: machine, SessionId: session, Agent: agent,
		Status: row.GetStatus(), ActiveRunId: row.GetActiveRunId(), PendingRequestId: request,
		Progress: &sessionv1.SessionProgress{PendingQuestion: &sessionv1.Question{
			QuestionId: request, Turn: question.GetTurn(), ExpiresAt: question.GetExpiresAt(),
			LocalAnswerAvailable: true, ScopedQuickAnswerAvailable: true,
			Items: []*sessionv1.QuestionItem{{Id: item.GetId(), Text: title, Options: options}},
		}},
	}, nil
}

func reviewQuestionText(raw string, limit int) string {
	var text strings.Builder
	for _, r := range raw {
		if limit == 0 {
			break
		}
		if unicode.IsSpace(r) || unicode.IsControl(r) || unicode.Is(unicode.Cf, r) {
			r = ' '
		}
		text.WriteRune(r)
		limit--
	}
	return strings.Join(strings.Fields(text.String()), " ")
}
