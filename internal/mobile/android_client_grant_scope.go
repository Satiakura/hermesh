package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/encoding/protojson"

	"github.com/hermeshai/hermesh/internal/owner"
)

func (c *Core) androidUpdateClientGrantScope(data []byte, timeout time.Duration) ([]byte, string, string) {
	const (
		invalid = "The exact reviewed grant and all three access selections are required."
		failed  = "Could not confirm the grant change. Check the latest access before retrying."
	)
	if len(data) > 48<<10 || !utf8.Valid(data) {
		return nil, "invalid_argument", invalid
	}
	var edit owner.AndroidClientGrantScope
	fields := map[string]any{
		"owner": &edit.Owner, "device": &edit.Device, "grantId": &edit.GrantID, "clientId": &edit.ClientID,
		"expectedVersion": &edit.ExpectedVersion, "machineIds": &edit.Machines, "projectIds": &edit.Projects, "agents": &edit.Agents,
	}
	dec := json.NewDecoder(bytes.NewReader(data))
	if tok, err := dec.Token(); err != nil || tok != json.Delim('{') {
		return nil, "invalid_argument", invalid
	}
	for dec.More() {
		key, err := dec.Token()
		name, ok := key.(string)
		value := fields[name]
		if err != nil || !ok || value == nil || dec.Decode(value) != nil {
			return nil, "invalid_argument", invalid
		}
		delete(fields, name)
	}
	if tok, err := dec.Token(); err != nil || tok != json.Delim('}') || len(fields) != 0 ||
		dec.Decode(new(any)) != io.EOF || !edit.Valid() {
		return nil, "invalid_argument", invalid
	}
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", failed
	}
	if timeout <= 0 || timeout > 90*time.Second {
		timeout = 90 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	reply, err := c.o.UpdateAndroidClientGrantScope(ctx, edit)
	if ctx.Err() != nil {
		return nil, "unavailable", failed
	}
	if errors.Is(err, owner.ErrSigningRejected) {
		return nil, "permission_denied", "The signing request was declined."
	}
	if err != nil {
		return nil, connect.CodeOf(err).String(), failed
	}
	result, err := protojson.Marshal(reply)
	if err != nil {
		return nil, "internal", failed
	}
	return result, "", ""
}
