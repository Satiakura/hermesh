package owner

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"path"
	"strings"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/internal/peer"
)

type replyImageScopeKey struct{}

// WithReplyImageScope is used only by Android's in-process reply image preview.
func WithReplyImageScope(ctx context.Context, owner, device string) context.Context {
	return context.WithValue(WithSessionScope(ctx, owner, device), replyImageScopeKey{}, true)
}

func replyImageScoped(ctx context.Context) bool {
	scoped, _ := ctx.Value(replyImageScopeKey{}).(bool)
	return scoped
}

const maxReplyImageBytes = 10 << 20

func validScopedSessionFilePath(p string) bool {
	if len(p) > 1024 || !utf8.ValidString(p) || p == "" || p[0] == '/' || p[0] == '~' ||
		strings.ContainsAny(p, "\\:%<>\"|?*#") || strings.ContainsFunc(p, func(r rune) bool {
		return unicode.IsControl(r) || unicode.In(r, unicode.Cf, unicode.Zl, unicode.Zp) || r == utf8.RuneError
	}) {
		return false
	}
	for _, element := range strings.Split(p, "/") {
		if element == "" || strings.TrimSpace(element) != element || strings.HasSuffix(element, ".") ||
			strings.EqualFold(element, ".git") {
			return false
		}
		name, _, _ := strings.Cut(strings.ToLower(element), ".")
		switch name {
		case "con", "prn", "aux", "nul":
			return false
		}
		if len(name) == 4 && (strings.HasPrefix(name, "com") || strings.HasPrefix(name, "lpt")) && name[3] >= '1' && name[3] <= '9' {
			return false
		}
	}
	return true
}

func validReplyImagePath(p string) bool {
	if !validScopedSessionFilePath(p) {
		return false
	}
	switch strings.ToLower(path.Ext(p)) {
	case ".png", ".jpg", ".jpeg", ".gif", ".webp":
		return true
	}
	return false
}

type replyImageTarget struct {
	owner  *Owner
	engine *kernel.Engine
	peer   *peer.Machine
	run    uint32
}

func (s *ownerSessionService) currentFileReadOwner(ctx context.Context, expected *Owner) bool {
	o, err := s.scopedOwner(ctx)
	if ctx.Err() != nil || err != nil || o != expected {
		return false
	}
	o.mu.Lock()
	defer o.mu.Unlock()
	return !o.signedOut && !o.removed && !o.wiping && o.leavingPhase == ""
}

func (s *ownerSessionService) replyImageTarget(ctx context.Context, machine, session, run, file string) (*replyImageTarget, error) {
	if machine == "" || session == "" || run == "" || len(run) > 256 || !validReplyImagePath(file) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("select a relative raster image in an exact coding turn"))
	}
	o, err := s.scopedOwner(ctx)
	if err != nil {
		return nil, err
	}
	engine, actual, err := o.resolveMachineForSession(ctx, session)
	if err != nil {
		return nil, err
	}
	if actual != machine || !s.currentFileReadOwner(ctx, o) {
		return nil, replyImageChanged()
	}
	t := &replyImageTarget{owner: o, engine: engine}
	var projection *sessionv1.SessionProjection
	if engine != nil {
		projection, err = engine.GetSession(ctx, o.ownerPrincipal(), session)
	} else {
		t.peer, err = o.dialRemoteSessionMachine(ctx, machine)
		if err != nil {
			return nil, err
		}
		var current *sessionv1.GetSessionResponse
		current, err = t.peer.Session.GetSession(ctx, &sessionv1.GetSessionRequest{
			MachineId: machine, SessionId: session, Compact: true, ItemLimit: 1,
		})
		projection = current.GetProjection()
	}
	if err != nil {
		return nil, err
	}
	if !s.currentFileReadOwner(ctx, o) || projection.GetSession().GetMachineId() != machine ||
		projection.GetSession().GetSessionId() != session || projection.GetSession().GetOfflineQueued() {
		return nil, replyImageChanged()
	}
	for _, row := range projection.GetRuns() {
		if row.GetRunId() != run || row.GetSessionId() != session || row.GetOrdinal() == 0 {
			continue
		}
		switch row.GetStatus() {
		case sessionv1.RunStatus_RUN_STATUS_COMPLETED, sessionv1.RunStatus_RUN_STATUS_FAILED,
			sessionv1.RunStatus_RUN_STATUS_INTERRUPTED, sessionv1.RunStatus_RUN_STATUS_CANCELLED:
			t.run = row.GetOrdinal()
			return t, nil
		}
	}
	return nil, replyImageChanged()
}

