//! On-demand interactive Live View for headless built-in browser tabs on remote Linux servers:
//! `browser/live_start` starts CDP `Page.startScreencast` and streams `browser/live_frame`
//! notifications to the caller's connection; `browser/live_input` forwards mouse, wheel, and
//! keyboard events; `browser/live_stop` (or connection close) stops streaming and releases the
//! observation isolation lock.

use her_browser::session::LiveInput;
use her_protocol::api::BrowserLiveFrame;
use her_protocol::api::BrowserLiveInputEvent;
use her_protocol::api::BrowserLiveInputParams;
use her_protocol::api::BrowserLiveStartApprovedParams;
use her_protocol::api::BrowserLiveStartApprovedResult;
use her_protocol::api::BrowserLiveStartParams;
use her_protocol::api::BrowserLiveStartResult;
use her_protocol::api::BrowserLiveStopParams;
use her_protocol::api::method;
use her_rpc::RpcError;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use tokio::sync::oneshot;
use tokio::task::JoinHandle;
use tokio_util::sync::CancellationToken;

use crate::conn::ConnHandle;
use crate::conn::ConnId;
use crate::hub::HubCmd;
use crate::server::Server;

pub(crate) struct ActiveLiveView {
    scope: Arc<LiveViewScope>,
    worker: JoinHandle<Result<(), RpcError>>,
}

struct LiveViewScope {
    session_id: String,
    tab: Arc<her_browser::router::Tab>,
    browser: Arc<her_browser::BrowserSession>,
    started: AtomicBool,
    closed: CancellationToken,
    approval: Option<(CancellationToken, CancellationToken)>,
}

impl LiveViewScope {
    fn matches(&self, session: &str, tab: Option<&str>) -> bool {
        self.session_id == session && tab.is_none_or(|tab| tab == self.tab.id) && (self.approval.is_none() || tab.is_some())
    }

    async fn ended(&self) {
        if let Some((approval, attachment)) = &self.approval {
            tokio::select! {
                _ = self.closed.cancelled() => {}
                _ = approval.cancelled() => {}
                _ = attachment.cancelled() => {}
            }
        } else {
            self.closed.cancelled().await;
        }
    }

    fn is_ended(&self) -> bool {
        self.closed.is_cancelled()
            || self
                .approval
                .as_ref()
                .is_some_and(|(approval, attachment)| approval.is_cancelled() || attachment.is_cancelled())
    }
}

impl Server {
    pub(crate) async fn browser_live_start(
        &self,
        conn: &ConnHandle,
        p: BrowserLiveStartParams,
    ) -> Result<BrowserLiveStartResult, RpcError> {
        let browser = her_core::live_builtin_browser(&p.session_id, p.tab.as_deref())
            .ok_or_else(|| RpcError::invalid_request("no active built-in browser tab for this session"))?;
        let tab = browser
            .resolve_tab(p.tab.as_deref())
            .map_err(|e| RpcError::invalid_request(e.to_string()))?;
        self.start_browser_live(conn, p, browser, tab, None).await
    }

    pub(crate) async fn browser_live_start_approved(
        &self,
        conn: &ConnHandle,
        p: BrowserLiveStartApprovedParams,
    ) -> Result<BrowserLiveStartApprovedResult, RpcError> {
        let unavailable = || RpcError::invalid_request("this browser handoff is no longer pending on the attached conversation");
        let (browser, tab, approval) =
            her_core::approved_browser_live_wait(&p.session_id, p.approval_agent_id.as_deref(), &p.approval_call_id)
                .ok_or_else(unavailable)?;
        if p.tab.as_ref().is_some_and(|requested| requested != &tab.id) || approval.is_cancelled() {
            return Err(unavailable());
        }
        let hub = self.hub(&p.session_id).ok_or_else(unavailable)?;
        let (reply, attached) = oneshot::channel();
        hub.send(HubCmd::BrowserLiveAttachment { conn: conn.id, reply }).await?;
        let attachment = attached.await.ok().flatten().ok_or_else(unavailable)?;
        let view = BrowserLiveStartParams {
            session_id: p.session_id,
            tab: p.tab,
            max_width: p.max_width,
            max_height: p.max_height,
            quality: p.quality,
        };
        let BrowserLiveStartResult { tab, url, title } = self
            .start_browser_live(conn, view, browser, tab, Some((approval, attachment)))
            .await?;
        Ok(BrowserLiveStartApprovedResult {
            tab,
            url,
            title,
            approval_call_id: p.approval_call_id,
        })
    }

    async fn start_browser_live(
        &self,
        conn: &ConnHandle,
        p: BrowserLiveStartParams,
        browser: Arc<her_browser::BrowserSession>,
        tab: Arc<her_browser::router::Tab>,
        approval: Option<(CancellationToken, CancellationToken)>,
    ) -> Result<BrowserLiveStartResult, RpcError> {
        self.stop_live_view_for_conn(conn.id).await;
        let max_width = p.max_width.unwrap_or(1280);
        let max_height = p.max_height.unwrap_or(800);
        let quality = p.quality.unwrap_or(70);
        let scope = Arc::new(LiveViewScope {
            session_id: p.session_id,
            tab,
            browser,
            started: Default::default(),
            closed: Default::default(),
            approval,
        });
        let request = scope.closed.clone().drop_guard();
        let conn_clone = conn.clone();
        let server = self.clone();
        let worker_scope = scope.clone();
        let (ready, started) = oneshot::channel();
        {
            let mut views = self.0.browser_live.lock();
            if views.contains_key(&conn.id) {
                return Err(RpcError::invalid_request("this connection is already opening Live View"));
            }
            // The worker owns the CDP reservation even if the request is cancelled while opening.
            let worker = tokio::spawn(async move {
                let result = worker_scope.run(&conn_clone, ready, max_width, max_height, quality).await;
                worker_scope.closed.cancel();
                let mut views = server.0.browser_live.lock();
                if views
                    .get(&conn_clone.id)
                    .is_some_and(|active| Arc::ptr_eq(&active.scope, &worker_scope))
                {
                    views.remove(&conn_clone.id);
                }
                result
            });
            views.insert(conn.id, ActiveLiveView { scope, worker });
        }
        let result = started
            .await
            .map_err(|_| RpcError::invalid_request("Live View closed before it started"))??;
        let _ = request.disarm();
        Ok(result)
    }

