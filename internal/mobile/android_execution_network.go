package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/encoding/protojson"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	"github.com/hermeshai/hermesh/internal/owner"
)

const (
	androidReadExecutionNetwork = "AndroidReadExecutionNetwork"
	androidSetExecutionNetwork  = "AndroidSetExecutionNetwork"
	androidTestExecutionNetwork = "AndroidTestExecutionNetwork"
)

func (c *Core) androidExecutionNetwork(method string, data []byte, timeout time.Duration) ([]byte, string, string) {
	const invalid = "The exact workspace, computer, and network setting are required."
	const unavailable = "Could not verify the network setting on this computer."
	const changed = "The selected workspace, computer, or network settings changed."
	const unsupported = "This computer does not support these network settings."
	if len(data) > 16<<10 || !utf8.Valid(data) {
		return nil, "invalid_argument", invalid
	}
	input, ok := androidNetworkFields(data)
	if !ok {
		return nil, "invalid_argument", invalid
	}
	var target owner.AndroidExecutionNetworkTarget
	for key, dest := range map[string]*string{
		"ownerId": &target.Owner, "deviceKeyId": &target.Device, "machineId": &target.Machine, "agent": &target.Agent,
	} {
		if !androidNetworkValue(input, key, dest) {
			return nil, "invalid_argument", invalid
		}
	}
	var config *identityv1.NetworkProxyConfig
	if method == androidSetExecutionNetwork || method == androidTestExecutionNetwork {
		fields, ok := androidNetworkFields(input["config"])
		var mode string
		if !ok || !androidNetworkValue(fields, "mode", &mode) {
			return nil, "invalid_argument", invalid
		}
		if _, exists := identityv1.ProxyMode_value[mode]; !exists {
			return nil, "invalid_argument", invalid
		}
		config = new(identityv1.NetworkProxyConfig)
		if err := protojson.Unmarshal(input["config"], config); err != nil {
			return nil, "invalid_argument", invalid
		}
		delete(input, "config")
	}
	var expected owner.AndroidExecutionProxyState
	_, expectTest := input["expected"]
	if method == androidSetExecutionNetwork || method == androidTestExecutionNetwork && expectTest {
		fields, ok := androidNetworkFields(input["expected"])
		delete(fields, "detectedSystemUrl") // System detection isn't part of a stored configuration.
		if !ok || !androidNetworkValue(fields, "mode", &expected.Mode) ||
			!androidNetworkValue(fields, "url", &expected.URL) ||
			!androidNetworkValue(fields, "username", &expected.Username) ||
			!androidNetworkValue(fields, "hasPassword", &expected.HasPassword) ||
			!androidNetworkValue(fields, "bypassList", &expected.BypassList) || len(fields) != 0 {
			return nil, "invalid_argument", invalid
		}
		delete(input, "expected")
	}
	if len(input) != 0 {
		return nil, "invalid_argument", invalid
	}
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 40*time.Second {
		timeout = 40 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	var result any
	var err error
	switch method {
	case androidReadExecutionNetwork:
		result, err = c.o.ReadAndroidExecutionNetwork(ctx, target)
	case androidSetExecutionNetwork:
		result, err = c.o.SetAndroidExecutionNetwork(ctx, target, config, expected)
	case androidTestExecutionNetwork:
		var reviewed *owner.AndroidExecutionProxyState
		if expectTest {
			reviewed = &expected
		}
		result, err = c.o.TestAndroidExecutionNetwork(ctx, target, config, reviewed)
	}
	if ctx.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		code := connect.CodeOf(err)
		message := unavailable
		switch code {
		case connect.CodeInvalidArgument:
			message = invalid
		case connect.CodeFailedPrecondition:
			message = changed
		case connect.CodeUnimplemented:
			message = unsupported
		}
		return nil, code.String(), message
	}
	wire, err := json.Marshal(result)
	if err != nil {
		return nil, "internal", unavailable
	}
	return wire, "", ""
}

// Strictly read an object without accepting duplicated fields or trailing JSON.
func androidNetworkFields(data []byte) (map[string]json.RawMessage, bool) {
	dec := json.NewDecoder(bytes.NewReader(data))
	if tok, err := dec.Token(); err != nil || tok != json.Delim('{') {
		return nil, false
	}
	fields := make(map[string]json.RawMessage)
	for dec.More() {
		tok, err := dec.Token()
		key, ok := tok.(string)
		var value json.RawMessage
		if err != nil || !ok || fields[key] != nil || dec.Decode(&value) != nil || bytes.Equal(value, []byte("null")) {
			return nil, false
		}
		fields[key] = value
	}
	if tok, err := dec.Token(); err != nil || tok != json.Delim('}') || dec.Decode(new(any)) != io.EOF {
		return nil, false
	}
	return fields, true
}

func androidNetworkValue(fields map[string]json.RawMessage, key string, value any) bool {
	raw, ok := fields[key]
	delete(fields, key)
	return ok && json.Unmarshal(raw, value) == nil
}
