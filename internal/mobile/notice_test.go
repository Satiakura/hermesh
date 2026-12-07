package mobile

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"testing"
	"time"

	"google.golang.org/protobuf/types/known/timestamppb"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

func TestAndroidNoticeOpen(t *testing.T) {
	// Independently generated RFC 9180 fixture, also opened through arm64 JNI
	// in NotificationSealTests, before the owner core is started.
	decode := func(text string) []byte {
		t.Helper()
		blob, err := base64.StdEncoding.DecodeString(text)
		if err != nil {
			t.Fatal(err)
		}
		return blob
	}
	secret := decode("AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=")
	wantPublic := decode("B6N8vBQgk8i3VdwbEOhstCY3StFqqFPtC9/AsrhtHHw=")
	sealed := decode("VxR2nRFr92Q2rnS8eT0sMK0ZA8WaxSc4BcfiaYtBDDbKuBonJz23qYHl5vDF9EGlSH6BCHajky7PAvhHZ6Bi9H+ugF1WHOeZNoFLN5HPXCpAD/Ic4nJQ2W5bEM+rjX/TR+UjNHjN/DqgmUlGPJRIqGGEuJlHUzNNSQqWc2Ufhi60W0ZhMZP8VJF32zg7m90em4E4aNheRF1O")
	public, err := NoticePublicKey(secret)
	if err != nil || !bytes.Equal(public, wantPublic) {
		t.Fatalf("notice public key did not match the X25519 fixture: %v", err)
	}
	read := func(blob []byte) noticeView {
		t.Helper()
		raw, err := OpenNoticeJSON(secret, blob)
		if err != nil {
			t.Fatal(err)
		}
		if bytes.Contains(raw, []byte("SYNTHETIC-VERIFY")) || bytes.Contains(raw, []byte("SYNTHETIC-SECRET")) {
			t.Fatal("a notification preview included confidential details")
		}
		var result noticeView
		if err := json.Unmarshal(raw, &result); err != nil {
			t.Fatal(err)
		}
		return result
	}
	question := read(sealed)
	if question.Kind != "question" || question.SessionID != "s_fixture" || question.MachineID != "" ||
		question.At != 1780000000 || question.Title != "Fixture title" || question.Text != "Which file?" {
		t.Fatalf("unexpected notification preview: %+v", question)
	}
	bad := bytes.Clone(sealed)
	bad[len(bad)-1] ^= 1
	for _, invalid := range [][]byte{bad, sealed[:48], bytes.Repeat([]byte{1}, maxSealedNotice+1)} {
		if _, err := OpenNoticeJSON(secret, invalid); err == nil {
			t.Fatal("invalid ciphertext was accepted")
		}
	}
	if _, err := OpenNoticeJSON(make([]byte, 32), sealed); err == nil {
		t.Fatal("notification opened with a different profile key")
	}
	now := timestamppb.New(time.Unix(1780000000, 0))
	for _, n := range []*sessionv1.Notice{
		{Kind: "pairing", At: now, PairingCode: "TEST-ONLY-CODE", VerificationCode: "SYNTHETIC-VERIFY"},
		{Kind: "her", At: now, MachineId: "m_fixture", BotId: "her", BotName: "Her", HerKind: "approval"},
		{Kind: "question", At: now, SessionId: "s_fixture", Question: &sessionv1.Question{
			Items: []*sessionv1.QuestionItem{{Secret: true, Text: "SYNTHETIC-SECRET"}},
		}},
		{Kind: "session_request", At: now, SessionId: "s_fixture", RequestKind: "tool_cmd", Text: "SYNTHETIC-SECRET"},
		{Kind: "failure", At: now, SessionId: "s_fixture", FailureMessage: "SYNTHETIC-SECRET"},
		{Kind: "turn_done", At: now, SessionId: "s_fixture", Text: "Done"},
		{Kind: "session_started", At: now, SessionId: "s_fixture"},
	} {
		ciphertext, err := identity.SealNotice(public, n)
		if err != nil {
			t.Fatal(err)
		}
		result := read(ciphertext)
		if result.Kind != n.Kind || result.SessionID != n.SessionId || result.MachineID != n.MachineId ||
			result.PairingCode != n.PairingCode || result.HerKind != n.HerKind || result.BotID != n.BotId {
			t.Fatalf("routing fields do not match the renderer contract: %+v", result)
		}
	}
}

func TestAndroidNoticeQuickReviewHintDoesNotExposeOptions(t *testing.T) {
	secret := bytes.Repeat([]byte{14}, 32)
	public, err := NoticePublicKey(secret)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	for _, test := range []struct {
		name string
		edit func(*sessionv1.Notice)
		want string
	}{
		{"exact question", func(*sessionv1.Notice) {}, "req_fixture"},
		{"old host gives no machine", func(n *sessionv1.Notice) { n.MachineId = "" }, ""},
		{"no scoped gate", func(n *sessionv1.Notice) { n.Question.ScopedQuickAnswerAvailable = false }, ""},
		{"secret", func(n *sessionv1.Notice) { n.Question.Items[0].Secret = true }, ""},
		{"multiple choice", func(n *sessionv1.Notice) { n.Question.Items[0].MultiSelect = true }, ""},
		{"later required", func(n *sessionv1.Notice) { n.Question.Items[1].Optional = false }, ""},
		{"expired", func(n *sessionv1.Notice) { n.Question.ExpiresAt = timestamppb.New(now.Add(-time.Minute)) }, ""},
		{"different notice kind", func(n *sessionv1.Notice) { n.Kind = "session_request" }, ""},
	} {
		t.Run(test.name, func(t *testing.T) {
			n := &sessionv1.Notice{Kind: "question", At: timestamppb.New(now), MachineId: "m_aaaaaaaaaaaaaaaaaaaaaaaa",
				SessionId: "s_aaaaaaaa_fixture", Question: &sessionv1.Question{QuestionId: "req_fixture",
					ScopedQuickAnswerAvailable: true, LocalAnswerAvailable: true,
					Items: []*sessionv1.QuestionItem{{Id: "private-item", Options: []*sessionv1.QuestionOption{{Label: "PRIVATE-OPTION"}}},
						{Id: "note", Optional: true}}}}
			test.edit(n)
			sealed, err := identity.SealNotice(public, n)
			if err != nil {
				t.Fatal(err)
			}
			result, err := OpenNoticeJSON(secret, sealed)
			if err != nil {
				t.Fatal(err)
			}
			var view noticeView
			if json.Unmarshal(result, &view) != nil || view.QuestionID != test.want {
				t.Fatalf("unexpected exact question hint: %s", result)
			}
			if bytes.Contains(result, []byte("PRIVATE-OPTION")) || bytes.Contains(result, []byte("private-item")) {
				t.Fatal("untrusted notification response exposes option data")
			}
		})
	}
}
