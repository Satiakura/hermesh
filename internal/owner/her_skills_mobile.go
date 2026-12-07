package owner

import (
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"strings"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
)

const mobileHerSkillPreviewLimit = 64 << 10

var mobileHerSkillRefKey = func() [32]byte {
	var key [32]byte
	_, _ = rand.Read(key[:])
	return key
}()

type mobileHerSkills struct {
	Enabled bool             `json:"enabled"`
	Skills  []mobileHerSkill `json:"skills"`
	Omitted bool             `json:"omitted,omitempty"`
}

type mobileHerSkill struct {
	Ref            string `json:"ref,omitempty"`
	Name           string `json:"name"`
	Description    string `json:"description"`
	Scope          string `json:"scope"`
	State          string `json:"state"`
	Source         string `json:"source,omitempty"`
	Command        string `json:"command,omitempty"`
	ModelInvocable *bool  `json:"modelInvocable,omitempty"`
	Removable      bool   `json:"removable,omitempty"`
	RemoveRef      string `json:"removeRef,omitempty"`
}

type mobileHerSkillPreview struct {
	Ref       string `json:"ref"`
	Text      string `json:"text"`
	Truncated bool   `json:"truncated"`
}

type mobileHerSkillUpdate struct {
	Ref     string `json:"ref"`
	Enabled bool   `json:"enabled"`
}

type mobileHerSkillRemoval struct {
	Ref     string `json:"ref"`
	Removed bool   `json:"removed"`
}

type mobileHerSkillEntry struct {
	Name, Description, Path, Scope, State string
	Removable                             bool
	ModelInvocable                        *bool `json:"model_invocable"`
	Source                                *struct {
		Kind, ID, SHA256, Version string
		InstalledAt               string `json:"installed_at"`
	}
}

type mobileHerSkillListing struct {
	Enabled *bool
	Skills  []mobileHerSkillEntry
}

func (d *Device) ListMobileHerSkills(ctx context.Context, target MobileHerModelTarget) (*mobileHerSkills, error) {
	catalog, _, err := d.mobileHerSkillCatalog(ctx, target)
	if err != nil {
		return nil, err
	}
	result, _ := catalog.project(target, "")
	return result, nil
}

func (d *Device) ReadMobileHerSkill(ctx context.Context, target MobileHerModelTarget, ref string) (*mobileHerSkillPreview, error) {
	if !validMobileHerSkillRef(ref) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her skill reference"))
	}
	catalog, call, err := d.mobileHerSkillCatalog(ctx, target)
	if err != nil {
		return nil, err
	}
	_, dir := catalog.project(target, ref)
	if dir == "" {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected skill is no longer listed"))
	}
	params, _ := json.Marshal(struct {
		Path string `json:"path"`
		File string `json:"file"`
	}{dir, "SKILL.md"})
	var content struct {
		Text      *string
		Binary    *bool
		Truncated bool
	}
	if err := call(ctx, "skills/read", params, &content); err != nil {
		return nil, err
	}
	if content.Binary == nil || *content.Binary || content.Text == nil || !utf8.ValidString(*content.Text) ||
		strings.ContainsRune(*content.Text, 0) {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected SKILL.md is not plain UTF-8 text"))
	}
	text := *content.Text
	if len(text) > mobileHerSkillPreviewLimit {
		end := mobileHerSkillPreviewLimit
		for !utf8.RuneStart(text[end]) {
			end--
		}
		text, content.Truncated = text[:end], true
	}
	return &mobileHerSkillPreview{Ref: ref, Text: text, Truncated: content.Truncated}, nil
}

// SetMobileHerSkillEnabled rematches a catalog row before mutating and confirms
// the new state from Her's catalog. The phone never supplies a filesystem path.
func (d *Device) SetMobileHerSkillEnabled(ctx context.Context, target MobileHerModelTarget, ref string,
	expected, enabled bool,
) (*mobileHerSkillUpdate, error) {
	if !validMobileHerSkillRef(ref) || expected == enabled {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her skill selection"))
	}
	catalog, call, err := d.mobileHerSkillCatalog(ctx, target)
	if err != nil {
		return nil, err
	}
	dir := catalog.matchEnabled(target, ref, expected)
	if dir == "" {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the Her skill catalog changed"))
	}
	params, _ := json.Marshal(struct {
		Path    string `json:"path"`
		Enabled bool   `json:"enabled"`
	}{dir, enabled})
	if err := call(ctx, "skills/set_enabled", params, nil); err != nil {
		return nil, err
	}
	catalog, err = call.skillCatalog(ctx)
	if err != nil {
		return nil, err
	}
	if catalog.matchEnabled(target, ref, enabled) != dir {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("could not confirm the new Her skill state"))
	}
	return &mobileHerSkillUpdate{Ref: ref, Enabled: enabled}, nil
}

