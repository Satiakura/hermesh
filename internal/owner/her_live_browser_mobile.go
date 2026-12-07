package owner

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"image/jpeg"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/internal/herhost"
)

type MobileHerLiveBrowserTarget struct {
	MobileHerReviewTarget
	Approval, Agent, Tab string
}

func (t MobileHerLiveBrowserTarget) Valid() bool {
	return t.MobileHerReviewTarget.Valid() && validHerManualID(t.Approval) && (t.Tab == "" || validMobileHerLiveBrowserTab(t.Tab)) &&
		(t.Agent == "" || t.Agent != t.Session && validHerManualID(t.Agent))
}

func validMobileHerLiveBrowserTab(tab string) bool {
	id, err := strconv.ParseUint(tab, 10, 32)
	return err == nil && id != 0 && tab == strconv.FormatUint(id, 10)
}

type MobileHerLiveBrowserOpened struct {
	Session string `json:"session_id"`
	Tab     string `json:"tab"`
	URL     string `json:"url"`
	Title   string `json:"title"`
}

type MobileHerLiveBrowserFrame struct {
	MobileHerLiveBrowserOpened
	Data   string `json:"data"`
	Width  int    `json:"width"`
	Height int    `json:"height"`
}

type MobileHerLiveBrowserInput struct {
	Type       string   `json:"type"`
	X          *float64 `json:"x,omitempty"`
	Y          *float64 `json:"y,omitempty"`
	DeltaX     *float64 `json:"delta_x,omitempty"`
	DeltaY     *float64 `json:"delta_y,omitempty"`
	Button     string   `json:"button,omitempty"`
	ClickCount int      `json:"click_count,omitempty"`
	Key        string   `json:"key,omitempty"`
	Code       string   `json:"code,omitempty"`
	Text       string   `json:"text,omitempty"`
	Modifiers  int      `json:"modifiers,omitempty"`
}

func (e MobileHerLiveBrowserInput) Valid() bool {
	inRange := func(value *float64, min, max float64) bool {
		return value != nil && *value >= min && *value <= max
	}
	coords := inRange(e.X, 0, 8192) && inRange(e.Y, 0, 8192)
	noCoords := e.X == nil && e.Y == nil && e.DeltaX == nil && e.DeltaY == nil
	noClick := e.Button == "" && e.ClickCount == 0
	noKeys := e.Key == "" && e.Code == "" && e.Text == "" && e.Modifiers == 0
	switch e.Type {
	case "mouse_down", "mouse_up":
		return coords && e.DeltaX == nil && e.DeltaY == nil && noKeys &&
			(e.Button == "" || e.Button == "left") && (e.ClickCount == 0 || e.ClickCount == 1)
	case "mouse_move":
		return coords && e.DeltaX == nil && e.DeltaY == nil && noClick && noKeys
	case "wheel":
		return coords && noClick && noKeys && inRange(e.DeltaX, -4096, 4096) && inRange(e.DeltaY, -4096, 4096)
	case "insert_text":
		return noCoords && noClick && e.Key == "" && e.Code == "" && e.Modifiers == 0 &&
			len(e.Text) > 0 && len(e.Text) <= 4096 && utf8.ValidString(e.Text) &&
			!strings.ContainsFunc(e.Text, unicode.IsControl)
	case "key_down", "key_up":
		return noCoords && noClick && e.Text == "" && e.Modifiers == 0 &&
			(e.Code == "" || e.Code == e.Key) && (e.Key == "Tab" || e.Key == "Enter" || e.Key == "Backspace")
	default:
		return false
	}
}

type MobileHerLiveBrowser struct {
	Opened MobileHerLiveBrowserOpened

	host       herMachine
	connection string
	ctx        context.Context
	cancel     context.CancelFunc
	active     func() bool
	actions    sync.Mutex
	stopping   atomic.Bool
	stopped    atomic.Bool
}

func mobileHerLiveBrowserChanged() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the Her browser request or tab changed"))
}

