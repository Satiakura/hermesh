package mobile

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"time"

	"github.com/hermeshai/hermesh/gen/go/hermesh/local/v1/localv1connect"
	"github.com/hermeshai/hermesh/gen/go/hermesh/session/v1/sessionv1connect"
	"github.com/hermeshai/hermesh/internal/owner"
)

// In-process binary Protobuf FFI bridge for LocalService & SessionService:
// Calls owner.Device.LocalHandler() directly in memory using Connect's native
// binary Protobuf codecs (application/proto and application/connect+proto),
// eliminating 127.0.0.1 loopback sockets, iOS TN2277 listener reclaim races,
// HTTP/1.1 framing, and JSON/Base64 encoding overhead on every mobile RPC.

const localServicePrefix = "/hermesh.local.v1.LocalService/"

func procedurePath(method string) string {
	if strings.HasPrefix(method, "/") {
		return method
	}
	return localServicePrefix + method
}

type ffiFrame struct {
	payload []byte
	done    bool
	errCode string
	errMsg  string
}

type ffiStream struct {
	cancel           context.CancelFunc
	frames           chan ffiFrame
	closed           chan struct{}
	mobileHerHistory bool
	liveBrowser      atomic.Pointer[owner.MobileHerLiveBrowser]
}

// InvokeUnary executes one LocalService unary RPC in-process using binary Protobuf.
func (c *Core) InvokeUnary(method string, reqProto []byte, timeout time.Duration) (resProto []byte, errCode, errMsg string) {
	return c.invokeUnary(method, reqProto, timeout, "application/proto")
}

