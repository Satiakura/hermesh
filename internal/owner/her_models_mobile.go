package owner

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type MobileHerModelTarget struct{ Owner, Device, Machine, Locale string }

type mobileHerModels struct {
	Subscription              string              `json:"subscription"`
	SubscriptionCanSignIn     bool                `json:"subscriptionCanSignIn"`
	SubscriptionDisconnectRef string              `json:"subscriptionDisconnectRef,omitempty"`
	Providers                 []mobileHerProvider `json:"providers"`
}

type mobileHerProvider struct {
	Name           string           `json:"name"`
	Credential     string           `json:"credential"`
	Kind           string           `json:"kind"`
	Total          int              `json:"total"`
	Shown          int              `json:"shown"`
	Refresh        string           `json:"refresh"`
	FetchedAt      int64            `json:"fetchedAt,omitempty"`
	RefreshRef     string           `json:"refreshRef,omitempty"`
	KeyRef         string           `json:"keyRef,omitempty"`
	KeyAddable     bool             `json:"keyAddable,omitempty"`
	KeyReplaceable bool             `json:"keyReplaceable,omitempty"`
	KeyRemovable   bool             `json:"keyRemovable,omitempty"`
	Models         []mobileHerModel `json:"models"`
	ModelsOmitted  bool             `json:"modelsOmitted,omitempty"`
}

type mobileHerModel struct {
	Name          string `json:"name"`
	Available     bool   `json:"available"`
	Shown         bool   `json:"shown"`
	Default       bool   `json:"default"`
	Deprecated    bool   `json:"deprecated,omitempty"`
	VisibilityRef string `json:"visibilityRef,omitempty"`
}

type mobileHerModelWire struct {
	ID, Provider, Name    string
	Names                 map[string]string
	Available, Deprecated bool
	Shown                 *bool
}

type mobileHerProviderWire struct {
	ID, Name, Auth, Credential string
	Names                      map[string]string
	Plan, Custom               *struct{}
	Listing                    *mobileHerListingWire
	MobileKeyAdd               bool     `json:"mobile_key_add"`
	MobileKeyActions           []string `json:"mobile_key_actions"`
}

type mobileHerListingWire struct {
	Models, Shown *int
	Source        string
	Refreshing    bool
	Error         *struct{}
	FetchedAt     string `json:"fetched_at"`
	CanRefresh    bool   `json:"can_refresh"`
}

type mobileHerCatalogWire struct {
	Providers []mobileHerProviderWire
	Models    []mobileHerModelWire
	Defaults  struct{ Model string }
}

type mobileHerEnvironmentCall func(context.Context, string, []byte, any) error

func (d *Device) mobileHerEnvironment(ctx context.Context, target MobileHerModelTarget) (mobileHerEnvironmentCall, error) {
	h, active, err := d.mobileHerEnvironmentMachine(ctx, target)
	if err != nil {
		return nil, err
	}
	return mobileHerBoundCall(h, active, target.Locale), nil
}