// RemoveMobileHerSkill asks Her to trash a currently listed, explicitly
// removable user skill. The raw catalog must no longer contain that path.
func (d *Device) RemoveMobileHerSkill(ctx context.Context, target MobileHerModelTarget, ref string) (*mobileHerSkillRemoval, error) {
	if !validMobileHerSkillRef(ref) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her skill removal reference"))
	}
	catalog, call, err := d.mobileHerSkillCatalog(ctx, target)
	if err != nil {
		return nil, err
	}
	dir := catalog.matchRemoval(target, ref)
	if dir == "" {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the removable Her skill changed"))
	}
	params, _ := json.Marshal(struct {
		Path string `json:"path"`
	}{dir})
	if err := call(ctx, "skills/remove", params, nil); err != nil {
		return nil, err
	}
	catalog, err = call.skillCatalog(ctx)
	if err != nil {
		return nil, err
	}
	separator := "/"
	if strings.Contains(dir, `\`) {
		separator = `\`
	}
	_, selectedKey := mobileSkillDir(dir + separator + "SKILL.md")
	for _, row := range catalog.Skills {
		if _, key := mobileSkillDir(row.Path); key == selectedKey {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the skill is still listed on the machine"))
		}
	}
	return &mobileHerSkillRemoval{Ref: ref, Removed: true}, nil
}

func (d *Device) mobileHerSkillCatalog(ctx context.Context, target MobileHerModelTarget) (
	mobileHerSkillListing, mobileHerEnvironmentCall, error,
) {
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return mobileHerSkillListing{}, nil, err
	}
	catalog, err := call.skillCatalog(ctx)
	return catalog, call, err
}

func (call mobileHerEnvironmentCall) skillCatalog(ctx context.Context) (mobileHerSkillListing, error) {
	var catalog mobileHerSkillListing
	if err := call(ctx, "skills/list", []byte("{}"), &catalog); err != nil {
		return catalog, err
	}
	if catalog.Enabled == nil || catalog.Skills == nil {
		return catalog, connect.NewError(connect.CodeUnavailable, errors.New("incomplete Her skill catalog"))
	}
	return catalog, nil
}

func validMobileHerSkillRef(ref string) bool {
	digest, err := hex.DecodeString(ref)
	return err == nil && len(digest) == sha256.Size && strings.ToLower(ref) == ref
}

func (catalog mobileHerSkillListing) matchEnabled(target MobileHerModelTarget, ref string, enabled bool) string {
	if !*catalog.Enabled {
		return ""
	}
	projected, dir := catalog.project(target, ref)
	if dir != "" {
		for _, row := range projected.Skills {
			if row.Ref == ref && (row.State == "active") == enabled {
				return dir
			}
		}
	}
	return ""
}

func (catalog mobileHerSkillListing) matchRemoval(target MobileHerModelTarget, ref string) string {
	projected, _ := catalog.project(target, "")
	for _, row := range projected.Skills {
		if row.Removable && row.RemoveRef == ref {
			_, dir := catalog.project(target, row.Ref)
			return dir
		}
	}
	return ""
}

// A preview can open only a row this projection would expose now.
func (catalog mobileHerSkillListing) project(target MobileHerModelTarget, ref string) (*mobileHerSkills, string) {
	result := &mobileHerSkills{Enabled: *catalog.Enabled, Skills: []mobileHerSkill{}}
	var matched string
	unique := make(map[string]int)
	for _, row := range catalog.Skills {
		if _, key := mobileSkillDir(row.Path); key != "" {
			unique[key]++
		}
	}
	for _, row := range catalog.Skills {
		switch row.Scope {
		case "user", "extra", "system":
		default:
			continue
		}
		if row.State == "shadowed" {
			continue
		}
		name := safeMobileSkillLabel(row.Name, 180)
		if name == "" || len(result.Skills) == 256 {
			result.Omitted = true
			continue
		}
		item := mobileHerSkill{Name: name, Scope: row.Scope, State: row.State}
		switch row.State {
		case "active", "disabled":
			dir, key := mobileSkillDir(row.Path)
			if dir == "" || unique[key] != 1 {
				result.Omitted = true
				continue
			}
			item.Description = safeMobileSkillLabel(row.Description, 4096)
			item.Ref = mobileHerSkillRef(target, row.Scope, row.Path)
			item.Source = mobileHerSkillSource(row)
			item.Command = mobileHerSkillCommand(name)
			item.ModelInvocable = row.ModelInvocable
			if row.Scope == "user" && row.Removable {
				item.Removable = true
				identity, _ := json.Marshal(row)
				item.RemoveRef = mobileHerSkillRef(target, "remove", string(identity))
			}
			if item.Ref == ref {
				matched = dir
			}
		case "invalid":
			// Broken entries expose only their label, not details or content.
		default:
			result.Omitted = true
			continue
		}
		result.Skills = append(result.Skills, item)
	}
	return result, matched
}

func mobileHerSkillSource(row mobileHerSkillEntry) string {
	if row.Scope == "system" || row.Scope == "extra" {
		return row.Scope
	}
	if row.Source != nil && (row.Source.Kind == "upload" || row.Source.Kind == "catalog") {
		return row.Source.Kind
	}
	return "local"
}

func mobileHerSkillCommand(name string) string {
	if len(name) == 0 || len(name) > 64 || strings.HasPrefix(name, "-") ||
		strings.HasSuffix(name, "-") || strings.Contains(name, "--") ||
		strings.ContainsFunc(name, func(r rune) bool {
			return r != '-' && (r < 'a' || r > 'z') && (r < '0' || r > '9')
		}) {
		return ""
	}
	return "/skill:" + name
}

func safeMobileSkillLabel(value string, limit int) string {
	value = strings.TrimSpace(value)
	if len(value) > limit || strings.ContainsAny(value, `/\`) || strings.ContainsFunc(value, func(r rune) bool {
		return unicode.IsControl(r) || unicode.Is(unicode.Cf, r)
	}) {
		return ""
	}
	return value
}

// Validate the actual remote platform's path, without treating it as a path
// on the device or normalizing the value sent back to that machine.
func mobileSkillDir(value string) (dir, key string) {
	if len(value) > 4096 || !utf8.ValidString(value) ||
		strings.ContainsFunc(value, func(r rune) bool { return unicode.IsControl(r) || unicode.Is(unicode.Cf, r) }) {
		return "", ""
	}
	path := value
	key = value
	windows := len(path) >= 3 && (path[0] >= 'A' && path[0] <= 'Z' || path[0] >= 'a' && path[0] <= 'z') &&
		path[1] == ':' && (path[2] == '\\' || path[2] == '/')
	if windows {
		path = strings.ReplaceAll(path[2:], `\`, "/")
		key = strings.ToLower(value[:2] + path)
	} else if !strings.HasPrefix(path, "/") || strings.ContainsRune(path, '\\') {
		return "", ""
	}
	parts := strings.Split(path[1:], "/")
	if len(parts) < 2 || parts[len(parts)-1] != "SKILL.md" {
		return "", ""
	}
	for _, part := range parts {
		if part == "" || part == "." || part == ".." ||
			windows && (strings.ContainsAny(part, `<>:"|?*`) || strings.HasSuffix(part, ".") || strings.HasSuffix(part, " ")) {
			return "", ""
		}
	}
	return value[:strings.LastIndexAny(value, `/\`)], key
}

func mobileHerSkillRef(target MobileHerModelTarget, scope, path string) string {
	h := hmac.New(sha256.New, mobileHerSkillRefKey[:])
	for _, part := range []string{"her-skill", target.Owner, target.Device, target.Machine, scope, path} {
		h.Write([]byte(part))
		h.Write([]byte{0})
	}
	return hex.EncodeToString(h.Sum(nil))
}
