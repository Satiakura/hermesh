package owner

import (
	"context"
	"encoding/json"
	"errors"
	"regexp"
	"slices"
	"strings"
	"unicode"

	"connectrpc.com/connect"
)

var (
	mobileHerSearchSourceID = regexp.MustCompile(`^[a-z][a-z0-9_-]{0,63}$`)
	mobileHerSearchVersion  = regexp.MustCompile(`^(absent|[0-9a-f]{16})$`)
)

type mobileHerWebSearchStatus struct {
	Enabled bool                       `json:"enabled"`
	Current string                     `json:"current,omitempty"`
	Sources []mobileHerWebSearchSource `json:"sources"`
}

type mobileHerWebSearchSource struct {
	ID          string                     `json:"id"`
	Name        string                     `json:"name"`
	Enabled     bool                       `json:"enabled"`
	Configured  bool                       `json:"configured"`
	Needs       string                     `json:"needs"`
	KeyState    string                     `json:"keyState"`
	KeyEditable bool                       `json:"keyEditable,omitempty"`
	Failure     *mobileHerWebSearchFailure `json:"failure,omitempty"`
}

type mobileHerWebSearchFailure struct {
	Kind string `json:"kind"`
}

type mobileHerWebSearchTest struct {
	OK    bool   `json:"ok"`
	Count uint32 `json:"count"`
	Error string `json:"error,omitempty"`
}

func mobileHerWebSearchKind(kind string) string {
	switch kind {
	case "auth_failed", "quota_exhausted", "rate_limited", "unreachable", "bad_response":
		return kind
	default:
		return ""
	}
}

func mobileHerWebSearchName(name, fallback string) string {
	name = strings.TrimSpace(name)
	if name == "" || len(name) > 96 || strings.IndexFunc(name, func(r rune) bool {
		return !unicode.IsLetter(r) && !unicode.IsDigit(r) && !unicode.IsMark(r) && !strings.ContainsRune(" ._+-()", r)
	}) >= 0 {
		return fallback
	}
	return name
}

func mobileHerWebSearchKeyState(needs, key string) string {
	if needs == "account" {
		return "account"
	}
	switch key {
	case "":
		return "none"
	case "saved", "env", "account":
		return key
	default:
		return "unknown"
	}
}

func (call mobileHerEnvironmentCall) webSearchStatus(ctx context.Context) (*mobileHerWebSearchStatus, error) {
	var wire struct {
		Enabled *bool
		Current string
		Sources []struct {
			ID, Name, Needs, Key string
			Enabled, Configured  *bool
			KeyEditable          bool `json:"key_editable"`
			Failure              *mobileHerWebSearchFailure
		}
	}
	if err := call(ctx, "web_search/status", []byte("{}"), &wire); err != nil {
		return nil, err
	}
	badCatalog := connect.NewError(connect.CodeUnavailable, errors.New("invalid Her web search catalog"))
	if wire.Enabled == nil || wire.Sources == nil || len(wire.Sources) > 128 {
		return nil, badCatalog
	}
	out := &mobileHerWebSearchStatus{Enabled: *wire.Enabled, Sources: make([]mobileHerWebSearchSource, 0, len(wire.Sources))}
	seen := make(map[string]bool, len(wire.Sources))
	for _, row := range wire.Sources {
		if !mobileHerSearchSourceID.MatchString(row.ID) || seen[row.ID] || row.Enabled == nil || row.Configured == nil {
			// List edits must never be based on a partial catalog.
			return nil, badCatalog
		}
		switch row.Needs {
		case "nothing", "key", "account":
		default:
			return nil, badCatalog
		}
		seen[row.ID] = true
		source := mobileHerWebSearchSource{
			ID: row.ID, Name: mobileHerWebSearchName(row.Name, row.ID), Needs: row.Needs,
			Enabled: *row.Enabled, Configured: *row.Configured,
			KeyState: mobileHerWebSearchKeyState(row.Needs, row.Key),
		}
		source.KeyEditable = row.KeyEditable && source.managesKey()
		if row.Failure != nil {
			if kind := mobileHerWebSearchKind(row.Failure.Kind); kind != "" {
				source.Failure = &mobileHerWebSearchFailure{Kind: kind}
			}
		}
		if row.ID == wire.Current && source.Configured && source.Enabled {
			out.Current = row.ID
		}
		out.Sources = append(out.Sources, source)
	}
	return out, nil
}

func (status *mobileHerWebSearchStatus) sourceIndex(id string) int {
	return slices.IndexFunc(status.Sources, func(row mobileHerWebSearchSource) bool { return row.ID == id })
}

func (status *mobileHerWebSearchStatus) sourceIDs(disabledOnly bool) []string {
	ids := make([]string, 0, len(status.Sources))
	for _, row := range status.Sources {
		if !disabledOnly || !row.Enabled {
			ids = append(ids, row.ID)
		}
	}
	return ids
}

func mobileHerSearchChanged() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("Her web search settings changed or could not be verified"))
}

func (d *Device) ReadMobileHerWebSearch(ctx context.Context, target MobileHerModelTarget) (*mobileHerWebSearchStatus, error) {
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, err
	}
	return call.webSearchStatus(ctx)
}

type mobileHerWebSearchEdit struct {
	key      string
	value    any
	verified func(*mobileHerWebSearchStatus) bool
}

