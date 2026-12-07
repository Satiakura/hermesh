package owner

import (
	"context"
	"encoding/json"
	"errors"
	"strconv"
	"strings"
	"sync/atomic"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

const mobileHerAgentPageLimit = 40

type mobileHerHistoryKey struct{}

// WithMobileHerHistory admits connection tracking only for the app's in-process JSON stream.
func WithMobileHerHistory(ctx context.Context) context.Context {
	return context.WithValue(ctx, mobileHerHistoryKey{}, true)
}

type mobileHerConnection struct{ machine, id string }

type mobileHerHistoryScope struct {
	connection   mobileHerConnection
	bot          string
	session      string
	conversation string
	host         herMachine
	ctx          context.Context
	cancel       context.CancelFunc
	clearMemory  atomic.Pointer[mobileHerMemoryClearProof]
	removeTask   atomic.Pointer[mobileHerRoutineRemoveProof]
	clearMain    atomic.Pointer[mobileHerMainClearProof]
	manualCard   atomic.Pointer[mobileHerManualCardProof]
	liveBrowser  atomic.Bool
}

func (o *Owner) trackMobileHerHistory(ctx context.Context, h herMachine, machine string,
	setup []*herv1.Request, opened *herv1.Opened) *mobileHerHistoryScope {
	if len(setup) != 1 || setup[0].GetMethod() != "bots/open" ||
		!validHerManualID(opened.GetConnectionId()) || len(opened.GetResponses()) != 1 {
		return nil
	}
	var chosen struct {
		Bot          string `json:"bot_id"`
		Conversation string `json:"conversation"`
		Session      string `json:"session_id"`
	}
	var confirmed struct {
		Session string `json:"session_id"`
	}
	reply := opened.GetResponses()[0]
	if len(setup[0].GetParams()) > 4096 || json.Unmarshal(setup[0].GetParams(), &chosen) != nil ||
		!validHerManualID(chosen.Bot) || len(chosen.Bot) > 64 ||
		reply.GetError() != nil || len(reply.GetResult()) > 16<<20 ||
		json.Unmarshal(reply.GetResult(), &confirmed) != nil || !validHerManualID(confirmed.Session) ||
		chosen.Conversation != "" && chosen.Conversation != confirmed.Session ||
		chosen.Session != "" && chosen.Session != confirmed.Session {
		return nil
	}
	attached, cancel := context.WithCancel(ctx)
	scope := &mobileHerHistoryScope{connection: mobileHerConnection{machine, opened.GetConnectionId()},
		bot: chosen.Bot, session: confirmed.Session, conversation: chosen.Conversation, host: h, ctx: attached, cancel: cancel}
	if _, exists := o.herHistory.LoadOrStore(scope.connection, scope); exists {
		cancel()
		return nil
	}
	o.rememberMobileHerAttachment(scope)
	return scope
}

func (scope *mobileHerHistoryScope) detached(n *herv1.Notification) bool {
	return n.GetMethod() == "session/detached" && scope.namesSession(n.GetParams())
}

func (scope *mobileHerHistoryScope) namesSession(params []byte) bool {
	var event struct {
		Session string `json:"session_id"`
	}
	return len(params) <= 4096 && json.Unmarshal(params, &event) == nil && event.Session == scope.session
}

func (o *Owner) closeDetachedMobileHerHistory(machine, connection string, params []byte) {
	value, _ := o.herHistory.Load(mobileHerConnection{machine, connection})
	if scope, ok := value.(*mobileHerHistoryScope); ok && scope.namesSession(params) {
		o.closeMobileHerHistory(scope)
	}
}

func (o *Owner) closeMobileHerHistory(scope *mobileHerHistoryScope) {
	scope.cancel()
	o.herHistory.CompareAndDelete(scope.connection, scope)
}

type MobileHerAgentHistoryTarget struct {
	Owner, Device, Machine, Bot, Session, Connection, Agent, Before string
}

func (d *Device) ReadMobileHerAgentHistory(ctx context.Context, target MobileHerAgentHistoryTarget) ([]byte, error) {
	before, ok := herAgentHistoryIndex(target.Agent, target.Before)
	if !ok || !screenID(target.Owner, 'o') || !screenID(target.Machine, 'm') || len(target.Device) != 52 ||
		!validHerManualID(target.Connection) || !validHerManualID(target.Session) ||
		!validHerManualID(target.Bot) || len(target.Bot) > 64 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid sub-agent history scope"))
	}
	o := d.owner()
	active := func() bool {
		if o == nil || ctx.Err() != nil || d.owner() != o {
			return false
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		return o.ownerID == target.Owner && o.rootPub != nil && identity.KeyID(o.rootPub) == target.Device &&
			!o.signedOut && !o.removed && !o.wiping && o.leavingPhase == ""
	}
	closed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted Her conversation changed"))
	if !active() {
		return nil, closed
	}
	key := mobileHerConnection{target.Machine, target.Connection}
	value, _ := o.herHistory.Load(key)
	scope, _ := value.(*mobileHerHistoryScope)
	if scope == nil || scope.ctx.Err() != nil || scope.bot != target.Bot || scope.session != target.Session {
		return nil, closed
	}
	readCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(scope.ctx, cancel)()
	if scope.ctx.Err() != nil || !active() {
		return nil, closed
	}
	params, _ := json.Marshal(struct {
		Session string `json:"session_id"`
		Before  string `json:"before"`
		Limit   int    `json:"limit"`
	}{target.Session, target.Before, mobileHerAgentPageLimit})
	// Her resolves the agent-qualified cursor within the named main session.
	// Use the same transport that opened that session, with no redial or fallback.
	reply, err := scope.host.HerCall(readCtx, &herv1.CallRequest{
		ConnectionId: key.id,
		Request:      &herv1.Request{Method: "session/history", Params: params},
	})
	if scope.ctx.Err() != nil || !active() {
		return nil, closed
	}
	if err != nil {
		return nil, err
	}
	response := reply.GetResponse()
	if response.GetError().GetCode() == -32601 {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("this Her cannot read earlier sub-agent steps"))
	}
	if response == nil || response.GetError() != nil {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("could not read earlier sub-agent steps"))
	}
	return trimMobileHerAgentHistory(response.GetResult(), target.Agent, before)
}