func (d *Device) mobileHerEnvironmentMachine(ctx context.Context, target MobileHerModelTarget) (herMachine, func() bool, error) {
	if !screenID(target.Owner, 'o') || !screenID(target.Machine, 'm') || len(target.Device) != 52 || len(target.Locale) > 64 {
		return nil, nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her environment"))
	}
	o := d.owner()
	active := func() bool {
		if ctx.Err() != nil || o == nil || d.owner() != o {
			return false
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		return o.ownerID == target.Owner && o.rootPub != nil && identity.KeyID(o.rootPub) == target.Device &&
			!o.signedOut && !o.removed && !o.wiping && o.leavingPhase == ""
	}
	if !active() {
		return nil, nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
	}
	h, err := o.herOn(ctx, target.Machine)
	if err != nil {
		return nil, nil, err
	}
	return h, active, nil
}

func mobileHerBoundCall(h herMachine, active func() bool, locale string) mobileHerEnvironmentCall {
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
	return func(callCtx context.Context, method string, params []byte, out any) error {
		if !active() {
			return changed
		}
		reply, err := h.HerCall(callCtx, &herv1.CallRequest{
			Locale: locale, Request: &herv1.Request{Method: method, Params: params},
		})
		if err != nil {
			return err
		}
		if !active() {
			return changed
		}
		r := reply.GetResponse()
		if r.GetError().GetCode() == -32601 {
			return connect.NewError(connect.CodeUnimplemented, errors.New("this Her operation is unavailable on the machine"))
		}
		if method == "config/write" && r.GetError().GetCode() == -32023 { // CONFIG_VERSION_CONFLICT
			return connect.NewError(connect.CodeFailedPrecondition, errors.New("the Her configuration changed"))
		}
		if method == "models/refresh" && r.GetError().GetCode() == -32602 {
			return connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected Her provider changed"))
		}
		if r == nil || r.GetError() != nil || len(r.GetResult()) > 4<<20 ||
			out != nil && (!utf8.Valid(r.GetResult()) || json.Unmarshal(r.GetResult(), out) != nil) {
			return connect.NewError(connect.CodeUnavailable, errors.New("could not read Her environment information"))
		}
		return nil
	}
}

func (call mobileHerEnvironmentCall) modelCatalog(ctx context.Context) (mobileHerCatalogWire, error) {
	var catalog mobileHerCatalogWire
	if err := call(ctx, "models/list", []byte("{}"), &catalog); err != nil {
		return catalog, err
	}
	if catalog.Providers == nil || catalog.Models == nil {
		return catalog, connect.NewError(connect.CodeUnavailable, errors.New("incomplete Her model catalog"))
	}
	return catalog, nil
}

// ReadMobileHerModels reads cached lists and connection state. Never returns
// provider URLs, credential names/values, account identifiers, login URLs or errors.
func (d *Device) ReadMobileHerModels(ctx context.Context, target MobileHerModelTarget) (*mobileHerModels, error) {
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, err
	}
	catalog, err := call.modelCatalog(ctx)
	if err != nil {
		return nil, err
	}
	out := projectMobileHerModels(catalog, target)
	subCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	var subscription mobileChatGPTStatus
	err = call(subCtx, "chatgpt/status", []byte("{}"), &subscription)
	switch {
	case ctx.Err() != nil || connect.CodeOf(err) == connect.CodeFailedPrecondition:
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
	case connect.CodeOf(err) == connect.CodeUnimplemented:
		out.Subscription = "unsupported"
	case err == nil:
		out.SubscriptionCanSignIn = subscription.canBegin()
		if subscription.State == "pending" {
			out.Subscription = "pending"
		} else if subscription.ready() {
			out.Subscription = "connected"
			out.SubscriptionDisconnectRef = subscription.disconnectRef(target)
		} else {
			switch subscription.State {
			case "idle", "failed", "cancelled":
				out.Subscription = subscription.State
			}
		}
	}
	return &out, nil
}

func projectMobileHerModels(catalog mobileHerCatalogWire, target MobileHerModelTarget) mobileHerModels {
	const maxProviders, maxModels = 128, 2000
	out := mobileHerModels{Subscription: "unknown", Providers: []mobileHerProvider{}}
	index := make(map[string]int)
	providerCount := make(map[string]int)
	for _, row := range catalog.Providers {
		providerCount[row.ID]++
	}
	for _, row := range catalog.Providers {
		if len(out.Providers) == maxProviders {
			break
		}
		if row.ID == "" || len(row.ID) > 128 {
			continue
		}
		if _, duplicate := index[row.ID]; duplicate {
			continue
		}
		name := mobileHerModelLabel(row.Name, row.Names, target.Locale)
		if name == "" {
			continue
		}
		p := mobileHerProvider{Name: name, Credential: "unknown", Kind: "api", Refresh: "unknown", Models: []mobileHerModel{}}
		switch row.Credential {
		case "stored", "env", "config", "command", "connection", "not_required", "missing":
			p.Credential = row.Credential
		}
		switch {
		case row.Plan != nil:
			p.Kind = "plan"
		case row.Custom != nil:
			p.Kind = "custom"
		case row.Auth == "connection":
			p.Kind = "connection"
		case row.Auth == "command":
			p.Kind = "command"
		case row.Auth == "none":
			p.Kind = "builtin"
		}
		if v := row.Listing; v != nil {
			p.Refresh, p.FetchedAt = v.summary()
			if v.Models != nil && *v.Models >= 0 && *v.Models <= 1_000_000 &&
				v.Shown != nil && *v.Shown >= 0 && *v.Shown <= *v.Models {
				p.Total, p.Shown = *v.Models, *v.Shown
			}
		}
		if providerCount[row.ID] == 1 && row.refreshable() {
			p.RefreshRef = row.refreshRef(target)
		}
		if providerCount[row.ID] == 1 {
			p.KeyRef = row.keyRef(target)
			p.KeyAddable = p.KeyRef != "" && row.Credential == "missing" && row.MobileKeyAdd
			p.KeyReplaceable = p.KeyRef != "" && row.allowsKey("replace")
			p.KeyRemovable = p.KeyRef != "" && row.allowsKey("remove")
		}
		index[row.ID] = len(out.Providers)
		out.Providers = append(out.Providers, p)
	}
	seen := make(map[string]bool)
	idCount := make(map[string]int)
	for _, row := range catalog.Models {
		idCount[row.ID]++
	}
	shown := make([]int, len(out.Providers))
	total := make([]int, len(out.Providers))
	for _, row := range catalog.Models {
		i, ok := index[row.Provider]
		if !ok || row.ID == "" || len(row.ID) > 256 || seen[row.ID] {
			continue
		}
		seen[row.ID] = true
		total[i]++
		isShown := row.Shown != nil && *row.Shown
		if isShown {
			shown[i]++
		}
		p := &out.Providers[i]
		name := mobileHerModelLabel(row.Name, row.Names, target.Locale)
		if name == "" || len(seen) > maxModels {
			p.ModelsOmitted = true
			continue
		}
		model := mobileHerModel{
			Name: name, Available: row.Available, Shown: isShown, Default: row.ID == catalog.Defaults.Model, Deprecated: row.Deprecated,
		}
		if row.eligible(catalog.Defaults.Model) && idCount[row.ID] == 1 {
			model.VisibilityRef = row.visibilityRef(target)
		}
		p.Models = append(p.Models, model)
	}
	for i := range out.Providers {
		p := &out.Providers[i]
		if p.Total < total[i] {
			p.Total, p.Shown = total[i], shown[i]
		}
		if p.Total > len(p.Models) {
			p.ModelsOmitted = true
		}
	}
	return out
}