// InvokeUnaryJSON executes a unary RPC using the same protobuf JSON mapping
// as the Connect endpoint, without opening a socket.
func (c *Core) InvokeUnaryJSON(method string, reqJSON []byte, timeout time.Duration) ([]byte, string, string) {
	if len(reqJSON) == 0 {
		reqJSON = []byte("{}")
	}
	switch procedurePath(method) {
	case localv1connect.LocalServiceEraseStatusProcedure + "Scoped",
		localv1connect.LocalServiceEraseEverythingProcedure + "Scoped", localv1connect.LocalServiceFinishEraseProcedure + "Scoped":
		return c.eraseRequest(strings.TrimPrefix(method, localServicePrefix), reqJSON, timeout)
	case sessionv1connect.SessionServiceReadFileProcedure + "CurrentVersionScoped":
		return c.readCurrentSessionFile(reqJSON, timeout)
	}
	switch method {
	case "AndroidConnectorSignIn", "AndroidConnectorPoll", "AndroidConnectorCancel", "AndroidConnectorSignOut":
		return c.connectorRequest(method, reqJSON)
	case "AndroidConnectorAddWithToken":
		return c.connectorTokenRequest(reqJSON)
	case "AndroidHerChatGPTBegin", "AndroidHerChatGPTPoll", "AndroidHerChatGPTCancel":
		return c.herChatGPTRequest(method, reqJSON)
	case "AndroidHerChatGPTDisconnect":
		return c.herChatGPTDisconnectRequest(reqJSON, timeout)
	case "AndroidHerDeliveryStage", "AndroidHerDeliveryRelease":
		return c.herDeliveryRequest(method, reqJSON)
	case "AndroidReadKeptHerMainForDisplay":
		return c.readKeptHerMainForDisplay(reqJSON, timeout)
	case "AndroidHerDeliveryReadImage":
		return c.herDeliveryImageRequest(reqJSON, timeout)
	case "AndroidRetrySessionTurn":
		return c.retryAndroidSessionTurn(reqJSON, timeout)
	case "AndroidRecoverCodingTurn":
		return c.recoverAndroidCodingTurn(reqJSON, timeout)
	case "AndroidReviseSessionPlan":
		return c.reviseAndroidSessionPlan(reqJSON, timeout)
	case "AndroidRespondInlinePlan":
		return c.respondAndroidInlinePlan(reqJSON, timeout)
	case "AndroidReviewCodingQuickAnswer":
		return c.androidReviewCodingQuickAnswer(reqJSON, timeout)
	case "AndroidSubmitCodingQuickAnswer":
		return c.androidSubmitCodingQuickAnswer(reqJSON, timeout)
	case "AndroidAnswerCodingQuestion":
		return c.androidAnswerCodingQuestion(reqJSON, timeout)
	case "AndroidApproveCodingPlan":
		return c.androidApproveCodingPlan(reqJSON, timeout)
	case "AndroidForkFromMessage":
		return c.forkAndroidFromMessage(reqJSON, timeout)
	case "AndroidForkWholeSession":
		return c.forkAndroidWholeSession(reqJSON, timeout)
	case "PreviewMachinePairingScoped", "ApproveMachinePairingScoped":
		return c.androidMachinePairing(reqJSON, method == "ApproveMachinePairingScoped", timeout)
	case "AndroidCheckFirstComputer":
		return c.firstComputerRequest(reqJSON, timeout)
	case "AndroidProjectGrantDisclosure":
		return c.androidProjectGrantDisclosure(reqJSON, timeout)
	case "AndroidUpdateClientGrantScope":
		return c.androidUpdateClientGrantScope(reqJSON, timeout)
	case "AndroidListAgentWakes", "AndroidStopAgentWake", "AndroidCheckAgentWake":
		return c.androidAgentWakes(method, reqJSON, timeout)
	case "AndroidStartHerProviderHandoff":
		return c.androidStartHerProviderHandoff(reqJSON, timeout)
	case androidReadExecutionNetwork, androidSetExecutionNetwork, androidTestExecutionNetwork:
		return c.androidExecutionNetwork(method, reqJSON, timeout)
	case "AndroidPreviewMessageRewind", "AndroidApplyMessageRewind":
		return c.androidMessageRewind(reqJSON, method == "AndroidApplyMessageRewind", timeout)
	case "AndroidPreviewMessageRewindStop", "AndroidRequestMessageRewindStop":
		return c.androidMessageRewindStop(reqJSON, method == "AndroidRequestMessageRewindStop", timeout)
	case "AndroidCheckInterruptAndDispatch", "AndroidInterruptAndDispatch":
		return c.androidInterruptAndDispatch(reqJSON, method == "AndroidInterruptAndDispatch", timeout)
	case "AndroidCheckStopBackgroundTask", "AndroidStopExactBackgroundTask":
		return c.androidStopBackgroundTask(reqJSON, method == "AndroidStopExactBackgroundTask", timeout)
	case "AndroidReconnectSessionGit":
		return c.androidReconnectSessionGit(reqJSON)
	case "AndroidHerBrowserStatus":
		return c.herBrowserRequest(reqJSON, timeout)
	case "AndroidListHerBrowserSitePermissions", "AndroidRevokeHerBrowserSitePermission":
		return c.herBrowserSitePermissionsRequest(method == "AndroidRevokeHerBrowserSitePermission", reqJSON, timeout)
	case "AndroidUpdateHerBrowser":
		return c.herBrowserSettingsRequest(reqJSON, timeout)
	case "AndroidInstallHerBrowser":
		return c.herBrowserInstallRequest(reqJSON, timeout)
	case "AndroidReviewHerBrowserManualDefer", "AndroidDeferHerBrowserManual":
		return c.herManualCardRequest(method == "AndroidDeferHerBrowserManual", reqJSON, timeout)
	case "AndroidHerLiveBrowserInput":
		return c.herLiveBrowserInput(reqJSON, timeout)
	case "AndroidHerLiveBrowserStop":
		return c.herLiveBrowserStop(reqJSON, timeout)
	case "AndroidHerAskEveryTime":
		return c.herManualRequest(reqJSON, timeout)
	case "AndroidHerPermissionMode", "AndroidHerRestorePermissionMode":
		return c.herPermissionModeRequest(method == "AndroidHerRestorePermissionMode", reqJSON, timeout)
	case "AndroidHerModelProviders":
		return c.herModelsRequest(reqJSON, timeout)
	case herModelKeyOfferAlias, herModelKeyAddAlias, herModelKeyEditOfferAlias, herModelKeyUpdateAlias:
		return c.herModelKeyRequest(method, reqJSON, timeout)
	case "AndroidHerRefreshProvider":
		return c.herModelRefreshRequest(reqJSON, timeout)
	case "AndroidHerNotifications":
		return c.herNotificationsRequest(reqJSON, timeout)
	case "AndroidMarkHerDeliveriesSeen":
		return c.herDeliverySeenRequest(reqJSON, timeout)
	case "AndroidHerRoutineStop":
		return c.herRoutineStopRequest(reqJSON, timeout)
	case "AndroidHerRoutineRunNow":
		return c.herRoutineActionRequest(reqJSON, owner.MobileHerRoutineRunNow, timeout)
	case "AndroidHerRoutineResume":
		return c.herRoutineActionRequest(reqJSON, owner.MobileHerRoutineResume, timeout)
	case "AndroidPrepareHerRoutineRemove", "AndroidCommitHerRoutineRemove":
		return c.herRoutineRemoveRequest(method == "AndroidCommitHerRoutineRemove", reqJSON, timeout)
	case "AndroidDiscardHerWaiting":
		return c.discardHerOutboxRequest(reqJSON, timeout)
	case "AndroidHerSendQuoted":
		return c.herQuotedSendRequest(reqJSON, timeout)
	case "AndroidHerSendText":
		return c.herTextSendRequest(reqJSON, timeout)
	case "AndroidHerSendAttached":
		return c.herAttachedSendRequest(reqJSON, timeout)
	case "AndroidHerAttachmentBinding":
		return c.herAttachmentBindingRequest(reqJSON, timeout)
	case "AndroidHerSetModelVisibility":
		return c.herModelVisibilityRequest(reqJSON, timeout)
	case "AndroidHerSkills", "AndroidReadHerSkill":
		return c.herSkillsRequest(method == "AndroidReadHerSkill", reqJSON, timeout)
	case "AndroidSetHerSkillEnabled":
		return c.herSkillUpdateRequest(reqJSON, timeout)
	case "AndroidRemoveHerSkill":
		return c.herSkillRemoveRequest(reqJSON, timeout)
	case "AndroidHerMemoryPage":
		return c.herMemoryPageRequest(reqJSON, timeout)
	case "AndroidPrepareHerMemoryClear", "AndroidCommitHerMemoryClear":
		return c.herMemoryClearRequest(method == "AndroidCommitHerMemoryClear", reqJSON, timeout)
	case "AndroidPrepareHerMainClear", "AndroidCommitHerMainClear":
		return c.herMainClearRequest(method == "AndroidCommitHerMainClear", reqJSON, timeout)
	case "AndroidHerSkillFiles", "AndroidReadHerSkillFile":
		return c.herSkillFilesRequest(method == "AndroidReadHerSkillFile", reqJSON, timeout)
	case "AndroidHerWebSearchStatus", "AndroidSetHerWebSearchEnabled", "AndroidSetHerWebSearchProvider",
		"AndroidMoveHerWebSearchProvider", "AndroidTestHerWebSearchProvider":
		return c.herWebSearchRequest(method, reqJSON, timeout)
	case "AndroidHerWebSearchKeyOffer", "AndroidUpdateHerWebSearchKey":
		return c.herWebSearchKeyRequest(method == "AndroidUpdateHerWebSearchKey", reqJSON, timeout)
	case "AndroidPrepareHerSkillArchive", "AndroidCommitHerSkillArchive":
		return c.herSkillArchiveRequest(method == "AndroidCommitHerSkillArchive", reqJSON, timeout)
	case "AndroidHerConversation":
		return c.herConversationRequest(reqJSON, timeout)
	case previewHerFamilyArchive, commitHerFamilyArchive, undoHerFamilyArchive:
		return c.herFamilyArchiveRequest(method, reqJSON, timeout)
	case "AndroidReadQueuedHerConversation", "AndroidDiscardQueuedHerConversation":
		return c.herQueuedConversationRequest(method == "AndroidDiscardQueuedHerConversation", reqJSON, timeout)
	case "AndroidReadQueuedHerAttachment":
		return c.herQueuedAttachmentRequest(reqJSON, timeout)
	case "AndroidHerAgentHistory":
		return c.herAgentHistoryRequest(reqJSON, timeout)
	case "AndroidStopHerSubAgentTask":
		return c.herAgentStopRequest(reqJSON, timeout)
	}
	return c.invokeUnary(method, reqJSON, timeout, "application/json")
}

