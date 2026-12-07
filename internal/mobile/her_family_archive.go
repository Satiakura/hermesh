package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"regexp"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/owner"
)

const (
	previewHerFamilyArchive = "AndroidPreviewHerFamilyArchive"
	commitHerFamilyArchive  = "AndroidCommitHerFamilyArchive"
	undoHerFamilyArchive    = "AndroidUndoHerFamilyArchive"
)

var herFamilyArchiveToken = regexp.MustCompile(`^[A-Za-z0-9_-]{1,128}$`)

func (c *Core) herFamilyArchiveRequest(method string, data []byte, timeout time.Duration) ([]byte, string, string) {
	const (
		invalid = "Review the selected Her conversation and its delegated sessions."
		paused  = "The workspace is paused or changing."
	)
	if len(data) > 1024 || !utf8.Valid(data) {
		return nil, "invalid_argument", invalid
	}
	var scope owner.MobileHerFamilyScope
	var token string
	fields := map[string]*string{"owner": &scope.Owner, "device": &scope.Device,
		"machine": &scope.Machine, "session": &scope.Session}
	switch method {
	case previewHerFamilyArchive:
	case commitHerFamilyArchive:
		fields["review"] = &token
	case undoHerFamilyArchive:
		fields["receipt"] = &token
	default:
		return nil, "invalid_argument", invalid
	}
	dec := json.NewDecoder(bytes.NewReader(data))
	if tok, err := dec.Token(); err != nil || tok != json.Delim('{') {
		return nil, "invalid_argument", invalid
	}
	for dec.More() {
		key, err := dec.Token()
		name, ok := key.(string)
		dst := fields[name]
		if err != nil || !ok || dst == nil || dec.Decode(dst) != nil {
			return nil, "invalid_argument", invalid
		}
		delete(fields, name)
	}
	if tok, err := dec.Token(); err != nil || tok != json.Delim('}') || len(fields) != 0 ||
		dec.Decode(new(any)) != io.EOF || !scope.Valid() || method != previewHerFamilyArchive && !herFamilyArchiveToken.MatchString(token) {
		return nil, "invalid_argument", invalid
	}
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 30*time.Second {
		timeout = 30 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	var result any
	var err error
	switch method {
	case previewHerFamilyArchive:
		result, err = c.o.PreviewMobileHerFamilyArchive(ctx, scope)
	case commitHerFamilyArchive:
		result, err = c.o.CommitMobileHerFamilyArchive(ctx, scope, token)
	case undoHerFamilyArchive:
		result, err = c.o.UndoMobileHerFamilyArchive(ctx, scope, token)
	}
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if err != nil {
		code := connect.CodeOf(err)
		detail := "Could not confirm the Her conversation archive. Check the conversation before trying again."
		switch code {
		case connect.CodeUnimplemented:
			detail = "Update Hermesh on the execution computers to archive this conversation with its delegated sessions."
		case connect.CodeFailedPrecondition, connect.CodeNotFound, connect.CodeAborted:
			detail = "The conversation, its delegated sessions or the trusted workspace changed. Review it again."
		}
		return nil, code.String(), detail
	}
	reply, err := json.Marshal(result)
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if err != nil {
		return nil, "internal", "Could not read the archive result."
	}
	return reply, "", ""
}
