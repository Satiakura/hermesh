package herhost

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"syscall"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

// MemoryPageReadMethod is Hermesh's owner-only read over HerCall. Unlike the
// kernel's generic files/read, it can only read a listed page of this bot.
const MemoryPageReadMethod = "hermesh/memory_read_page"

const MemoryPageLimit = 128 << 10

type MemoryPageRequest struct {
	BotID     string `json:"bot_id"`
	SessionID string `json:"session_id"`
	Name      string `json:"name"`
}

type memoryPageScope struct {
	BotID      string `json:"bot_id"`
	SessionID  string `json:"session_id"`
	clear      atomic.Pointer[memoryClearProof]
	routine    atomic.Pointer[routineRemoveProof]
	mainClear  atomic.Pointer[mainClearProof]
	manualCard atomic.Pointer[herManualCardProof]
}

var retiredMemoryPageScope = &memoryPageScope{}

func ValidMemoryPageName(name string) bool {
	if name == "" || len(name) > 255 || name != strings.TrimSpace(name) || strings.HasPrefix(name, ".") ||
		strings.ContainsAny(name, "/\\:") || strings.EqualFold(name, "MEMORY.md") ||
		strings.ContainsFunc(name, func(c rune) bool { return unicode.IsControl(c) || unicode.Is(unicode.Cf, c) }) {
		return false
	}
	switch strings.ToLower(filepath.Ext(name)) {
	case ".md", ".markdown", ".txt":
		return true
	default:
		return false
	}
}

func (c *conn) bindMemoryPageScope(setup []*herv1.Request, responses []*herv1.Response) {
	// Android opens the active bot with one bots/open on this connection.
	if len(setup) != 1 || len(responses) != 1 || setup[0].GetMethod() != "bots/open" || responses[0].GetError() != nil {
		return
	}
	var bot memoryPageScope
	var session memoryPageScope
	if json.Unmarshal(setup[0].GetParams(), &bot) == nil && botID.MatchString(bot.BotID) &&
		json.Unmarshal(responses[0].GetResult(), &session) == nil && session.SessionID != "" {
		bot.SessionID = session.SessionID
		c.memory.CompareAndSwap(nil, &bot)
	}
}

func (c *conn) forgetMemoryPageScope(params json.RawMessage) {
	var request memoryPageScope
	if json.Unmarshal(params, &request) != nil || request.SessionID == "" {
		return
	}
	for {
		scope := c.memory.Load()
		if scope == retiredMemoryPageScope || scope != nil && request.SessionID != scope.SessionID {
			return
		}
		if c.memory.CompareAndSwap(scope, retiredMemoryPageScope) {
			return
		}
	}
}

func (h *Host) readMemoryPageCall(ctx context.Context, connection string, params []byte) (*herv1.CallResponse, error) {
	var request MemoryPageRequest
	decoder := json.NewDecoder(bytes.NewReader(params))
	decoder.DisallowUnknownFields()
	if len(params) > 1536 || decoder.Decode(&request) != nil || decoder.Decode(new(any)) != io.EOF ||
		!botID.MatchString(request.BotID) || !ValidMemoryPageName(request.Name) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid saved memory page"))
	}
	closed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the Her conversation is no longer attached"))
	c := h.held(connection)
	if c == nil {
		return nil, closed
	}
	scope := c.memory.Load()
	if scope == nil || scope.BotID != request.BotID || scope.SessionID != request.SessionID {
		return nil, closed
	}
	active := func() bool {
		select {
		case <-c.done:
			return false
		default:
			return ctx.Err() == nil && h.held(connection) == c && c.memory.Load() == scope
		}
	}
	if !active() {
		return nil, closed
	}
	h.mu.Lock()
	home := h.home
	h.mu.Unlock()
	if !filepath.IsAbs(home) {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("Her memory is unavailable"))
	}
	catalogParams, _ := json.Marshal(map[string]string{"bot_id": request.BotID})
	result, err := c.call(ctx, "bots/memory", catalogParams)
	if err != nil {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("could not read the memory catalog"))
	}
	if result.GetError().GetCode() == -32601 {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("Her does not report its memory catalog"))
	}
	if !active() {
		return nil, closed
	}
	if result.GetError() != nil || !listedMemoryPage(result.GetResult(), home, request) {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("the saved memory page no longer exists"))
	}
	text, err := readMemoryPageFile(home, request.BotID, request.Name)
	if err != nil {
		return nil, err
	}
	if !active() {
		return nil, closed
	}
	body, _ := json.Marshal(map[string]string{"name": request.Name, "text": text})
	return &herv1.CallResponse{Response: &herv1.Response{Result: body}}, nil
}

