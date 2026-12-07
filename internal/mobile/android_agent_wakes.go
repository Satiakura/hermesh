package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"strconv"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"

	"github.com/hermeshai/hermesh/internal/owner"
)

func (c *Core) androidAgentWakes(method string, data []byte, timeout time.Duration) ([]byte, string, string) {
	exact := method != "AndroidListAgentWakes"
	invalid := "The exact workspace, trusted device, and grant are required."
	unavailable := "Could not verify wake status for this agent."
	if exact {
		invalid = "The exact workspace, trusted device, grant, and wake configuration are required."
	}
	switch method {
	case "AndroidStopAgentWake":
		unavailable = "Could not verify that this wake was stopped."
	case "AndroidCheckAgentWake":
		unavailable = "Could not verify the result of this wake attempt."
	}
	if len(data) > 1024 || !utf8.Valid(data) {
		return nil, "invalid_argument", invalid
	}
	var target owner.AndroidAgentWakeTarget
	var selected, revision, version string
	fields := map[string]*string{
		"owner": &target.Owner, "device": &target.Device, "grantId": &target.GrantID, "clientId": &target.ClientID,
	}
	if exact {
		fields["name"], fields["revision"] = &selected, &revision
	}
	if method == "AndroidCheckAgentWake" {
		fields["grantVersion"] = &version
	}
	dec := json.NewDecoder(bytes.NewReader(data))
	if tok, err := dec.Token(); err != nil || tok != json.Delim('{') {
		return nil, "invalid_argument", invalid
	}
	for dec.More() {
		key, err := dec.Token()
		name, ok := key.(string)
		value := fields[name]
		if err != nil || !ok || value == nil {
			return nil, "invalid_argument", invalid
		}
		token, err := dec.Token()
		if *value, ok = token.(string); err != nil || !ok {
			return nil, "invalid_argument", invalid
		}
		delete(fields, name)
	}
	if tok, err := dec.Token(); err != nil || tok != json.Delim('}') || len(fields) != 0 ||
		dec.Decode(new(any)) != io.EOF || !target.Valid() || exact && !owner.ValidAndroidWakeSelection(selected, revision) {
		return nil, "invalid_argument", invalid
	}
	var grantVersion uint64
	if method == "AndroidCheckAgentWake" {
		var err error
		grantVersion, err = strconv.ParseUint(version, 10, 64)
		if err != nil || grantVersion == 0 || strconv.FormatUint(grantVersion, 10) != version {
			return nil, "invalid_argument", invalid
		}
	}
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 15*time.Second {
		timeout = 15 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	var reply *owner.AndroidAgentWakes
	var err error
	switch method {
	case "AndroidCheckAgentWake":
		reply, err = c.o.CheckAndroidAgentWake(ctx, target, selected, revision, grantVersion)
	case "AndroidStopAgentWake":
		reply, err = c.o.StopAndroidAgentWake(ctx, target, selected, revision)
	default:
		reply, err = c.o.ReadAndroidAgentWakes(ctx, target)
	}
	if ctx.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		return nil, connect.CodeOf(err).String(), unavailable
	}
	result, err := json.Marshal(reply)
	if err != nil {
		return nil, "internal", unavailable
	}
	return result, "", ""
}