func (c *Core) invokeUnary(method string, body []byte, timeout time.Duration, contentType string) ([]byte, string, string) {
	if timeout <= 0 {
		timeout = 10 * time.Second
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	path := procedurePath(method)
	var attachmentLease context.Context
	if contentType == "application/json" {
		switch path {
		case sessionv1connect.SessionServiceResolveFilesProcedure + "ReplyImageScoped",
			sessionv1connect.SessionServiceReadFileProcedure + "ReplyImageScoped":
			var envelope struct {
				Owner   string          `json:"ownerId"`
				Device  string          `json:"deviceKeyId"`
				Request json.RawMessage `json:"request"`
			}
			decoder := json.NewDecoder(bytes.NewReader(body))
			decoder.DisallowUnknownFields()
			if len(body) > 4096 || !json.Valid(body) || decoder.Decode(&envelope) != nil ||
				envelope.Owner == "" || envelope.Device == "" || len(envelope.Request) == 0 || envelope.Request[0] != '{' {
				return nil, "invalid_argument", "Select an exact coding reply image."
			}
			lease := c.mobileForegroundLease()
			if lease == nil || lease.Err() != nil {
				return nil, "unavailable", "The workspace is paused or changing."
			}
			defer context.AfterFunc(lease, cancel)()
			ctx = owner.WithReplyImageScope(ctx, envelope.Owner, envelope.Device)
			path, body = strings.TrimSuffix(path, "ReplyImageScoped"), envelope.Request
		case sessionv1connect.SessionServiceStartSessionProcedure + "Scoped", sessionv1connect.SessionServiceUploadBlobProcedure + "Scoped",
			sessionv1connect.SessionServiceListProvidersProcedure + "Scoped", sessionv1connect.SessionServiceUpdateSessionProcedure + "Scoped",
			sessionv1connect.SessionServiceReadFileBytesProcedure + "Scoped",
			sessionv1connect.SessionServiceResolvePullRequestsProcedure + "Scoped",
			sessionv1connect.SessionServiceRefreshGitStatusProcedure + "Scoped",
			sessionv1connect.SessionServiceGetSessionProcedure + "Scoped",
			sessionv1connect.SessionServiceGetDiffProcedure + "Scoped",
			sessionv1connect.SessionServiceGetSessionProcedure + "QueueInlineScoped",
			sessionv1connect.SessionServiceManageQueueProcedure + "InlineScoped",
			sessionv1connect.SessionServiceUpdateSessionProcedure + "ModeScoped":
			var scoped struct {
				Owner   string          `json:"ownerId"`
				Device  string          `json:"deviceKeyId"`
				Request json.RawMessage `json:"request"`
			}
			if err := json.Unmarshal(body, &scoped); err != nil || scoped.Owner == "" || scoped.Device == "" ||
				len(scoped.Request) == 0 || scoped.Request[0] != '{' {
				return nil, "invalid_argument", "the trusted workspace and request are required"
			}
			if path == sessionv1connect.SessionServiceGetSessionProcedure+"QueueInlineScoped" ||
				path == sessionv1connect.SessionServiceManageQueueProcedure+"InlineScoped" {
				lease := c.mobileForegroundLease()
				if lease == nil || lease.Err() != nil {
					return nil, "unavailable", "The workspace is paused or changing."
				}
				defer context.AfterFunc(lease, cancel)()
				ctx = owner.WithInlineQueueScope(ctx, scoped.Owner, scoped.Device)
				if path == sessionv1connect.SessionServiceGetSessionProcedure+"QueueInlineScoped" {
					path = sessionv1connect.SessionServiceGetSessionProcedure
				} else {
					path = sessionv1connect.SessionServiceManageQueueProcedure
				}
			} else if path == sessionv1connect.SessionServiceUpdateSessionProcedure+"ModeScoped" {
				ctx = owner.WithSessionModeScope(ctx, scoped.Owner, scoped.Device)
				path = sessionv1connect.SessionServiceUpdateSessionProcedure
			} else {
				if path == sessionv1connect.SessionServiceGetDiffProcedure+"Scoped" {
					lease := c.mobileForegroundLease()
					if lease == nil || lease.Err() != nil {
						return nil, "unavailable", "The workspace is paused or changing."
					}
					defer context.AfterFunc(lease, cancel)()
				}
				ctx = owner.WithSessionScope(ctx, scoped.Owner, scoped.Device)
				path = strings.TrimSuffix(path, "Scoped")
			}
			body = scoped.Request
		case sessionv1connect.SessionServiceDownloadBlobProcedure + "ImageScoped":
			var envelope struct {
				Owner   string          `json:"ownerId"`
				Device  string          `json:"deviceKeyId"`
				Request json.RawMessage `json:"request"`
			}
			decoder := json.NewDecoder(bytes.NewReader(body))
			decoder.DisallowUnknownFields()
			if len(body) > 4096 || !json.Valid(body) || decoder.Decode(&envelope) != nil ||
				envelope.Owner == "" || envelope.Device == "" || len(envelope.Request) == 0 || envelope.Request[0] != '{' {
				return nil, "invalid_argument", "Select an exact coding attachment image."
			}
			attachmentLease = c.mobileForegroundLease()
			if attachmentLease == nil || attachmentLease.Err() != nil {
				return nil, "unavailable", "The workspace is paused or changing."
			}
			defer context.AfterFunc(attachmentLease, cancel)()
			ctx = owner.WithAttachmentImageScope(ctx, envelope.Owner, envelope.Device)
			path, body = sessionv1connect.SessionServiceDownloadBlobProcedure, envelope.Request
		case sessionv1connect.SessionServiceDownloadBlobProcedure:
			ctx = owner.WithDownloadBlobResponseLimit(ctx, 8<<20)
		case localv1connect.LocalServiceHerDownloadProcedure:
			ctx = owner.WithHerDownloadLimit(ctx, 8<<20)
		case localv1connect.LocalServiceHerSendProcedure:
			if !plainHerSendJSON(body) {
				return nil, "invalid_argument", "Select attachments through the current Her conversation."
			}
		}
	}

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://inproc"+path, bytes.NewReader(body))
	if err != nil {
		return nil, "invalid_argument", err.Error()
	}
	if contentType == "application/json" && unscopedErase(req.URL.Path) {
		return nil, "permission_denied", scopedEraseRequired
	}
	switch req.URL.Path {
	case localv1connect.LocalServiceSwitchProfileProcedure, localv1connect.LocalServiceAddProfileProcedure,
		localv1connect.LocalServiceSignOutProcedure, localv1connect.LocalServiceLeaveProcedure:
		c.mu.Lock()
		c.screenTransition++
		c.closeScreenLocked()
		c.closeConnectorAuthLocked()
		c.closeHerDeliveryLocked()
		c.closeMobileHerHistoryStreams()
		c.resetForegroundLeaseLocked()
		c.mu.Unlock()
		defer func() {
			c.mu.Lock()
			c.screenTransition--
			c.mu.Unlock()
		}()
	}
	if contentType == "application/json" && req.URL.Path == localv1connect.LocalServiceSetHerProcedure {
		req = req.WithContext(owner.WithHerPowerOnly(req.Context()))
	}
	req.Header.Set("Content-Type", contentType)
	req.Header.Set("Connect-Protocol-Version", "1")
	req.Header.Set("Accept-Encoding", "identity")

	rec := httptest.NewRecorder()
	c.handler.ServeHTTP(rec, req)
	if attachmentLease != nil && attachmentLease.Err() != nil {
		return nil, "unavailable", "The workspace is paused or changing."
	}
	payload := rec.Body.Bytes()
	if rec.Code == http.StatusOK {
		return bytes.Clone(payload), "", ""
	}
	code, msg := parseConnectError(payload, rec.Code)
	return nil, code, msg
}

// OpenStream starts a LocalService server-streaming RPC in-process using binary
// Protobuf and returns a handle for NextStreamFrame / CloseStream.
func (c *Core) OpenStream(method string, reqProto []byte) int64 {
	return c.openStream(method, reqProto, "application/connect+proto")
}

// OpenJSONStream starts a server stream whose payloads are protobuf JSON.
func (c *Core) OpenJSONStream(method string, reqJSON []byte) int64 {
	if len(reqJSON) == 0 {
		reqJSON = []byte("{}")
	}
	if method == "android_her_live_browser" {
		return c.openHerLiveBrowser(reqJSON)
	}
	return c.openStream(method, reqJSON, "application/connect+json")
}

func (c *Core) openStream(method string, body []byte, contentType string) int64 {
	ctx, cancel := context.WithCancel(context.Background())
	path := procedurePath(method)
	setup := ""
	if contentType == "application/connect+json" && path == localv1connect.LocalServiceHerOpenProcedure {
		setup = mobileHerStreamSetup(body)
	}
	history := setup == "bots/open"
	if setup == "bots/subscribe" {
		if lease := c.mobileForegroundLease(); lease != nil {
			ctx = owner.WithMobileHerRoutineSubscription(ctx, lease)
		}
	}
	active := true
	if history {
		// Register while holding the same lock used to start a pause or profile switch.
		c.mu.Lock()
		active = c.cancel != nil && c.screenTransition == 0
		ctx = owner.WithMobileHerHistory(ctx)
	}
	s := &ffiStream{
		cancel:           cancel,
		frames:           make(chan ffiFrame, 32),
		closed:           make(chan struct{}),
		mobileHerHistory: history,
	}
	c.streamsMu.Lock()
	c.nextID++
	id := c.nextID
	if c.streams == nil {
		c.streams = map[int64]*ffiStream{}
	}
	c.streams[id] = s
	c.streamsMu.Unlock()
	if history {
		c.mu.Unlock()
	}
	if !active {
		s.push(ffiFrame{errCode: "unavailable", errMsg: "The workspace is paused or changing."})
		close(s.frames)
		return id
	}

	envelope := make([]byte, 5+len(body))
	binary.BigEndian.PutUint32(envelope[1:5], uint32(len(body)))
	copy(envelope[5:], body)

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://inproc"+path, bytes.NewReader(envelope))
	if err != nil {
		s.push(ffiFrame{errCode: "invalid_argument", errMsg: err.Error()})
		close(s.frames)
		return id
	}
	if contentType == "application/connect+json" && unscopedErase(req.URL.Path) {
		s.push(ffiFrame{errCode: "permission_denied", errMsg: scopedEraseRequired})
		close(s.frames)
		return id
	}
	req.Header.Set("Content-Type", contentType)
	req.Header.Set("Connect-Protocol-Version", "1")
	req.Header.Set("Connect-Accept-Encoding", "identity")

	go func() {
		defer close(s.frames)
		w := &ffiStreamWriter{hdr: http.Header{}, stream: s}
		c.handler.ServeHTTP(w, req)
		w.finish()
	}()
	return id
}

// NextStreamFrame blocks until the next stream message, EOF, or error
// arrives on streamID.
func (c *Core) NextStreamFrame(streamID int64) (payload []byte, done bool, errCode, errMsg string) {
	c.streamsMu.Lock()
	s := c.streams[streamID]
	c.streamsMu.Unlock()
	if s == nil {
		return nil, true, "", ""
	}
	select {
	case <-s.closed:
		return nil, true, "", ""
	case f, ok := <-s.frames:
		if !ok {
			c.CloseStream(streamID)
			return nil, true, "", ""
		}
		if f.done || f.errCode != "" {
			c.CloseStream(streamID)
		}
		return f.payload, f.done, f.errCode, f.errMsg
	}
}

// CloseStream cancels and releases streamID. Safe to call multiple times.
func (c *Core) CloseStream(streamID int64) {
	c.streamsMu.Lock()
	s := c.streams[streamID]
	delete(c.streams, streamID)
	c.streamsMu.Unlock()
	if s == nil {
		return
	}
	select {
	case <-s.closed:
	default:
		close(s.closed)
	}
	s.cancel()
}

func (s *ffiStream) push(f ffiFrame) bool {
	select {
	case s.frames <- f:
		return true
	case <-s.closed:
		return false
	}
}

type ffiStreamWriter struct {
	hdr     http.Header
	status  int
	stream  *ffiStream
	buf     []byte
	errBody bytes.Buffer
	ended   bool
}

func (w *ffiStreamWriter) Header() http.Header { return w.hdr }

func (w *ffiStreamWriter) WriteHeader(code int) {
	if w.status == 0 {
		w.status = code
	}
}

func (w *ffiStreamWriter) Flush() {}

func (w *ffiStreamWriter) Write(p []byte) (int, error) {
	if w.status == 0 {
		w.status = http.StatusOK
	}
	if w.status != http.StatusOK {
		return w.errBody.Write(p)
	}
	w.buf = append(w.buf, p...)
	for len(w.buf) >= 5 {
		flags := w.buf[0]
		n := int(binary.BigEndian.Uint32(w.buf[1:5]))
		if len(w.buf) < 5+n {
			break
		}
		payload := bytes.Clone(w.buf[5 : 5+n])
		w.buf = w.buf[5+n:]
		if flags&0x02 != 0 {
			w.ended = true
			if code, msg, hasErr := parseConnectEndStreamError(payload); hasErr {
				w.stream.push(ffiFrame{errCode: code, errMsg: msg})
			} else {
				w.stream.push(ffiFrame{done: true})
			}
			continue
		}
		if !w.stream.push(ffiFrame{payload: payload}) {
			return 0, context.Canceled
		}
	}
	return len(p), nil
}

func (w *ffiStreamWriter) finish() {
	if w.ended {
		return
	}
	if w.status != 0 && w.status != http.StatusOK {
		code, msg := parseConnectError(w.errBody.Bytes(), w.status)
		w.stream.push(ffiFrame{errCode: code, errMsg: msg})
		return
	}
	w.stream.push(ffiFrame{done: true})
}

func parseConnectError(body []byte, status int) (string, string) {
	var e struct {
		Code    string `json:"code"`
		Message string `json:"message"`
	}
	if json.Unmarshal(body, &e) == nil && e.Code != "" {
		return e.Code, e.Message
	}
	return httpStatusCode(status), string(body)
}

func parseConnectEndStreamError(body []byte) (string, string, bool) {
	var end struct {
		Error *struct {
			Code    string `json:"code"`
			Message string `json:"message"`
		} `json:"error"`
	}
	if json.Unmarshal(body, &end) == nil && end.Error != nil {
		code := end.Error.Code
		if code == "" {
			code = "unknown"
		}
		return code, end.Error.Message, true
	}
	return "", "", false
}

func httpStatusCode(status int) string {
	switch status {
	case http.StatusBadRequest:
		return "invalid_argument"
	case http.StatusUnauthorized:
		return "unauthenticated"
	case http.StatusForbidden:
		return "permission_denied"
	case http.StatusNotFound:
		return "unimplemented"
	case http.StatusTooManyRequests, http.StatusBadGateway, http.StatusServiceUnavailable, http.StatusGatewayTimeout:
		return "unavailable"
	default:
		return "unknown"
	}
}
