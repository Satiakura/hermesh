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
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
)

func (c *Core) androidInterruptAndDispatch(input []byte, send bool, timeout time.Duration) ([]byte, string, string) {
	var args struct {
		Owner       string          `json:"owner"`
		Device      string          `json:"device"`
		Machine     string          `json:"machine"`
		Session     string          `json:"session"`
		Run         string          `json:"run"`
		CommandID   json.RawMessage `json:"commandId"`
		Text        json.RawMessage `json:"text"`
		Locale      json.RawMessage `json:"locale"`
		Attachments json.RawMessage `json:"attachments"`
		Quotes      json.RawMessage `json:"quotes"`
	}
	const invalid = "Select the exact running turn and a valid follow-up message."
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 256<<10 || !utf8.Valid(input) || decoder.Decode(&args) != nil || decoder.Decode(new(any)) != io.EOF ||
		args.Owner == "" || args.Device == "" || args.Machine == "" || args.Session == "" || args.Run == "" {
		return nil, "invalid_argument", invalid
	}
	target := &sessionv1.InterruptAndDispatchTarget{MachineId: args.Machine, SessionId: args.Session, RunId: args.Run}
	var req sessionv1.InterruptAndDispatchRequest
	if send {
		if json.Unmarshal(args.CommandID, &req.CommandId) != nil || req.CommandId == "" ||
			args.Text != nil && json.Unmarshal(args.Text, &req.Text) != nil ||
			args.Locale != nil && json.Unmarshal(args.Locale, &req.Locale) != nil {
			return nil, "invalid_argument", invalid
		}
		lists, _ := json.Marshal(struct {
			Attachments json.RawMessage `json:"attachments,omitempty"`
			Quotes      json.RawMessage `json:"quotes,omitempty"`
		}{args.Attachments, args.Quotes})
		var message sessionv1.InterruptAndDispatchRequest
		if protojson.Unmarshal(lists, &message) != nil {
			return nil, "invalid_argument", invalid
		}
		req.Target, req.Attachments, req.Quotes = target, message.Attachments, message.Quotes
	} else if args.CommandID != nil || args.Text != nil || args.Locale != nil || args.Attachments != nil || args.Quotes != nil {
		return nil, "invalid_argument", invalid
	}

	const unavailable = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 45*time.Second {
		timeout = 45 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	var reply proto.Message
	var err error
	if send {
		reply, err = c.o.MobileInterruptAndDispatch(ctx, args.Owner, args.Device, &req)
	} else {
		reply, err = c.o.CheckMobileInterruptAndDispatch(ctx, args.Owner, args.Device, target)
	}
	if lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		switch code := connect.CodeOf(err); code {
		case connect.CodeUnimplemented:
			return nil, code.String(), "Update Hermesh on this computer to interrupt and send."
		case connect.CodeFailedPrecondition, connect.CodeNotFound:
			return nil, code.String(), "The active turn changed. Your draft is still here."
		default:
			return nil, code.String(), "Could not confirm the selected turn action. Check the conversation before sending again."
		}
	}
	data, err := protojson.Marshal(reply)
	if err != nil {
		return nil, "internal", "Could not read the execution machine’s confirmation."
	}
	return data, "", ""
}
