package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/internal/owner"
	"google.golang.org/protobuf/encoding/protojson"
)

const herSendStageFolder = "her-send-staged"

var errHerSendStage = errors.New("invalid staged Her attachment")

func plainHerSendJSON(body []byte) bool {
	var send localv1.HerSendRequest
	return len(body) <= 512<<10 && protojson.Unmarshal(body, &send) == nil && len(send.LocalPaths) == 0 && len(send.Pictures) == 0
}

func (c *Core) herAttachmentBindingRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var target owner.MobileHerAttachmentTarget
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 1024 || !utf8.Valid(input) || decoder.Decode(&target) != nil ||
		decoder.Decode(new(any)) != io.EOF || !target.Valid() {
		return nil, "invalid_argument", "Select an exact Her conversation."
	}
	const paused = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 5*time.Second {
		timeout = 5 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	session, err := c.o.MobileHerAttachmentBinding(ctx, target)
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if err != nil {
		return nil, connect.CodeOf(err).String(), "Could not confirm the trusted Her conversation."
	}
	data, _ := json.Marshal(struct {
		Session string `json:"session,omitempty"`
	}{session})
	return data, "", ""
}

func (c *Core) herAttachedSendRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var send owner.MobileHerAttachedSend
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 512<<10 || !utf8.Valid(input) || decoder.Decode(&send) != nil ||
		decoder.Decode(new(any)) != io.EOF || !send.Valid() {
		return nil, "invalid_argument", "Select valid files or photos in the current Her conversation."
	}
	const paused = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 90*time.Second {
		timeout = 90 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	folder := send.StageScope()
	result, err := c.o.SendMobileHerAttachments(ctx, send, func(a owner.MobileHerAttachment) (io.ReadCloser, error) {
		return openMobileHerSendStage(c.privateDataDir, folder, a.StageID, a.Size)
	})
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if err != nil {
		code := connect.CodeOf(err)
		if code == connect.CodeFailedPrecondition {
			return nil, code.String(), "Could not verify the selected attachments or the current Her conversation."
		}
		return nil, code.String(), "Could not confirm that Her kept this message with its attachments."
	}
	return herAttachmentReceipt(send, result)
}

func herAttachmentReceipt(send owner.MobileHerAttachedSend, result *localv1.HerSendResponse) ([]byte, string, string) {
	const failed = "Could not confirm that Her kept this message with its attachments."
	type receipt struct {
		Delivered       bool            `json:"delivered,omitempty"`
		Waiting         json.RawMessage `json:"waiting,omitempty"`
		AttachmentCount int             `json:"attachmentCount"`
		ID              string          `json:"id"`
		Machine         string          `json:"machine"`
		Bot             string          `json:"bot"`
		Session         string          `json:"session"`
	}
	out := receipt{Delivered: result.GetDelivered(), AttachmentCount: len(send.Attachments), ID: send.ID,
		Machine: send.Machine, Bot: send.Bot, Session: send.Session}
	if row := result.GetWaiting(); row != nil {
		if out.Delivered || len(row.LocalPaths) != out.AttachmentCount || row.Id != out.ID ||
			row.MachineId != out.Machine || row.BotId != out.Bot || row.Conversation != out.Session {
			return nil, "internal", failed
		}
		// The implementation owns the private paths. Do not expose them as
		// an attachment source or receipt to the Android caller.
		row.LocalPaths = nil
		var err error
		out.Waiting, err = protojson.Marshal(row)
		if err != nil {
			return nil, "internal", failed
		}
	} else if !out.Delivered {
		return nil, "internal", failed
	}
	data, err := json.Marshal(out)
	if err != nil {
		return nil, "internal", failed
	}
	return data, "", ""
}

func openMobileHerSendStage(parent, scope, name string, size int64) (*os.File, error) {
	if !filepath.IsAbs(parent) || !validHerArchiveHex(scope, 64) || !validHerArchiveHex(name, 32) ||
		size <= 0 || size > 25<<20 {
		return nil, errHerSendStage
	}
	root, err := os.OpenRoot(parent)
	if err != nil {
		return nil, err
	}
	defer root.Close()
	folder, err := openPrivateStageDir(root, herSendStageFolder)
	if err != nil {
		return nil, err
	}
	defer folder.Close()
	stage, err := openPrivateStageDir(folder, scope)
	if err != nil {
		return nil, err
	}
	defer stage.Close()
	before, err := stage.Lstat(name)
	if err != nil || !before.Mode().IsRegular() || before.Size() != size {
		return nil, errHerSendStage
	}
	file, err := openHerSkillArchiveRead(stage, name)
	if err != nil {
		return nil, err
	}
	actual, statErr := file.Stat()
	after, lookupErr := stage.Lstat(name)
	if statErr != nil || lookupErr != nil || !actual.Mode().IsRegular() || !after.Mode().IsRegular() ||
		!os.SameFile(before, actual) || !os.SameFile(actual, after) || actual.Size() != size || after.Size() != size ||
		!onlyHerSkillArchiveLink(file, actual) {
		file.Close()
		return nil, errHerSendStage
	}
	return file, nil
}

func openPrivateStageDir(root *os.Root, name string) (*os.Root, error) {
	before, err := root.Lstat(name)
	if err != nil || !before.IsDir() {
		return nil, errHerSendStage
	}
	directory, err := root.OpenRoot(name)
	if err != nil {
		return nil, err
	}
	actual, err := directory.Stat(".")
	if err != nil || !os.SameFile(before, actual) {
		directory.Close()
		return nil, errHerSendStage
	}
	return directory, nil
}
