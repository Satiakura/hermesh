package owner

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"regexp"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/pkg/identity"
)

var (
	keptHerDisplayDevice  = regexp.MustCompile(`^[a-z2-7]{52}$`)
	keptHerDisplayBot     = regexp.MustCompile(`^[A-Za-z0-9_-]{1,64}$`)
	keptHerDisplaySession = regexp.MustCompile(`^[A-Za-z0-9_.:-]{1,128}$`)
)

// Bound the single snapshot crossing JNI before copying its bytes out of SQLite.
const maxKeptHerDisplayBytes = 32 << 20

type MobileKeptHerMainTarget struct {
	Owner   string `json:"owner"`
	Device  string `json:"device"`
	Machine string `json:"machine"`
	Bot     string `json:"bot"`
	Session string `json:"session"`
}

func (t MobileKeptHerMainTarget) Valid() bool {
	return screenID(t.Owner, 'o') && keptHerDisplayDevice.MatchString(t.Device) && screenID(t.Machine, 'm') &&
		(t.Bot == "" || keptHerDisplayBot.MatchString(t.Bot)) &&
		(t.Session == "" || keptHerDisplaySession.MatchString(t.Session))
}

type MobileKeptHerMainDisplay struct {
	MobileKeptHerMainTarget
	Snapshot json.RawMessage `json:"snapshot"`
}

// MobileReadKeptHerMainForDisplay returns the last verified local main
// transcript, stamped with the workspace and device that read it. The receipt
// applies only to these exact bytes and never grants a connected Her route.
func (d *Device) MobileReadKeptHerMainForDisplay(ctx context.Context, target MobileKeptHerMainTarget) (*MobileKeptHerMainDisplay, error) {
	if !target.Valid() {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid kept Her history target"))
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected Her history changed"))
	missing := connect.NewError(connect.CodeNotFound, errors.New("there is no verified main Her history on this device"))

	d.mu.Lock()
	defer d.mu.Unlock()
	o := d.profiles[d.current]
	if o == nil || ctx.Err() != nil {
		return nil, changed
	}
	o.mu.Lock()
	defer o.mu.Unlock()
	if o.ownerID != target.Owner || o.rootPub == nil || identity.KeyID(o.rootPub) != target.Device ||
		o.signedOut || o.removed || o.wiping || o.leavingPhase != "" {
		return nil, changed
	}
	o.herMu.Lock()
	defer o.herMu.Unlock()
	if seen := o.herSeen[target.Machine]; seen != nil && !seen.GetEnabled() {
		return nil, missing
	}

	var bot, snapshot []byte
	var mainBot, mainSession string
	var size int64
	err := o.st.db.QueryRowContext(ctx, `SELECT b.bot,c.main_bot_id,c.main_session_id,length(c.snapshot),
CASE WHEN length(c.snapshot)<=? THEN c.snapshot END
FROM her_bots b JOIN her_conversations c USING(machine_id)
WHERE b.machine_id=? AND c.main_bot_id<>'' AND c.main_session_id<>''`,
		maxKeptHerDisplayBytes, target.Machine).Scan(&bot, &mainBot, &mainSession, &size, &snapshot)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, missing
	}
	if err != nil {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("could not read kept Her history"))
	}
	b := decodeKeptHerBot(bot)
	if !b.Default || b.ID != mainBot || !keptHerDisplayBot.MatchString(mainBot) ||
		!keptHerDisplaySession.MatchString(mainSession) || b.SessionID != "" && b.SessionID != mainSession {
		return nil, missing
	}
	if target.Bot != "" && target.Bot != mainBot || target.Session != "" && target.Session != mainSession {
		return nil, changed
	}
	if size > maxKeptHerDisplayBytes {
		return nil, connect.NewError(connect.CodeResourceExhausted, errors.New("kept Her history exceeds the display limit"))
	}
	var header struct {
		Session struct {
			ID string `json:"session_id"`
		} `json:"session"`
	}
	if json.Unmarshal(snapshot, &header) != nil || header.Session.ID != mainSession {
		return nil, missing
	}
	if ctx.Err() != nil {
		return nil, changed
	}
	target.Bot, target.Session = mainBot, mainSession
	return &MobileKeptHerMainDisplay{MobileKeptHerMainTarget: target, Snapshot: snapshot}, nil
}