// OpenMobileHerLiveBrowser observes only the exact built-in browser_wait tab.
// A dedicated held native stream carries its frames and input. Ending the
// stream releases its viewer. A deliberate stop waits for that viewer's cleanup.
func (d *Device) OpenMobileHerLiveBrowser(ctx, lease context.Context, target MobileHerLiveBrowserTarget,
	ready func(*MobileHerLiveBrowser) error, frame func(MobileHerLiveBrowserFrame) error,
) error {
	if !target.Valid() {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her browser request"))
	}
	scope, active, err := d.boundMobileHerReview(ctx, lease, target.MobileHerReviewTarget)
	if err != nil {
		return err
	}
	if !scope.liveBrowser.CompareAndSwap(false, true) {
		return mobileHerLiveBrowserChanged()
	}
	defer scope.liveBrowser.Store(false)
	viewCtx, cancel := context.WithCancel(lease)
	defer cancel()
	defer context.AfterFunc(ctx, cancel)()
	defer context.AfterFunc(scope.ctx, cancel)()
	openDeadline := time.AfterFunc(20*time.Second, cancel)
	defer openDeadline.Stop()

	selector := map[string]any{"bot_id": scope.bot, "history_limit": 0, "events": map[string]any{"exclude": herQuiet}}
	if scope.conversation != "" {
		selector["conversation"] = scope.conversation
	}
	params, _ := json.Marshal(selector)
	var task string
	view := &MobileHerLiveBrowser{host: scope.host, ctx: viewCtx, cancel: cancel, active: active}
	err = scope.host.HerOpen(viewCtx, &herv1.OpenRequest{
		Setup: []*herv1.Request{{Method: "bots/open", Params: params}},
	}, func(event *herv1.OpenEvent) error {
		if viewCtx.Err() != nil || !active() {
			return mobileHerLiveBrowserChanged()
		}
		if opened := event.GetOpened(); opened != nil {
			conn := opened.GetConnectionId()
			if view.connection != "" || !validHerManualID(conn) || conn == scope.connection.id || len(opened.GetResponses()) != 1 {
				return mobileHerLiveBrowserChanged()
			}
			response := opened.GetResponses()[0]
			task = target.approvalTask(response.GetResult())
			if response.GetError() != nil || task == "" {
				return mobileHerLiveBrowserChanged()
			}
			view.connection = conn
			start := map[string]any{"session_id": target.Session, "approval_call_id": target.Approval,
				"max_width": 960, "max_height": 1280, "quality": 70}
			if target.Tab != "" {
				start["tab"] = target.Tab
			}
			if target.Agent != "" {
				start["approval_agent_id"] = target.Agent
			}
			raw, err := view.call(viewCtx, herhost.HerLiveBrowserApprovedMethod, start)
			if err != nil {
				return err
			}
			var result struct {
				MobileHerLiveBrowserOpened
				Approval string `json:"approval_call_id"`
			}
			if len(raw) > 8192 || json.Unmarshal(raw, &result) != nil || result.Approval != target.Approval ||
				result.Session != "" && result.Session != target.Session || !validMobileHerLiveBrowserTab(result.Tab) ||
				target.Tab != "" && result.Tab != target.Tab ||
				!openDeadline.Stop() {
				return mobileHerLiveBrowserChanged()
			}
			result.Session = target.Session
			result.URL, result.Title = mobileHerLiveBrowserLabel(result.URL, result.Title)
			view.Opened = result.MobileHerLiveBrowserOpened
			return ready(view)
		}
		note := event.GetNotification()
		if task == "" {
			return nil
		}
		if target.invalidates(note, task) {
			return mobileHerLiveBrowserChanged()
		}
		if note.GetMethod() == "browser/live_frame" && !view.stopping.Load() {
			if image, ok := view.Opened.frame(note.GetParams()); ok {
				return frame(image)
			}
		}
		return nil
	})
	if view.stopped.Load() || ctx.Err() != nil || lease.Err() != nil {
		return nil
	}
	if err == nil || !active() {
		return mobileHerLiveBrowserChanged()
	}
	return connect.NewError(connect.CodeOf(err), errors.New("the requested Her browser tab is unavailable"))
}

