package owner

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
)

const (
	mobileHerSkillFileLimit = 128
	mobileHerSkillFileBytes = 1 << 20
)

type mobileHerSkillFiles struct {
	Ref     string               `json:"ref"`
	Files   []mobileHerSkillFile `json:"files"`
	Omitted bool                 `json:"omitted,omitempty"`
}

type mobileHerSkillFile struct {
	Ref  string `json:"ref"`
	Name string `json:"name"`
	Size uint64 `json:"size"`
}

type mobileHerSkillFilePreview struct {
	Ref       string `json:"ref"`
	FileRef   string `json:"fileRef"`
	Text      string `json:"text"`
	Truncated bool   `json:"truncated"`
}

type mobileHerSkillFileListing struct {
	Files []struct {
		Path string
		Dir  *bool
		Size *uint64
	}
}

// ListMobileHerSkillFiles addresses only an active or disabled skill from the
// currently trusted environment. It returns relative labels and scoped refs.
func (d *Device) ListMobileHerSkillFiles(ctx context.Context, target MobileHerModelTarget, ref string) (*mobileHerSkillFiles, error) {
	if !validMobileHerSkillRef(ref) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her skill reference"))
	}
	files, _, _, err := d.mobileHerSkillFiles(ctx, target, ref)
	return files, err
}

// ReadMobileHerSkillFile rematches both opaque refs against fresh host listings
// before sending the exact catalogued relative path to Her's confined reader.
func (d *Device) ReadMobileHerSkillFile(ctx context.Context, target MobileHerModelTarget, ref, fileRef string) (*mobileHerSkillFilePreview, error) {
	if !validMobileHerSkillRef(ref) || !validMobileHerSkillRef(fileRef) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her skill or file reference"))
	}
	files, dir, call, err := d.mobileHerSkillFiles(ctx, target, ref)
	if err != nil {
		return nil, err
	}
	for _, file := range files.Files {
		if file.Ref != fileRef {
			continue
		}
		params, _ := json.Marshal(struct {
			Path string `json:"path"`
			File string `json:"file"`
		}{dir, file.Name})
		var reply struct {
			Text      *string
			Binary    *bool
			Truncated bool
		}
		if err := call(ctx, "skills/read", params, &reply); err != nil {
			return nil, err
		}
		if reply.Binary == nil || *reply.Binary || reply.Text == nil ||
			!utf8.ValidString(*reply.Text) || strings.ContainsRune(*reply.Text, 0) {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected file is not plain UTF-8 text"))
		}
		text := *reply.Text
		if len(text) > mobileHerSkillPreviewLimit {
			end := mobileHerSkillPreviewLimit
			for !utf8.RuneStart(text[end]) {
				end--
			}
			text, reply.Truncated = text[:end], true
		}
		return &mobileHerSkillFilePreview{Ref: ref, FileRef: fileRef, Text: text, Truncated: reply.Truncated}, nil
	}
	return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected Her skill file is no longer listed"))
}

func (d *Device) mobileHerSkillFiles(ctx context.Context, target MobileHerModelTarget, ref string) (
	*mobileHerSkillFiles, string, mobileHerEnvironmentCall, error,
) {
	catalog, call, err := d.mobileHerSkillCatalog(ctx, target)
	if err != nil {
		return nil, "", nil, err
	}
	_, dir := catalog.project(target, ref)
	if dir == "" {
		return nil, "", nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected skill is no longer listed"))
	}
	params, _ := json.Marshal(struct {
		Path string `json:"path"`
	}{dir})
	var listing mobileHerSkillFileListing
	if err := call(ctx, "skills/files", params, &listing); err != nil {
		return nil, "", nil, err
	}
	if listing.Files == nil {
		return nil, "", nil, connect.NewError(connect.CodeUnavailable, errors.New("incomplete Her skill file list"))
	}
	return listing.project(ref, len(dir) > 1 && dir[1] == ':'), dir, call, nil
}

func (listing mobileHerSkillFileListing) project(ref string, windows bool) *mobileHerSkillFiles {
	// Reject all ambiguous entries, even when the conflicting row would be
	// omitted for its size or lies past the display limit.
	key := func(name string) string {
		if windows {
			return strings.ToLower(name)
		}
		return name
	}
	seen := make(map[string]int)
	for _, row := range listing.Files {
		if safeMobileHerSkillFile(row.Path, windows) {
			seen[key(row.Path)]++
		}
	}
	result := &mobileHerSkillFiles{Ref: ref, Files: []mobileHerSkillFile{}, Omitted: len(listing.Files) >= 500}
	for _, row := range listing.Files {
		if row.Dir != nil && *row.Dir {
			continue
		}
		if row.Dir == nil || row.Size == nil || *row.Size > mobileHerSkillFileBytes ||
			seen[key(row.Path)] != 1 || len(result.Files) == mobileHerSkillFileLimit {
			result.Omitted = true
			continue
		}
		result.Files = append(result.Files, mobileHerSkillFile{
			Ref: mobileHerSkillFileRef(ref, row.Path, *row.Size), Name: row.Path, Size: *row.Size,
		})
	}
	return result
}

func safeMobileHerSkillFile(name string, windows bool) bool {
	if len(name) == 0 || len(name) > 256 || !utf8.ValidString(name) || strings.ContainsAny(name, `\:"`) ||
		strings.ContainsFunc(name, func(r rune) bool {
			return r == utf8.RuneError || unicode.IsControl(r) || unicode.In(r, unicode.Cf, unicode.Zl, unicode.Zp)
		}) {
		return false
	}
	parts := strings.Split(name, "/")
	if len(parts) > 6 {
		return false
	}
	for _, part := range parts {
		if part == "" || strings.HasPrefix(part, ".") || strings.TrimSpace(part) != part ||
			windows && !safeWindowsHerSkillFilePart(part) {
			return false
		}
	}
	return true
}

func safeWindowsHerSkillFilePart(part string) bool {
	if strings.HasSuffix(part, ".") || strings.ContainsAny(part, `<>|?*`) {
		return false
	}
	base, _, _ := strings.Cut(part, ".")
	base = strings.ToUpper(strings.TrimRight(base, " "))
	switch base {
	case "NUL", "CON", "PRN", "AUX", "CONIN$", "CONOUT$":
		return false
	}
	if strings.HasPrefix(base, "COM") || strings.HasPrefix(base, "LPT") {
		switch base[3:] {
		case "1", "2", "3", "4", "5", "6", "7", "8", "9", "¹", "²", "³":
			return false
		}
	}
	return true
}

func mobileHerSkillFileRef(skillRef, name string, size uint64) string {
	h := hmac.New(sha256.New, mobileHerSkillRefKey[:])
	for _, part := range []string{"her-skill-file", skillRef, name, strconv.FormatUint(size, 10)} {
		h.Write([]byte(part))
		h.Write([]byte{0})
	}
	return hex.EncodeToString(h.Sum(nil))
}
