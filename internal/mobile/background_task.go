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
	"google.golang.org/protobuf/types/known/timestamppb"
)

func (c *Core) androidStopBackgroundTask(input []byte, stop bool, timeout time.Duration) ([]byte, string, string) {
	var args struct {
		Owner             string          `json:"owner"`
		Device            string          `json:"device"`
		Machine           string          `json:"machine"`
		Session           string          `json:"session"`
		Run               string          `json:"run"`
		Task              string          `json:"task"`
		Item              string          `json:"item"`
		StartedAt         string          `json:"startedAt"`
		ProviderSessionID json.RawMessage `json:"providerSessionId"`
		CommandID         json.RawMessage `json:"commandId"`
	}
	const invalid = "Select one exact background task in the current session."
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 2048 || !utf8.Valid(input) || decoder.Decode(&args) != nil || decoder.Decode(new(any)) != io.EOF ||
		args.Owner == "" || args.Device == "" || args.Machine == "" || args.Session == "" ||
		args.Run == "" || args.Task == "" || args.Item == "" || len(args.StartedAt) > 40 {
		return nil, "invalid_argument", invalid
	}
	started, err := time.Parse(time.RFC3339Nano, args.StartedAt)
	if err != nil {
		return nil, "invalid_argument", invalid
	}
	target := &sessionv1.ExactBackgroundTaskTarget{
		MachineId: args.Machine, SessionId: args.Session, RunId: args.Run,
		TaskId: args.Task, ItemId: args.Item, StartedAt: timestamppb.New(started),
	}
	req := &sessionv1.StopExactBackgroundTaskRequest{Target: target}
	if stop {
		if json.Unmarshal(args.CommandID, &req.CommandId) != nil || req.CommandId == "" ||
			json.Unmarshal(args.ProviderSessionID, &target.ProviderSessionId) != nil || target.ProviderSessionId == "" {
			return nil, "invalid_argument", invalid
		}
	} else if args.CommandID != nil || args.ProviderSessionID != nil {
		return nil, "invalid_argument", invalid
	}
	const unavailable = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 20*time.Second {
		timeout = 20 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	var reply proto.Message
	if stop {
		reply, err = c.o.MobileStopExactBackgroundTask(ctx, args.Owner, args.Device, req)
	} else {
		reply, err = c.o.CheckMobileStopBackgroundTask(ctx, args.Owner, args.Device, target)
	}
	if lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		switch code := connect.CodeOf(err); code {
		case connect.CodeUnimplemented:
			return nil, code.String(), "This computer cannot stop this background task individually."
		case connect.CodeFailedPrecondition, connect.CodeNotFound:
			return nil, code.String(), "The selected background task is no longer available for individual stop."
		default:
			return nil, code.String(), "The stop request could not be confirmed. Check the live task state."
		}
	}
	data, err := protojson.Marshal(reply)
	if err != nil {
		return nil, "internal", "Could not read the execution machine’s confirmation."
	}
	return data, "", ""
}