func (v *MobileHerLiveBrowser) Input(ctx context.Context, input MobileHerLiveBrowserInput) error {
	if !input.Valid() {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her browser input"))
	}
	if v.stopping.Load() {
		return mobileHerLiveBrowserChanged()
	}
	v.actions.Lock()
	defer v.actions.Unlock()
	if v.stopping.Load() {
		return mobileHerLiveBrowserChanged()
	}
	raw, err := v.call(ctx, "browser/live_input", map[string]any{
		"session_id": v.Opened.Session, "tab": v.Opened.Tab, "event": input,
	})
	if err == nil && strings.TrimSpace(string(raw)) != "{}" {
		err = mobileHerLiveBrowserChanged()
	}
	if err != nil {
		v.cancel()
	}
	return err
}

// Stop waits for Her to release the exact remote view before the app may tell
// the assistant that the user has finished. A canceled/failed stop cannot be
// treated as an acknowledgement; the dedicated connection is closed either way.
func (v *MobileHerLiveBrowser) Stop(ctx context.Context) error {
	if !v.stopping.CompareAndSwap(false, true) {
		return mobileHerLiveBrowserChanged()
	}
	v.actions.Lock()
	defer v.actions.Unlock()
	defer v.cancel()
	raw, err := v.call(ctx, "browser/live_stop", map[string]string{
		"session_id": v.Opened.Session, "tab": v.Opened.Tab,
	})
	if err != nil {
		return err
	}
	if strings.TrimSpace(string(raw)) != "{}" {
		return mobileHerLiveBrowserChanged()
	}
	v.stopped.Store(true)
	return nil
}

func (v *MobileHerLiveBrowser) call(ctx context.Context, method string, params any) ([]byte, error) {
	if ctx.Err() != nil || v.ctx.Err() != nil || !v.active() {
		return nil, mobileHerLiveBrowserChanged()
	}
	callCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(v.ctx, cancel)()
	if callCtx.Err() != nil || v.ctx.Err() != nil || !v.active() {
		return nil, mobileHerLiveBrowserChanged()
	}
	body, _ := json.Marshal(params)
	reply, err := v.host.HerCall(callCtx, &herv1.CallRequest{ConnectionId: v.connection,
		Request: &herv1.Request{Method: method, Params: body}})
	if callCtx.Err() != nil || v.ctx.Err() != nil || !v.active() {
		return nil, mobileHerLiveBrowserChanged()
	}
	if err != nil {
		return nil, connect.NewError(connect.CodeOf(err), errors.New("the requested Her browser tab is unavailable"))
	}
	response := reply.GetResponse()
	if response.GetError().GetCode() == -32601 {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("this Her version does not support the approved browser view"))
	}
	if response == nil || response.GetError() != nil {
		return nil, mobileHerLiveBrowserChanged()
	}
	return response.GetResult(), nil
}

type mobileHerLiveBrowserTask struct {
	ID        string `json:"task_id"`
	Approvals []struct {
		Call string          `json:"call_id"`
		Name string          `json:"name"`
		Args json.RawMessage `json:"args"`
		Own  bool            `json:"own_browser"`
	} `json:"approvals"`
}

