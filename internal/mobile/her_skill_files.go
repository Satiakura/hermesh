package mobile

import (
	"bytes"
	"context"
	"encoding/hex"
	"encoding/json"
	"io"
	"strings"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/owner"
)

func (c *Core) herSkillFilesRequest(read bool, input []byte, timeout time.Duration) ([]byte, string, string) {
	var request struct {
		owner.MobileHerModelTarget
		Ref     string          `json:"ref"`
		FileRef json.RawMessage `json:"fileRef"`
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	var fileRef string
	if len(input) > 768 || !utf8.Valid(input) || decoder.Decode(&request) != nil || decoder.Decode(new(any)) != io.EOF ||
		request.Owner == "" || request.Device == "" || request.Machine == "" || !herSkillFileRef(request.Ref) ||
		read && (json.Unmarshal(request.FileRef, &fileRef) != nil || !herSkillFileRef(fileRef)) ||
		!read && request.FileRef != nil {
		return nil, "invalid_argument", "Select a skill or a listed file in the current Her environment."
	}
	lease := c.mobileForegroundLease()
	const unavailable = "The workspace is paused or changing."
	if lease == nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 20*time.Second {
		timeout = 20 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	var result any
	var err error
	if read {
		result, err = c.o.ReadMobileHerSkillFile(ctx, request.MobileHerModelTarget, request.Ref, fileRef)
	} else {
		result, err = c.o.ListMobileHerSkillFiles(ctx, request.MobileHerModelTarget, request.Ref)
	}
	if lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		code := connect.CodeOf(err)
		if code == connect.CodeUnimplemented {
			return nil, code.String(), "This machine does not support reading Her skill files."
		}
		if code == connect.CodeFailedPrecondition {
			return nil, code.String(), "The skill or file changed, or the file is not plain text."
		}
		return nil, code.String(), "Could not read Her skill files."
	}
	data, err := json.Marshal(result)
	if err != nil {
		return nil, "internal", "Could not read Her skill files."
	}
	return data, "", ""
}

func herSkillFileRef(ref string) bool {
	if len(ref) != 64 || strings.ToLower(ref) != ref {
		return false
	}
	_, err := hex.DecodeString(ref)
	return err == nil
}