func (row mobileHerModelWire) eligible(defaultID string) bool {
	return row.Available && !row.Deprecated && row.Shown != nil && row.ID != defaultID
}

func (row mobileHerModelWire) visibilityRef(target MobileHerModelTarget) string {
	if row.Provider == "" || len(row.Provider) > 128 || strings.Contains(row.Provider, "/") ||
		len(row.ID) > 256 || len(row.ID) <= len(row.Provider)+1 || !strings.HasPrefix(row.ID, row.Provider+"/") ||
		strings.ContainsFunc(row.ID, func(c rune) bool {
			return unicode.IsSpace(c) || unicode.IsControl(c) || unicode.Is(unicode.Cf, c)
		}) {
		return ""
	}
	h := sha256.New()
	for _, field := range []string{target.Owner, target.Device, target.Machine, row.Provider, row.ID} {
		h.Write([]byte(field))
		h.Write([]byte{0})
	}
	return hex.EncodeToString(h.Sum(nil))
}

func (catalog mobileHerCatalogWire) matchVisibility(target MobileHerModelTarget, ref string) *mobileHerModelWire {
	var matched *mobileHerModelWire
	for i := range catalog.Models {
		row := &catalog.Models[i]
		if row.visibilityRef(target) == ref {
			if matched != nil {
				return nil
			}
			matched = row
		}
	}
	if matched != nil {
		providers := 0
		for _, row := range catalog.Providers {
			if row.ID == matched.Provider {
				providers++
			}
		}
		if providers != 1 {
			return nil
		}
	}
	return matched
}

// SetMobileHerModelVisibility only changes a currently listed eligible model,
// after comparing its menu state with what the user saw. It never changes credentials.
func (d *Device) SetMobileHerModelVisibility(ctx context.Context, target MobileHerModelTarget,
	ref string, expectedShown, shown bool,
) error {
	decoded, err := hex.DecodeString(ref)
	if err != nil || len(decoded) != sha256.Size || strings.ToLower(ref) != ref || expectedShown == shown {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her model selection"))
	}
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return err
	}
	catalog, err := call.modelCatalog(ctx)
	if err != nil {
		return err
	}
	row := catalog.matchVisibility(target, ref)
	if row == nil || !row.eligible(catalog.Defaults.Model) || *row.Shown != expectedShown {
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("the model catalog changed"))
	}
	params, _ := json.Marshal(struct {
		Model string `json:"model"`
		Shown bool   `json:"shown"`
	}{row.ID, shown})
	if err := call(ctx, "models/show", params, nil); err != nil {
		return err
	}
	catalog, err = call.modelCatalog(ctx)
	if err != nil {
		return err
	}
	if got := catalog.matchVisibility(target, ref); got == nil || got.Shown == nil || *got.Shown != shown {
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("the menu visibility could not be confirmed"))
	}
	return nil
}

func mobileHerModelLabel(name string, localized map[string]string, locale string) string {
	language, _, _ := strings.Cut(locale, "-")
	for _, label := range []string{localized[locale], localized[language], name} {
		label = strings.TrimSpace(label)
		if label != "" && len(label) <= 180 && !strings.Contains(label, "://") &&
			!strings.ContainsFunc(label, func(c rune) bool {
				return unicode.IsControl(c) || unicode.Is(unicode.Cf, c) || c == '\\'
			}) {
			return label
		}
	}
	return ""
}