func (t MobileHerLiveBrowserTarget) approvalTask(raw []byte) string {
	var result struct {
		Session  string `json:"session_id"`
		Snapshot struct {
			Session struct {
				ID string `json:"session_id"`
			} `json:"session"`
			Task   *mobileHerLiveBrowserTask `json:"active_task"`
			Agents []struct {
				ID     string                    `json:"agent_id"`
				Status string                    `json:"status"`
				Task   *mobileHerLiveBrowserTask `json:"active_task"`
			} `json:"agents"`
		} `json:"snapshot"`
	}
	if len(raw) > 16<<20 || json.Unmarshal(raw, &result) != nil || result.Session != t.Session ||
		result.Snapshot.Session.ID != t.Session {
		return ""
	}
	task := result.Snapshot.Task
	if t.Agent != "" {
		task = nil
		for _, agent := range result.Snapshot.Agents {
			if agent.ID == t.Agent && agent.Status == "running" {
				task = agent.Task
				break
			}
		}
	}
	if task == nil || !validHerManualID(task.ID) {
		return ""
	}
	for _, approval := range task.Approvals {
		if approval.Call != t.Approval || approval.Own {
			continue
		}
		name, args := approval.Name, approval.Args
		if name == "call_tool" {
			var call struct {
				Name string          `json:"name"`
				Args json.RawMessage `json:"arguments"`
			}
			if json.Unmarshal(args, &call) != nil {
				return ""
			}
			name, args = call.Name, call.Args
		}
		var requested struct {
			User string  `json:"user"`
			Tab  *string `json:"tab"`
		}
		if name != "browser_wait" || json.Unmarshal(args, &requested) != nil || strings.TrimSpace(requested.User) == "" {
			continue
		}
		if requested.Tab == nil && t.Tab == "" || requested.Tab != nil && t.Tab != "" && *requested.Tab == t.Tab {
			return task.ID
		}
	}
	return ""
}

type mobileHerLiveBrowserEvent struct {
	Type   string                     `json:"type"`
	Task   string                     `json:"task_id"`
	Call   string                     `json:"call_id"`
	Agent  string                     `json:"agent_id"`
	Status string                     `json:"status"`
	Event  *mobileHerLiveBrowserEvent `json:"event"`
}

func (t MobileHerLiveBrowserTarget) invalidates(note *herv1.Notification, task string) bool {
	method := note.GetMethod()
	if method != "session/detached" && method != "session/event" {
		return false
	}
	var update struct {
		Session string                    `json:"session_id"`
		Event   mobileHerLiveBrowserEvent `json:"event"`
	}
	if json.Unmarshal(note.GetParams(), &update) != nil || update.Session != t.Session {
		return false
	}
	e := &update.Event
	if method == "session/detached" || e.Type == "session_closed" || e.Type == "idle" {
		return true
	}
	if t.Agent != "" {
		if e.Agent != t.Agent {
			return false
		}
		if e.Type == "agent_status" {
			return e.Status != "running"
		}
		if e.Type != "agent_event" || e.Event == nil {
			return false
		}
		e = e.Event
	}
	switch e.Type {
	case "approval_resolved", "tool_running", "tool_completed":
		return e.Call == t.Approval
	case "task_completed", "task_interrupted", "task_failed":
		return e.Task == task
	case "session_closed", "idle":
		return true
	}
	return false
}

func (v MobileHerLiveBrowserOpened) frame(raw []byte) (f MobileHerLiveBrowserFrame, ok bool) {
	if len(raw) > 3<<20 || json.Unmarshal(raw, &f) != nil || f.Session != v.Session || f.Tab != v.Tab ||
		f.Width <= 0 || f.Height <= 0 || f.Width > 8192 || f.Height > 8192 {
		return f, false
	}
	// Chrome reports the device viewport separately from the bounded JPEG.
	image, err := jpeg.DecodeConfig(base64.NewDecoder(base64.StdEncoding, strings.NewReader(f.Data)))
	if err != nil || image.Width <= 0 || image.Height <= 0 || image.Width > 960 || image.Height > 1280 {
		return f, false
	}
	f.URL, f.Title = mobileHerLiveBrowserLabel(f.URL, f.Title)
	return f, true
}

func mobileHerLiveBrowserLabel(address, title string) (string, string) {
	label := ""
	if len(address) <= 4096 {
		if u, err := url.Parse(address); err == nil && u.Hostname() != "" && (u.Scheme == "https" || u.Scheme == "http") {
			label = u.Scheme + "://" + u.Host
		}
	}
	characters := []rune(strings.Map(func(r rune) rune {
		if unicode.IsControl(r) || unicode.Is(unicode.Cf, r) {
			return -1
		}
		return r
	}, title))
	if len(characters) > 160 {
		characters = characters[:160]
	}
	return label, strings.TrimSpace(string(characters))
}