func (d *Device) updateMobileHerWebSearch(ctx context.Context, target MobileHerModelTarget, plan func(*mobileHerWebSearchStatus) (mobileHerWebSearchEdit, error)) (*mobileHerWebSearchStatus, error) {
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, err
	}
	// Capture the user layer version before reading the state that determines
	// list edits; a concurrent write cannot silently overwrite that version.
	var layers struct {
		Layers []struct {
			Layer, Version string
			Writable       bool
		}
	}
	if err := call(ctx, "config/read", []byte(`{"layers":true}`), &layers); err != nil {
		return nil, err
	}
	version := ""
	for _, layer := range layers.Layers {
		if layer.Layer != "user" {
			continue
		}
		if version != "" || !layer.Writable || !mobileHerSearchVersion.MatchString(layer.Version) {
			return nil, mobileHerSearchChanged()
		}
		version = layer.Version
	}
	if version == "" {
		return nil, mobileHerSearchChanged()
	}
	current, err := call.webSearchStatus(ctx)
	if err != nil {
		return nil, err
	}
	edit, err := plan(current)
	if err != nil || edit.key == "" {
		if err != nil {
			return nil, err
		}
		return current, nil
	}
	params, err := json.Marshal(map[string]any{
		"layer": "user", "expected_version": version,
		"edits": []map[string]any{{"key_path": edit.key, "value": edit.value}},
	})
	if err != nil {
		return nil, err
	}
	var write struct{ Status string }
	if err := call(ctx, "config/write", params, &write); err != nil {
		return nil, err
	}
	if write.Status != "ok" {
		return nil, mobileHerSearchChanged()
	}
	next, err := call.webSearchStatus(ctx)
	if err != nil {
		return nil, err
	}
	if !edit.verified(next) {
		return nil, mobileHerSearchChanged()
	}
	return next, nil
}

func (d *Device) SetMobileHerWebSearchEnabled(ctx context.Context, target MobileHerModelTarget, enabled bool) (*mobileHerWebSearchStatus, error) {
	return d.updateMobileHerWebSearch(ctx, target, func(status *mobileHerWebSearchStatus) (mobileHerWebSearchEdit, error) {
		if status.Enabled == enabled {
			return mobileHerWebSearchEdit{}, nil
		}
		return mobileHerWebSearchEdit{"web_search.enabled", enabled, func(next *mobileHerWebSearchStatus) bool {
			return next.Enabled == enabled
		}}, nil
	})
}

func (d *Device) SetMobileHerWebSearchProvider(ctx context.Context, target MobileHerModelTarget, source string, enabled bool) (*mobileHerWebSearchStatus, error) {
	return d.updateMobileHerWebSearch(ctx, target, func(status *mobileHerWebSearchStatus) (mobileHerWebSearchEdit, error) {
		index := status.sourceIndex(source)
		if index < 0 {
			return mobileHerWebSearchEdit{}, mobileHerSearchChanged()
		}
		if status.Sources[index].Enabled == enabled {
			return mobileHerWebSearchEdit{}, nil
		}
		status.Sources[index].Enabled = enabled
		ids, disabled := status.sourceIDs(false), status.sourceIDs(true)
		return mobileHerWebSearchEdit{"web_search.disabled", disabled, func(next *mobileHerWebSearchStatus) bool {
			return slices.Equal(next.sourceIDs(false), ids) && slices.Equal(next.sourceIDs(true), disabled)
		}}, nil
	})
}

func (d *Device) MoveMobileHerWebSearchProvider(ctx context.Context, target MobileHerModelTarget, source, direction string) (*mobileHerWebSearchStatus, error) {
	step := 1
	switch direction {
	case "up":
		step = -1
	case "down":
	default:
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her web search direction"))
	}
	return d.updateMobileHerWebSearch(ctx, target, func(status *mobileHerWebSearchStatus) (mobileHerWebSearchEdit, error) {
		index := status.sourceIndex(source)
		other := index + step
		if index < 0 || other < 0 || other >= len(status.Sources) {
			return mobileHerWebSearchEdit{}, mobileHerSearchChanged()
		}
		ids := status.sourceIDs(false)
		ids[index], ids[other] = ids[other], ids[index]
		return mobileHerWebSearchEdit{"web_search.order", ids, func(next *mobileHerWebSearchStatus) bool {
			return slices.Equal(next.sourceIDs(false), ids)
		}}, nil
	})
}

func (d *Device) TestMobileHerWebSearchProvider(ctx context.Context, target MobileHerModelTarget, source string) (*mobileHerWebSearchTest, error) {
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, err
	}
	status, err := call.webSearchStatus(ctx)
	if err != nil {
		return nil, err
	}
	if index := status.sourceIndex(source); index < 0 || !status.Sources[index].Configured {
		return nil, mobileHerSearchChanged()
	}
	// The host supplies the fixed test query. No query, URL, or key travels
	// through this API and no search results are exposed to the Android UI.
	params, err := json.Marshal(map[string]string{"source": source})
	if err != nil {
		return nil, err
	}
	var wire struct {
		OK    *bool
		Count *uint32
		Error string
	}
	if err := call(ctx, "web_search/test", params, &wire); err != nil {
		return nil, err
	}
	if wire.OK == nil || wire.Count == nil {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("invalid Her web search test result"))
	}
	if *wire.OK {
		return &mobileHerWebSearchTest{OK: true, Count: *wire.Count}, nil
	}
	kind := mobileHerWebSearchKind(wire.Error)
	if kind == "" {
		kind = "unknown"
	}
	return &mobileHerWebSearchTest{Error: kind}, nil
}
