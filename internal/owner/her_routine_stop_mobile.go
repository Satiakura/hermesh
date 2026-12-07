package owner

import (
	"context"
	"encoding/json"
	"errors"
	"slices"
	"sync"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type mobileHerRoutineLeaseKey struct{}

func WithMobileHerRoutineSubscription(ctx, lease context.Context) context.Context {
	return context.WithValue(ctx, mobileHerRoutineLeaseKey{}, lease)
}

type mobileHerRoutineScope struct {
	key        mobileHerConnection
	host       herMachine
	ctx, lease context.Context
	cancel     context.CancelFunc
	mu         sync.Mutex
	bot        string
	routines   map[string]mobileHerRoutineState
	requesting map[string]bool
}

type mobileHerRoutineState struct {
	ID, State string
	Running   bool
	LastRun   struct{ Started string } `json:"last_run"`
}

func (o *Owner) trackMobileHerRoutines(ctx, lease context.Context, host herMachine, machine string,
	setup []*herv1.Request, opened *herv1.Opened) *mobileHerRoutineScope {
	if lease.Err() != nil || len(setup) != 1 || setup[0].GetMethod() != "bots/subscribe" ||
		!validHerManualID(opened.GetConnectionId()) || len(opened.GetResponses()) != 1 {
		return nil
	}
	reply := opened.GetResponses()[0]
	if reply.GetError() != nil || len(reply.GetResult()) > 1<<20 {
		return nil
	}
	attached, cancel := context.WithCancel(ctx)
	scope := &mobileHerRoutineScope{key: mobileHerConnection{machine, opened.GetConnectionId()},
		host: host, ctx: attached, lease: lease, cancel: cancel, requesting: make(map[string]bool)}
	scope.observe(reply.GetResult(), true)
	if _, exists := o.herRoutines.LoadOrStore(scope.key, scope); exists {
		cancel()
		return nil
	}
	return scope
}

func (s *mobileHerRoutineScope) observe(raw []byte, initial bool) {
	var state struct {
		Bots []struct {
			ID       string
			Default  bool
			Routines []mobileHerRoutineState
		}
		Deleted []string
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if initial {
		s.bot, s.routines = "", nil
	}
	if len(raw) > 1<<20 || json.Unmarshal(raw, &state) != nil {
		s.bot, s.routines = "", nil
		return
	}
	if slices.Contains(state.Deleted, s.bot) {
		s.bot, s.routines = "", nil
	}
	selected := -1
	for i, bot := range state.Bots {
		if !bot.Default {
			if bot.ID == s.bot {
				s.bot, s.routines = "", nil
			}
			continue
		}
		if selected >= 0 || !mobileNotificationBotID.MatchString(bot.ID) || slices.Contains(state.Deleted, bot.ID) {
			s.bot, s.routines = "", nil
			return
		}
		selected = i
	}
	if selected < 0 {
		return
	}
	bot := state.Bots[selected]
	routines := make(map[string]mobileHerRoutineState, len(bot.Routines))
	for _, routine := range bot.Routines {
		if mobileConversationID(routine.ID, 128) {
			if _, exists := routines[routine.ID]; exists {
				s.bot, s.routines = "", nil
				return
			}
			routines[routine.ID] = routine
		}
	}
	s.bot, s.routines = bot.ID, routines
}

func (s *mobileHerRoutineScope) authorize(bot, routine string, action MobileHerRoutineAction, expectedState, lastStarted string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	current, found := s.routines[routine]
	if !found || s.bot != bot || s.requesting[routine] ||
		!action.matches(current, expectedState, lastStarted) {
		return false
	}
	s.requesting[routine] = true
	return true
}

type MobileHerRoutineStopTarget struct {
	Owner, Device, Machine, Bot, Routine, Connection, Locale string
}

type MobileHerRoutineAction int

const (
	mobileHerRoutineStop MobileHerRoutineAction = iota
	MobileHerRoutineRunNow
	MobileHerRoutineResume
)

func (a MobileHerRoutineAction) matches(current mobileHerRoutineState, expectedState, lastStarted string) bool {
	if a == mobileHerRoutineStop {
		return current.Running
	}
	if current.State != expectedState || current.LastRun.Started != lastStarted {
		return false
	}
	switch a {
	case MobileHerRoutineRunNow:
		return !current.Running && (current.State == "active" || current.State == "paused" || current.State == "finished")
	case MobileHerRoutineResume:
		return current.State == "paused"
	default:
		return false
	}
}

type mobileHerRoutineStopResult struct {
	Routine         string `json:"routine"`
	StopRequested   bool   `json:"stopRequested,omitempty"`
	RunRequested    bool   `json:"runRequested,omitempty"`
	ResumeRequested bool   `json:"resumeRequested,omitempty"`
}

// StopMobileHerRoutine forwards one stop on the live default-bot subscription.
// Her stops the named routine's current run; its protocol has no run ID.
func (d *Device) StopMobileHerRoutine(ctx context.Context, target MobileHerRoutineStopTarget, lease context.Context) (*mobileHerRoutineStopResult, error) {
	return d.requestMobileHerRoutine(ctx, target, lease, mobileHerRoutineStop, "", "")
}

func (d *Device) ActOnMobileHerRoutine(ctx context.Context, target MobileHerRoutineStopTarget, lease context.Context, action MobileHerRoutineAction,
	expectedState, lastStarted string) (*mobileHerRoutineStopResult, error) {
	if (action != MobileHerRoutineRunNow && action != MobileHerRoutineResume) ||
		(expectedState != "active" && expectedState != "paused" && expectedState != "finished") ||
		len(lastStarted) > 64 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid reviewed Her task state"))
	}
	return d.requestMobileHerRoutine(ctx, target, lease, action, expectedState, lastStarted)
}

func (d *Device) requestMobileHerRoutine(ctx context.Context, target MobileHerRoutineStopTarget, lease context.Context,
	action MobileHerRoutineAction, expectedState, lastStarted string,
) (*mobileHerRoutineStopResult, error) {
	if !screenID(target.Owner, 'o') || !screenID(target.Machine, 'm') || len(target.Device) != 52 ||
		!mobileNotificationBotID.MatchString(target.Bot) || !mobileConversationID(target.Routine, 128) ||
		!validHerManualID(target.Connection) || len(target.Locale) > 64 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her routine scope"))
	}
	o := d.owner()
	active := func() bool {
		if ctx.Err() != nil || lease == nil || lease.Err() != nil || o == nil || d.owner() != o {
			return false
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		return o.ownerID == target.Owner && o.rootPub != nil && identity.KeyID(o.rootPub) == target.Device &&
			!o.signedOut && !o.removed && !o.wiping && o.leavingPhase == ""
	}
	stale := connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted Her subscription or selected task changed"))
	if !active() {
		return nil, stale
	}
	value, _ := o.herRoutines.Load(mobileHerConnection{target.Machine, target.Connection})
	scope, _ := value.(*mobileHerRoutineScope)
	if scope == nil || scope.lease != lease || scope.ctx.Err() != nil ||
		!scope.authorize(target.Bot, target.Routine, action, expectedState, lastStarted) {
		return nil, stale
	}
	defer func() {
		scope.mu.Lock()
		delete(scope.requesting, target.Routine)
		scope.mu.Unlock()
	}()
	writeCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(scope.ctx, cancel)()
	if scope.ctx.Err() != nil || !active() {
		return nil, stale
	}
	method := "bots/routine_stop"
	var enabled *bool
	switch action {
	case MobileHerRoutineRunNow:
		method = "bots/routine_run_now"
	case MobileHerRoutineResume:
		method, enabled = "bots/routine_set_enabled", new(true)
	}
	params, _ := json.Marshal(struct {
		Bot     string `json:"bot_id"`
		Routine string `json:"routine_id"`
		Enabled *bool  `json:"enabled,omitempty"`
	}{target.Bot, target.Routine, enabled})
	reply, err := scope.host.HerCall(writeCtx, &herv1.CallRequest{ConnectionId: target.Connection, Locale: target.Locale,
		Request: &herv1.Request{Method: method, Params: params}})
	if scope.ctx.Err() != nil || !active() {
		return nil, stale
	}
	if err != nil {
		return nil, err
	}
	result := reply.GetResponse()
	if result.GetError().GetCode() == -32601 {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("Her does not support this task action"))
	}
	var empty map[string]json.RawMessage
	if result == nil || result.GetError() != nil || len(result.GetResult()) > 128 ||
		json.Unmarshal(result.GetResult(), &empty) != nil || empty == nil || len(empty) != 0 {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("the machine did not confirm the task request"))
	}
	return &mobileHerRoutineStopResult{Routine: target.Routine, StopRequested: action == mobileHerRoutineStop,
		RunRequested: action == MobileHerRoutineRunNow, ResumeRequested: action == MobileHerRoutineResume}, nil
}