func listedMemoryPage(data []byte, home string, request MemoryPageRequest) bool {
	var catalog struct {
		Path  string
		Pages []struct{ Name, Path string }
	}
	if len(data) > 2<<20 || json.Unmarshal(data, &catalog) != nil {
		return false
	}
	folder := filepath.Join(home, "bots", request.BotID, "memory")
	// The kernel can report the normalized absolute home (for example /private/var on macOS).
	if catalog.Path != filepath.Join(folder, "MEMORY.md") {
		realHome, err := filepath.EvalSymlinks(home)
		if err != nil {
			return false
		}
		folder = filepath.Join(realHome, "bots", request.BotID, "memory")
		if catalog.Path != filepath.Join(folder, "MEMORY.md") {
			return false
		}
	}
	target := filepath.Join(folder, request.Name)
	found := false
	for _, page := range catalog.Pages {
		if page.Name == request.Name {
			if found || page.Path != target {
				return false
			}
			found = true
		}
	}
	return found
}

func readMemoryPageFile(home, bot, name string) (string, error) {
	missing := connect.NewError(connect.CodeNotFound, errors.New("the saved memory page could not be opened"))
	tooLarge := connect.NewError(connect.CodeResourceExhausted, errors.New("the saved memory page is too large"))
	root, err := os.OpenRoot(home)
	if err != nil {
		return "", missing
	}
	defer root.Close()
	for _, part := range []string{"bots", bot, "memory"} {
		expected, err := root.Lstat(part)
		if err != nil || !expected.IsDir() {
			return "", missing
		}
		dir, err := root.OpenRoot(part + string(filepath.Separator) + ".")
		if err != nil {
			return "", missing
		}
		defer dir.Close()
		got, err := dir.Stat(".")
		if err != nil || !os.SameFile(expected, got) {
			return "", missing
		}
		current, err := root.Lstat(part)
		if err != nil || !current.IsDir() || !os.SameFile(expected, current) {
			return "", missing
		}
		root = dir
	}
	expected, err := root.Lstat(name)
	if err != nil || !expected.Mode().IsRegular() {
		return "", missing
	}
	if expected.Size() > MemoryPageLimit {
		return "", tooLarge
	}
	// Nonblocking prevents a concurrent replacement with a FIFO from stalling the daemon.
	file, err := root.OpenFile(name, os.O_RDONLY|syscall.O_NONBLOCK, 0)
	if err != nil {
		return "", missing
	}
	defer file.Close()
	got, err := file.Stat()
	if err != nil || !got.Mode().IsRegular() || !os.SameFile(expected, got) {
		return "", missing
	}
	current, err := root.Lstat(name)
	if err != nil || !current.Mode().IsRegular() || !os.SameFile(expected, current) {
		return "", missing
	}
	data, err := io.ReadAll(io.LimitReader(file, MemoryPageLimit+1))
	if err != nil {
		return "", missing
	}
	if len(data) > MemoryPageLimit {
		return "", tooLarge
	}
	data = bytes.TrimPrefix(data, []byte{0xef, 0xbb, 0xbf})
	if !utf8.Valid(data) || bytes.IndexByte(data, 0) >= 0 {
		return "", connect.NewError(connect.CodeInvalidArgument, errors.New("the saved memory page is not UTF-8 text"))
	}
	return string(data), nil
}
