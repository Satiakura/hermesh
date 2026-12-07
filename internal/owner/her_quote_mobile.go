package owner

import (
	"context"
	"encoding/json"
	"errors"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type MobileHerQuotedSend struct {
	MobileHerModelTarget
	Bot, Conversation, Connection, Session, ID, Text string
	QuoteRefs                                        []string         `json:"quoteRefs"`
	Quotes                                           []MobileHerQuote `json:"quotes"`
}

type MobileHerQuote struct {
	Ref       string  `json:"ref"`
	Selection *string `json:"selection,omitempty"`
	Mark      bool    `json:"mark,omitempty"`
	Note      *string `json:"note,omitempty"`
}

func (send MobileHerQuotedSend) selections() []MobileHerQuote {
	if send.Quotes != nil {
		return send.Quotes
	}
	legacy := make([]MobileHerQuote, 0, len(send.QuoteRefs))
	for _, ref := range send.QuoteRefs {
		legacy = append(legacy, MobileHerQuote{Ref: ref})
	}
	return legacy
}

// Valid checks the bounded Android wire. A selection is evidence to be
// matched against the transcript below, never accepted as the source text.
func (send MobileHerQuotedSend) Valid() bool {
	return send.valid(false)
}

func (send MobileHerQuotedSend) valid(attached bool) bool {
	if !screenID(send.Owner, 'o') || !screenID(send.Machine, 'm') || len(send.Device) != 52 ||
		(!validHerManualID(send.Connection) && (!attached || send.Connection != "")) || !validHerManualID(send.Session) ||
		!validHerManualID(send.Bot) || len(send.Bot) > 64 || send.Conversation != "" && send.Conversation != send.Session ||
		!herInputID(send.ID) || !strings.HasPrefix(send.ID, "hw_") || len(send.ID) <= len("hw_") ||
		len(send.Locale) > 64 || len(send.Text) > 64<<10 || !utf8.ValidString(send.Text) ||
		send.Quotes != nil && send.QuoteRefs != nil || len(send.QuoteRefs) > herQuotesMax || len(send.Quotes) > herQuotesMax {
		return false
	}
	selections := send.selections()
	if len(selections) == 0 && !attached || len(selections) != 0 && send.Connection == "" {
		return false
	}
	canSend := attached || strings.TrimSpace(send.Text) != ""
	seen := make(map[string]bool, len(selections))
	for _, quote := range selections {
		if !herReplyRef(quote.Ref) {
			return false
		}
		selection := ""
		if quote.Selection != nil {
			selection = normalizeMobileHerQuote(*quote.Selection)
			if selection == "" || len(*quote.Selection) > 4*herReplyMax || utf8.RuneCountInString(selection) > herReplyMax {
				return false
			}
		}
		if quote.Note != nil {
			note := normalizeMobileHerQuote(*quote.Note)
			if !quote.Mark || len(*quote.Note) > 4*herReplyMax || utf8.RuneCountInString(note) > herReplyMax ||
				note == "" && strings.TrimSpace(*quote.Note) != "" ||
				strings.Contains(note, "</resource>") || strings.Contains(note, "<resource") {
				return false
			}
		}
		key := quote.Ref + "\x00" + collapseMobileHerQuote(selection)
		if seen[key] {
			return false
		}
		seen[key] = true
		canSend = canSend || quote.Mark
	}
	return canSend
}

func (d *Device) SendMobileHerQuotes(ctx context.Context, send MobileHerQuotedSend) (*localv1.HerSendResponse, error) {
	if !send.Valid() {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her quoted message"))
	}
	return d.sendMobileHer(ctx, send, nil, false)
}

func (d *Device) SendMobileHerText(ctx context.Context, send MobileHerQuotedSend) (*localv1.HerSendResponse, error) {
	if !send.valid(true) || send.Connection == "" || send.Quotes != nil || send.QuoteRefs != nil || strings.TrimSpace(send.Text) == "" {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her text message"))
	}
	return d.sendMobileHer(ctx, send, nil, true)
}

func (d *Device) sendMobileHer(ctx context.Context, send MobileHerQuotedSend, attachments *mobileHerAttachments, plain bool) (*localv1.HerSendResponse, error) {
	o := d.owner()
	active := func() bool {
		if o == nil || ctx.Err() != nil || d.owner() != o {
			return false
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		return o.ownerID == send.Owner && o.rootPub != nil && identity.KeyID(o.rootPub) == send.Device &&
			!o.signedOut && !o.removed && !o.wiping && o.leavingPhase == ""
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted Her conversation changed"))
	if !active() {
		return nil, changed
	}
	if attachments != nil && send.Connection == "" {
		if strings.TrimSpace(send.Text) == "" {
			send.Text = ""
		}
		return d.enqueueMobileHerAttachments(ctx, o, send, attachments)
	}
	value, _ := o.herHistory.Load(mobileHerConnection{send.Machine, send.Connection})
	scope, _ := value.(*mobileHerHistoryScope)
	if scope == nil || scope.ctx.Err() != nil || scope.bot != send.Bot || scope.session != send.Session ||
		scope.conversation != send.Conversation {
		return nil, changed
	}
	read, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(scope.ctx, cancel)()
	var quotes []*localv1.HerReply
	if selections := send.selections(); len(selections) != 0 {
		var err error
		quotes, err = scope.resolveMobileHerQuotes(read, send.Locale, selections)
		if err != nil {
			return nil, err
		}
	}
	if scope.ctx.Err() != nil || !active() {
		return nil, changed
	}
	// Keep the actual session ID even when this was the bot's main
	// conversation. If main is replaced while offline, do not send it there.
	text := send.Text
	if strings.TrimSpace(text) == "" {
		text = ""
	}
	var first *localv1.HerReply
	if len(quotes) != 0 {
		first = quotes[0]
	}
	var textAdmission mobileHerAdmission
	if attachments != nil || plain {
		admit := func(write func() error) error {
			d.mu.Lock()
			defer d.mu.Unlock()
			o.mu.Lock()
			defer o.mu.Unlock()
			if read.Err() != nil || d.profiles[d.current] != o || o.ownerID != send.Owner || o.rootPub == nil ||
				identity.KeyID(o.rootPub) != send.Device || o.signedOut || o.removed || o.wiping || o.leavingPhase != "" {
				return changed
			}
			return write()
		}
		if attachments != nil {
			attachments.admit = admit
		} else {
			textAdmission = admit
		}
	}
	return o.herSend(ctx, &localv1.HerSendRequest{
		Id: send.ID, MachineId: send.Machine, BotId: send.Bot, Conversation: scope.session,
		ConnectionId: send.Connection, SessionId: scope.session, Locale: send.Locale, Text: text,
		Quotes: quotes, Reply: first,
	}, attachments, textAdmission)
}

type mobileHerQuotePart struct {
	Type, ID, Name, Text string
	Arguments            json.RawMessage
	ArgumentsError       string `json:"arguments_error"`
}

type mobileHerQuoteSource struct {
	indices   []int
	resolved  bool
	delivered bool
}

func (scope *mobileHerHistoryScope) resolveMobileHerQuotes(ctx context.Context, locale string, selections []MobileHerQuote) ([]*localv1.HerReply, error) {
	const pageLimit, pageCount = 100, 8
	// Her clamps iN to the end of this transcript. This portable bound also
	// excludes agent-qualified cursors and keeps lookup on the main transcript.
	before := uint64(2147483647)
	wanted := make(map[string]*mobileHerQuoteSource, len(selections))
	for i, spec := range selections {
		source := wanted[spec.Ref]
		if source == nil {
			source = new(mobileHerQuoteSource)
			wanted[spec.Ref] = source
		}
		source.indices = append(source.indices, i)
	}
	quotes := make([]*localv1.HerReply, len(selections))
	left := len(selections)
	missing := connect.NewError(connect.CodeFailedPrecondition, errors.New("the quoted message is no longer available in this conversation"))
	resolve := func(source *mobileHerQuoteSource, text string, own bool) bool {
		if source.resolved || text == "" {
			return false
		}
		seen := make(map[string]bool, len(source.indices))
		for _, index := range source.indices {
			quote := materializeMobileHerQuote(text, own, selections[index])
			if quote == nil {
				return false
			}
			words := collapseMobileHerQuote(quote.Text)
			if seen[words] {
				return false
			}
			seen[words] = true
			quotes[index] = quote
			left--
		}
		source.resolved = true
		return true
	}
	for range pageCount {
		params, _ := json.Marshal(struct {
			Session string `json:"session_id"`
			Before  string `json:"before"`
			Limit   int    `json:"limit"`
		}{scope.session, "i" + strconv.FormatUint(before, 10), pageLimit})
		res, err := scope.host.HerCall(ctx, &herv1.CallRequest{ConnectionId: scope.connection.id, Locale: locale,
			Request: &herv1.Request{Method: "session/history", Params: params}})
		if err != nil {
			return nil, err
		}
		response := res.GetResponse()
		if response.GetError().GetCode() == -32601 {
			return nil, connect.NewError(connect.CodeUnimplemented, errors.New("this Her version cannot verify a quoted message"))
		}
		var page struct {
			Before string
			Items  []struct {
				Type      string
				MessageID string `json:"message_id"`
				Call      string `json:"call_id"`
				Mail      json.RawMessage
				Result    struct {
					Call  string `json:"call_id"`
					Tool  string `json:"tool_name"`
					Error *bool  `json:"is_error"`
				}
				Message struct {
					Role    string
					Content []mobileHerQuotePart
				}
			}
		}
		raw := response.GetResult()
		if response == nil || response.GetError() != nil || len(raw) > 8<<20 || !utf8.Valid(raw) ||
			json.Unmarshal(raw, &page) != nil || page.Items == nil || len(page.Items) > pageLimit {
			return nil, missing
		}
		// Walk newest first, including across pages: a matching successful
		// result must follow the call it confirms.
		for i := len(page.Items) - 1; i >= 0; i-- {
			item := page.Items[i]
			switch item.Type {
			case "message":
				if item.Message.Role == "user" {
					if source := wanted[item.MessageID]; source != nil && (source.delivered ||
						len(item.Mail) != 0 && string(item.Mail) != "null" ||
						!resolve(source, mobileHerOwnQuoteText(item.Message.Content), true)) {
						return nil, missing
					}
					continue
				}
				if item.Message.Role != "assistant" {
					continue
				}
				for _, part := range item.Message.Content {
					source := wanted[part.ID]
					if source == nil || part.Type != "tool_call" {
						continue
					}
					if !source.delivered || !resolve(source, mobileHerDeliveredQuoteText(part), false) {
						return nil, missing
					}
				}
			case "tool_result":
				if source := wanted[item.Call]; source != nil {
					if source.resolved || source.delivered || item.Result.Call != item.Call || item.Result.Tool != "send_to_user" ||
						item.Result.Error == nil || *item.Result.Error {
						return nil, missing
					}
					source.delivered = true
				}
			}
		}
		if left == 0 {
			return quotes, nil
		}
		if page.Before == "" {
			break
		}
		digits, ok := strings.CutPrefix(page.Before, "i")
		next, err := strconv.ParseUint(digits, 10, 31)
		if !ok || err != nil || next == 0 || next >= before || strconv.FormatUint(next, 10) != digits {
			return nil, missing
		}
		before = next
	}
	return nil, missing
}

func mobileHerDeliveredQuoteText(part mobileHerQuotePart) string {
	var args struct {
		Type, Text, Card string
		Files, Options   []json.RawMessage
	}
	if part.Name != "send_to_user" || part.ArgumentsError != "" || json.Unmarshal(part.Arguments, &args) != nil ||
		args.Type != "" && args.Type != "text" || len(args.Files) != 0 || len(args.Options) != 0 ||
		strings.TrimSpace(args.Card) != "" {
		return ""
	}
	return normalizeMobileHerQuote(args.Text)
}

func mobileHerOwnQuoteText(parts []mobileHerQuotePart) string {
	var words []string
	for _, part := range parts {
		if part.Type != "text" {
			continue
		}
		text := strings.ReplaceAll(part.Text, "\r\n", "\n")
		left := strings.TrimSpace(text)
		if strings.HasPrefix(left, `<resource uri="`) || strings.HasPrefix(left, "<agent_message") ||
			strings.HasPrefix(left, "<sent_to_user") || strings.HasPrefix(left, "<task>") ||
			strings.HasPrefix(left, "Attached files:\n") || strings.HasPrefix(left, "Attached files. For XLSX and XLSM") {
			continue
		}
		if at := strings.Index(text, "\n\nAttached files:\n- "); at >= 0 {
			text = text[:at]
		}
		if text != "" {
			words = append(words, text)
		}
	}
	return normalizeMobileHerQuote(strings.Join(words, "\n"))
}

func normalizeMobileHerQuote(raw string) string {
	text := strings.TrimSpace(strings.ReplaceAll(raw, "\r\n", "\n"))
	if !utf8.ValidString(text) || strings.ContainsFunc(text, func(r rune) bool {
		return unicode.IsControl(r) && r != '\n' && r != '\t'
	}) {
		return ""
	}
	return text
}

func collapseMobileHerQuote(text string) string { return strings.Join(strings.Fields(text), " ") }

func materializeMobileHerQuote(text string, own bool, spec MobileHerQuote) *localv1.HerReply {
	partial := false
	if spec.Selection != nil {
		selected := normalizeMobileHerQuote(*spec.Selection)
		index := strings.Index(text, selected)
		if index < 0 || selected == "" {
			return nil
		}
		partial = len(selected) != len(text)
		// Materialize the exact span from the authenticated transcript rather
		// than carrying client-provided strings into the outbox.
		text = text[index : index+len(selected)]
	}
	count := 0
	for i := range text {
		if count == herReplyMax {
			text, partial = strings.TrimSpace(text[:i])+"…", true
			break
		}
		count++
	}
	note := ""
	if spec.Note != nil {
		note = normalizeMobileHerQuote(*spec.Note)
	}
	return &localv1.HerReply{Ref: spec.Ref, Own: own, Partial: partial, Mark: spec.Mark, Text: strings.Clone(text), Note: note}
}