func herAgentHistoryIndex(agent, cursor string) (uint64, bool) {
	offset, belongs := strings.CutPrefix(cursor, agent+"/i")
	if !belongs || !mobileConversationID(agent, 128) || offset == "" || offset[0] == '0' ||
		strings.ContainsFunc(offset, func(c rune) bool { return c < '0' || c > '9' }) {
		return 0, false
	}
	n, err := strconv.ParseUint(offset, 10, 63)
	return n, err == nil
}

type mobileHerHistoryText struct {
	Type string `json:"type"`
	Text string `json:"text"`
}

type mobileHerHistoryMessage struct {
	Role    string                 `json:"role"`
	Content []mobileHerHistoryText `json:"content"`
	TS      float64                `json:"ts,omitempty"`
}

type mobileHerHistoryItem struct {
	Type      string                   `json:"type"`
	MessageID string                   `json:"message_id,omitempty"`
	Message   *mobileHerHistoryMessage `json:"message,omitempty"`
	TaskID    string                   `json:"task_id,omitempty"`
	Outcome   string                   `json:"outcome,omitempty"`
	TS        float64                  `json:"ts,omitempty"`
}

func trimMobileHerAgentHistory(raw []byte, agent string, before uint64) ([]byte, error) {
	var page struct {
		Before string                 `json:"before,omitempty"`
		Items  []mobileHerHistoryItem `json:"items"`
	}
	bad := connect.NewError(connect.CodeUnavailable, errors.New("invalid sub-agent history response"))
	if len(raw) > 2<<20 || !utf8.Valid(raw) || json.Unmarshal(raw, &page) != nil ||
		page.Items == nil || len(page.Items) > mobileHerAgentPageLimit {
		return nil, bad
	}
	if page.Before != "" {
		next, valid := herAgentHistoryIndex(agent, page.Before)
		if !valid || next >= before {
			return nil, bad
		}
	}
	out := page.Items[:0]
	for _, item := range page.Items {
		switch item.Type {
		case "message":
			if item.Message == nil || item.Message.Role != "user" && item.Message.Role != "assistant" ||
				!validHerManualID(item.MessageID) {
				continue
			}
			msg := &mobileHerHistoryMessage{Role: item.Message.Role, TS: mobileHerHistoryTime(item.Message.TS)}
			available := 4096
			for _, part := range item.Message.Content {
				if part.Type != "text" || available == 0 || len(msg.Content) >= 8 {
					continue
				}
				text := mobileHerHistoryPlain(part.Text, available, item.Message.Role == "user")
				if text != "" {
					msg.Content = append(msg.Content, mobileHerHistoryText{Type: "text", Text: text})
					available -= len(text)
				}
			}
			if len(msg.Content) != 0 {
				out = append(out, mobileHerHistoryItem{Type: "message", MessageID: item.MessageID, Message: msg})
			}
		case "task_end":
			if validHerManualID(item.TaskID) && (item.Outcome == "completed" || item.Outcome == "failed" || item.Outcome == "interrupted") {
				out = append(out, mobileHerHistoryItem{Type: "task_end", TaskID: item.TaskID,
					Outcome: item.Outcome, TS: mobileHerHistoryTime(item.TS)})
			}
		}
	}
	page.Items = out
	return json.Marshal(page)
}

func mobileHerHistoryTime(ts float64) float64 {
	if ts < 0 || ts > 1e15 {
		return 0
	}
	return ts
}

func mobileHerHistoryPlain(raw string, limit int, user bool) string {
	if user {
		// Her wraps a launched agent's initial task in its private setup message.
		if setup, ok := strings.CutSuffix(strings.TrimSpace(raw), "</task>"); ok {
			if start := strings.LastIndex(setup, "<task>"); start >= 0 {
				raw = setup[start+len("<task>"):]
			}
		}
	}
	var text strings.Builder
	for _, r := range raw {
		if (unicode.IsControl(r) && r != '\n' && r != '\t') || unicode.In(r, unicode.Cf) {
			continue
		}
		if text.Len()+utf8.RuneLen(r) > limit {
			break
		}
		text.WriteRune(r)
	}
	return strings.TrimSpace(text.String())
}