func replyImageChanged() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected reply image or coding turn could not be verified"))
}

func (s *ownerSessionService) resolveReplyImage(ctx context.Context, req *sessionv1.ResolveFilesRequest) (*sessionv1.ResolveFilesResponse, error) {
	if len(req.GetPaths()) != 1 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("select one reply image"))
	}
	file := req.GetPaths()[0]
	t, err := s.replyImageTarget(ctx, req.GetMachineId(), req.GetSessionId(), req.GetRunId(), file)
	if err != nil {
		return nil, err
	}
	var response *sessionv1.ResolveFilesResponse
	if t.engine != nil {
		response, err = t.engine.ResolveFiles(ctx, t.owner.ownerPrincipal(), req)
	} else {
		response, err = t.peer.Session.ResolveFiles(ctx, req)
	}
	if err != nil {
		return nil, err
	}
	files := response.GetFiles()
	if !s.currentFileReadOwner(ctx, t.owner) || len(files) != 1 || files[0].GetAsked() != file ||
		files[0].GetPath() != file || files[0].GetKind() != sessionv1.FileRefKind_FILE_REF_KIND_FILE ||
		files[0].GetSize() == 0 ||
		files[0].GetTurn() != 0 && files[0].GetTurn() != t.run {
		return nil, replyImageChanged()
	}
	if files[0].GetSize() > maxReplyImageBytes {
		return nil, connect.NewError(connect.CodeResourceExhausted, errors.New("the reply image is too large"))
	}
	return &sessionv1.ResolveFilesResponse{Files: files}, nil
}

func (s *ownerSessionService) readReplyImage(ctx context.Context, req *sessionv1.ReadFileRequest) (*sessionv1.ReadFileResponse, error) {
	t, err := s.replyImageTarget(ctx, req.GetMachineId(), req.GetSessionId(), req.GetRunId(), req.GetPath())
	if err != nil {
		return nil, err
	}
	var response *sessionv1.ReadFileResponse
	if t.engine != nil {
		response, err = t.engine.ReadFile(ctx, t.owner.ownerPrincipal(), req)
	} else {
		response, err = t.peer.Session.ReadFile(ctx, req)
	}
	if err != nil {
		return nil, err
	}
	data := response.GetImage()
	if !s.currentFileReadOwner(ctx, t.owner) || response.GetPath() != req.GetPath() ||
		response.GetKind() != sessionv1.FileContentKind_FILE_CONTENT_KIND_IMAGE ||
		len(data) == 0 || len(data) > maxReplyImageBytes || uint64(len(data)) != response.GetSize() ||
		response.GetTurn() != 0 && response.GetTurn() != t.run ||
		!validReplyImageMime(data, response.GetMimeType()) {
		return nil, replyImageChanged()
	}
	sum := sha256.Sum256(data)
	if hex.EncodeToString(sum[:]) != response.GetHash() {
		return nil, replyImageChanged()
	}
	return &sessionv1.ReadFileResponse{Path: response.GetPath(), Size: response.GetSize(),
		Kind: response.GetKind(), MimeType: response.GetMimeType(), Image: data, Hash: response.GetHash(),
		Turn: response.GetTurn()}, nil
}

func validReplyImageMime(data []byte, mime string) bool {
	switch mime {
	case "image/png":
		return bytes.HasPrefix(data, []byte("\x89PNG\r\n\x1a\n"))
	case "image/jpeg":
		return bytes.HasPrefix(data, []byte("\xff\xd8\xff"))
	case "image/gif":
		return bytes.HasPrefix(data, []byte("GIF87a")) || bytes.HasPrefix(data, []byte("GIF89a"))
	case "image/webp":
		return len(data) >= 12 && bytes.HasPrefix(data, []byte("RIFF")) && string(data[8:12]) == "WEBP"
	}
	return false
}
