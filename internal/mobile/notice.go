package mobile

import (
	"crypto/ecdh"
	"encoding/json"
	"errors"
	"regexp"
	"strings"
	"unicode"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/pkg/identity"
)

// Matches the relay's push size limit. X25519 encapsulation and GCM's tag
// account for 48 bytes of the envelope before the small protobuf payload.
const maxSealedNotice = 3000

var errNotice = errors.New("invalid Hermesh notification")
var noticeQuestionMachine = regexp.MustCompile(`^m_[a-z2-7]{24}$`)
var noticeQuestionToken = regexp.MustCompile(`^[A-Za-z0-9_-]{1,128}$`)

// NoticePublicKey derives the registration key from app-private random bytes.
// Both operations are independent of the active mobile core and its network.
func NoticePublicKey(secret []byte) ([]byte, error) {
	key, err := ecdh.X25519().NewPrivateKey(secret)
	if err != nil {
		return nil, errNotice
	}
	return key.PublicKey().Bytes(), nil
}

type noticeView struct {
	Kind        string `json:"kind"`
	At          int64  `json:"at"`
	MachineID   string `json:"machineId,omitempty"`
	SessionID   string `json:"sessionId,omitempty"`
	QuestionID  string `json:"questionId,omitempty"`
	BotID       string `json:"botId,omitempty"`
	PairingCode string `json:"pairingCode,omitempty"`
	HerKind     string `json:"herKind,omitempty"`
	Title       string `json:"title,omitempty"`
	Text        string `json:"text,omitempty"`
}

// OpenNoticeJSON opens the same HPKE format as the iPhone extension. Expose
// only what the Android renderer and tap router consume, never a verification
// code, secret question, tool command or failure detail.
func OpenNoticeJSON(secret, sealed []byte) ([]byte, error) {
	if len(secret) != 32 || len(sealed) <= 48 || len(sealed) > maxSealedNotice {
		return nil, errNotice
	}
	n := &sessionv1.Notice{}
	if err := identity.OpenNotice(secret, sealed, n); err != nil || !n.GetAt().IsValid() {
		return nil, errNotice
	}
	v := noticeView{Kind: n.Kind, At: n.At.Seconds}
	switch v.Kind {
	case "pairing":
		if !noticeID(n.PairingCode) {
			return nil, errNotice
		}
		v.PairingCode = n.PairingCode
	case "her":
		if !noticeID(n.MachineId) || (n.BotId != "" && !noticeID(n.BotId)) {
			return nil, errNotice
		}
		v.MachineID, v.BotID = n.MachineId, n.BotId
		switch n.HerKind {
		case "message", "question", "approval":
			v.HerKind = n.HerKind
		}
		v.Title, v.Text = noticeText(n.BotName, 120), noticeText(n.Text, 300)
	case "session_started", "question", "session_request", "failure", "turn_done":
		if !noticeID(n.SessionId) || (n.MachineId != "" && !noticeID(n.MachineId)) {
			return nil, errNotice
		}
		v.SessionID, v.MachineID = n.SessionId, n.MachineId
		v.Title = noticeText(n.Title, 120)
		if v.Kind == "turn_done" {
			v.Text = noticeText(n.Text, 300)
		} else if v.Kind == "question" {
			items := n.GetQuestion().GetItems()
			if len(items) > 0 && !items[0].GetSecret() {
				v.Text = noticeText(items[0].GetText(), 300)
			}
			// This is a selection hint only. Labels never cross the notice
			// bridge: the authenticated execution machine supplies them later.
			if noticeQuestionMachine.MatchString(n.GetMachineId()) && noticeQuestionToken.MatchString(n.GetSessionId()) &&
				kernel.QuickCodingNoticeChoice(n.GetQuestion(), n.GetAt().AsTime()) != nil {
				v.QuestionID = n.GetQuestion().GetQuestionId()
			}
		}
	default:
		return nil, errNotice
	}
	return json.Marshal(v)
}

func noticeID(id string) bool {
	if id == "" || len(id) > 256 {
		return false
	}
	for _, r := range id {
		if !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '_' || r == '-' || r == '.' || r == ':') {
			return false
		}
	}
	return true
}

func noticeText(text string, maxRunes int) string {
	var clean strings.Builder
	for _, r := range text {
		if maxRunes == 0 {
			break
		}
		if unicode.IsSpace(r) {
			r = ' '
		} else if unicode.IsControl(r) || r >= 0x202a && r <= 0x202e || r >= 0x2066 && r <= 0x2069 {
			continue
		}
		clean.WriteRune(r)
		maxRunes--
	}
	return strings.Join(strings.Fields(clean.String()), " ")
}