    pub(crate) async fn browser_live_stop(&self, conn_id: ConnId, p: BrowserLiveStopParams) -> Result<(), RpcError> {
        let active = {
            let mut map = self.0.browser_live.lock();
            if map
                .get(&conn_id)
                .is_some_and(|a| a.scope.matches(&p.session_id, p.tab.as_deref()))
            {
                map.remove(&conn_id)
            } else {
                None
            }
        };
        let active = active.ok_or_else(|| RpcError::invalid_request("this connection does not own the requested Live View"))?;
        stop(active).await
    }

    pub(crate) async fn browser_live_input(&self, conn_id: ConnId, p: BrowserLiveInputParams) -> Result<(), RpcError> {
        let scope = self
            .0
            .browser_live
            .lock()
            .get(&conn_id)
            .filter(|a| a.scope.matches(&p.session_id, p.tab.as_deref()) && a.scope.started.load(Ordering::Acquire))
            .map(|a| a.scope.clone())
            .ok_or_else(|| RpcError::invalid_request("this connection does not own the requested Live View"))?;
        let event = match p.event {
            BrowserLiveInputEvent::MouseDown {
                x,
                y,
                button,
                click_count,
            } => LiveInput::MouseDown {
                x,
                y,
                button,
                click_count,
            },
            BrowserLiveInputEvent::MouseUp {
                x,
                y,
                button,
                click_count,
            } => LiveInput::MouseUp {
                x,
                y,
                button,
                click_count,
            },
            BrowserLiveInputEvent::MouseMove { x, y } => LiveInput::MouseMove { x, y },
            BrowserLiveInputEvent::Wheel { x, y, delta_x, delta_y } => LiveInput::Wheel { x, y, delta_x, delta_y },
            BrowserLiveInputEvent::KeyDown {
                key,
                code,
                text,
                modifiers,
            } => LiveInput::KeyDown {
                key,
                code,
                text,
                modifiers,
            },
            BrowserLiveInputEvent::KeyUp { key, code, modifiers } => LiveInput::KeyUp { key, code, modifiers },
            BrowserLiveInputEvent::InsertText { text } => LiveInput::InsertText { text },
        };
        tokio::select! {
            biased;
            _ = scope.ended() => Err(RpcError::invalid_request("this Live View has ended")),
            result = scope.browser.dispatch_live_input(&scope.tab, event) => result.map_err(|e| RpcError::internal(e.to_string())),
        }
    }

    pub(crate) async fn stop_live_view_for_conn(&self, conn_id: ConnId) {
        let active = self.0.browser_live.lock().remove(&conn_id);
        if let Some(active) = active {
            let _ = stop(active).await;
        }
    }

    pub(crate) fn forget_browser_live(&self, conn_id: ConnId) {
        let active = self.0.browser_live.lock().remove(&conn_id);
        if let Some(active) = active {
            active.scope.closed.cancel();
        }
    }
}

async fn stop(active: ActiveLiveView) -> Result<(), RpcError> {
    active.scope.closed.cancel();
    active
        .worker
        .await
        .map_err(|_| RpcError::internal("could not confirm that Live View closed"))?
}

impl LiveViewScope {
    async fn run(
        &self,
        conn: &ConnHandle,
        ready: oneshot::Sender<Result<BrowserLiveStartResult, RpcError>>,
        max_width: u32,
        max_height: u32,
        quality: u8,
    ) -> Result<(), RpcError> {
        if self.is_ended() {
            return Err(RpcError::invalid_request("this Live View has ended"));
        }
        let (url, title, mut frames) = match self.browser.start_live_view(&self.tab, max_width, max_height, quality).await {
            Ok(view) => view,
            Err(err) => {
                let err = RpcError::invalid_request(err.to_string());
                let _ = ready.send(Err(err.clone()));
                return Err(err);
            }
        };
        self.started.store(true, Ordering::Release);
        if !self.is_ended()
            && ready
                .send(Ok(BrowserLiveStartResult {
                    tab: self.tab.id.clone(),
                    url,
                    title,
                }))
                .is_ok()
        {
            loop {
                let changed = self.tab.changed.notified();
                if self.tab.is_closed() || conn.queue.is_closed() {
                    break;
                }
                tokio::select! {
                    biased;
                    _ = self.ended() => break,
                    frame = frames.recv() => {
                        let Some(frame) = frame else { break };
                        let payload = BrowserLiveFrame {
                            session_id: self.session_id.clone(),
                            tab: self.tab.id.clone(),
                            data: frame.data,
                            width: frame.width,
                            height: frame.height,
                            url: frame.url,
                            title: frame.title,
                        };
                        conn.send(her_rpc::notification(method::BROWSER_LIVE_FRAME, &payload));
                    }
                    _ = changed => {}
                }
            }
        }
        self.browser
            .stop_live_view(&self.tab)
            .await
            .map_err(|err| RpcError::internal(err.to_string()))
    }
}
