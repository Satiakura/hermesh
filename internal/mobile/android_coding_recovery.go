package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/owner"
	"google.golang.org/protobuf/encoding/protojson"
)

func (c *Core) recoverAndroidCodingTurn(payload []byte, timeout time.Duration) ([]byte, string, string) {
	var envelope struct {
		Owner   string `json:"ownerId"`
		Device  string `json:"deviceKeyId"`
		Request struct {
			Machine       string `json:"machineId"`
			Session       string `json:"sessionId"`
			FailedRun     string `json:"failedRunId"`
			Locale        string `json:"locale"`
			ExpectFailure string `json:"expectedFailureKind"`
			Selection     struct {
				Instance string `json:"instanceId"`
				Model    string `json:"model"`
			} `json:"modelSelection"`
		} `json:"request"`
	}
	const invalid = "Select the exact failed coding turn and a recovery model."
	decoder := json.NewDecoder(bytes.NewReader(payload))
	decoder.DisallowUnknownFields()
	if len(payload) > 2048 || !utf8.Valid(payload) || decoder.Decode(&envelope) != nil ||
		decoder.Decode(new(any)) != io.EOF || envelope.Owner == "" || envelope.Device == "" {
		return nil, "invalid_argument", invalid
	}
	r := envelope.Request
	req := &sessionv1.RecoverCodingTurnRequest{
		MachineId: r.Machine, SessionId: r.Session, FailedRunId: r.FailedRun, Locale: r.Locale,
		ExpectedFailureKind: sessionv1.FailureKind(sessionv1.FailureKind_value[r.ExpectFailure]),
		ModelSelection:      &sessionv1.ModelSelection{InstanceId: r.Selection.Instance, Model: r.Selection.Model},
	}
	if !owner.ValidAndroidCodingRecoveryRequest(req) {
		return nil, "invalid_argument", invalid
	}
	const paused = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 35*time.Second {
		timeout = 35 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	reply, err := c.o.RecoverAndroidCodingTurn(ctx, envelope.Owner, envelope.Device, req)
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if err != nil {
		code := connect.CodeOf(err)
		switch code {
		case connect.CodeUnimplemented:
			return nil, code.String(), "Update Hermesh on this computer to recover with another model."
		case connect.CodeFailedPrecondition, connect.CodeNotFound, connect.CodeAborted:
			return nil, code.String(), "The failed turn or selected recovery model changed. Check the session and try again."
		default:
			return nil, code.String(), "Could not confirm the selected coding recovery. Check the session before trying again."
		}
	}
	data, err := protojson.Marshal(reply)
	if err != nil {
		return nil, "internal", "Could not read the execution machine’s recovery confirmation."
	}
	return data, "", ""
}
