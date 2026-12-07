//! 联网搜索's methods (docs/kernel/web-search-design.md §6.4). The work is in her-core; the order
//! and the switches are ordinary configuration, so only a key's way in needs more than
//! `config/write`.

use her_core::config::WebSearchSettings;
use her_core::web_search;
use her_llm::credentials;
use her_protocol::api::error_code;
use her_protocol::customize::ConfigEdit;
use her_protocol::customize::ConfigLayer;
use her_protocol::customize::ConfigWriteParams;
use her_protocol::web_search::WebSearchErrorKind;
use her_protocol::web_search::WebSearchKeyAction;
use her_protocol::web_search::WebSearchKeyOfferParams;
use her_protocol::web_search::WebSearchKeyOfferResult;
use her_protocol::web_search::WebSearchNeeds;
use her_protocol::web_search::WebSearchSetKeyParams;
use her_protocol::web_search::WebSearchSetKeyResult;
use her_protocol::web_search::WebSearchStatus;
use her_protocol::web_search::WebSearchTestParams;
use her_protocol::web_search::WebSearchTestResult;
use her_protocol::web_search::WebSearchUpdateKeyParams;
use her_protocol::web_search::WebSearchUpdateKeyResult;
use her_rpc::RpcError;
use parking_lot::Mutex;
use serde_json::json;
use std::collections::HashMap;
use std::future::Future;
use std::time::{Duration, Instant};
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use crate::conn::ConnHandle;
use crate::customize::Topic;
use crate::server::Server;

const OFFER_DURATION: Duration = Duration::from_secs(120);
const MAX_OFFERS: usize = 64;

struct KeyOffer {
    source: String,
    action: WebSearchKeyAction,
    prior: credentials::EditStamp,
    issued: Instant,
}

#[derive(Default)]
pub(crate) struct KeyOffers(Mutex<HashMap<String, KeyOffer>>);

fn stale_offer() -> RpcError {
    RpcError::with_kind(error_code::CONFIG_VERSION_CONFLICT, "web_search_key_stale", "The saved search key changed or the review expired. Review it again.")
}

fn credential_unavailable() -> RpcError {
    crate::customize::store_error("The search credential store was not available.".into())
}

impl Server {
    /// The settings and each service's state. Reading both can block.
    fn web_search_now(&self) -> Result<(WebSearchSettings, WebSearchStatus), RpcError> {
        let settings = self.workspace(None)?.config.web_search.clone();
        let status = web_search::status(&settings, &self.0.llm);
        Ok((settings, status))
    }

    /// Whoever asks hears of the configuration's changes, as with `config/read`: the order and the
    /// switches are in it, and another window may change them.
    pub async fn web_search_status(&self, conn: &ConnHandle) -> Result<WebSearchStatus, RpcError> {
        self.subscribe(Topic::Config, conn, None);
        let server = self.clone();
        let (_, status) = tokio::task::spawn_blocking(move || server.web_search_now()).await.map_err(|e| RpcError::internal(e.to_string()))??;
        Ok(status)
    }

    /// One real search with one service.
    pub async fn web_search_test(&self, params: WebSearchTestParams) -> Result<WebSearchTestResult, RpcError> {
        let server = self.clone();
        let (settings, _) = tokio::task::spawn_blocking(move || server.web_search_now()).await.map_err(|e| RpcError::internal(e.to_string()))??;
        web_search::test(&settings, &self.0.llm, &params.source, None, &CancellationToken::new()).await.map_err(RpcError::invalid_params)
    }

    fn guarded_key_name(&self, source: &str) -> Result<String, RpcError> {
        let ws = self.workspace(None).map_err(|_| credential_unavailable())?;
        if !web_search::guarded_key_available(&ws.config.web_search, source) {
            return Err(RpcError::invalid_params("this search provider does not support guarded key changes"));
        }
        Ok(format!("{}{source}", web_search::CREDENTIAL_PREFIX))
    }

    pub async fn web_search_key_offer(&self, params: WebSearchKeyOfferParams) -> Result<WebSearchKeyOfferResult, RpcError> {
        let server = self.clone();
        tokio::task::spawn_blocking(move || {
            let name = server.guarded_key_name(&params.source)?;
            let prior = credentials::edit_stamp(&name).map_err(|_| credential_unavailable())?;
            if prior.has_key() == (params.action == WebSearchKeyAction::Add) {
                return Err(stale_offer());
            }
            let mut offers = server.0.web_search_key_offers.0.lock();
            offers.retain(|_, offer| offer.issued.elapsed() < OFFER_DURATION);
            if offers.len() >= MAX_OFFERS {
                return Err(RpcError::invalid_params("too many pending search key reviews"));
            }
            let token = format!("{}{}", Uuid::new_v4().simple(), Uuid::new_v4().simple());
            let result = WebSearchKeyOfferResult { source: params.source.clone(), action: params.action, token: token.clone() };
            offers.insert(token, KeyOffer { source: params.source, action: params.action, prior, issued: Instant::now() });
            Ok(result)
        }).await.map_err(|_| credential_unavailable())?
    }

    pub async fn web_search_update_key(&self, params: WebSearchUpdateKeyParams) -> Result<WebSearchUpdateKeyResult, RpcError> {
        self.update_web_search_key_with(params, |source, key| async move { web_search::test_guarded_key(&source, key).await }).await
    }

    async fn update_web_search_key_with<F: Future<Output = WebSearchTestResult>>(
        &self, params: WebSearchUpdateKeyParams,
        probe: impl FnOnce(String, String) -> F,
    ) -> Result<WebSearchUpdateKeyResult, RpcError> {
        let WebSearchUpdateKeyParams { source, action, token, key } = params;
        let key = match (action, key) {
            (WebSearchKeyAction::Remove, None) => None,
            (WebSearchKeyAction::Add | WebSearchKeyAction::Replace, Some(key))
                if key.len() <= 4096 && !key.trim().is_empty() && key.trim().bytes().all(|b| b.is_ascii_graphic()) => Some(key.trim().to_string()),
            _ => return Err(RpcError::invalid_params("invalid search key for this action")),
        };
        if token.len() != 64 || !token.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) {
            return Err(RpcError::invalid_params("invalid search key review"));
        }
        let offer = {
            let mut offers = self.0.web_search_key_offers.0.lock();
            let offer = offers.get(&token).filter(|offer| offer.source == source && offer.action == action && offer.issued.elapsed() < OFFER_DURATION);
            if offer.is_none() {
                return Err(stale_offer());
            }
            offers.remove(&token).ok_or_else(stale_offer)?
        };
        let server = self.clone();
        let offer = tokio::task::spawn_blocking(move || {
            let name = server.guarded_key_name(&offer.source)?;
            if credentials::edit_stamp(&name).map_err(|_| credential_unavailable())? != offer.prior {
                return Err(stale_offer());
            }
            Ok(offer)
        }).await.map_err(|_| credential_unavailable())??;
        let test = match &key {
            Some(key) => Some(probe(source.clone(), key.clone()).await),
            None => None,
        };
        if test.is_some_and(|test| !test.ok) {
            return Ok(WebSearchUpdateKeyResult { source, action, updated: false, test });
        }
        let server = self.clone();
        tokio::task::spawn_blocking(move || {
            if offer.issued.elapsed() >= OFFER_DURATION {
                return Err(stale_offer());
            }
            let name = server.guarded_key_name(&offer.source)?;
            if !credentials::update_if_unchanged(&name, &offer.prior, key.as_deref()).map_err(|_| credential_unavailable())? {
                return Err(stale_offer());
            }
            Ok(())
        }).await.map_err(|_| credential_unavailable())??;
        Ok(WebSearchUpdateKeyResult { source, action, updated: true, test })
    }

    /// Tries a key with a real search and keeps it unless the service refused it. A service that
    /// had no key goes first in the list: a key is added to be used. Its switch goes on.
    pub async fn web_search_set_key(&self, params: WebSearchSetKeyParams) -> Result<WebSearchSetKeyResult, RpcError> {
        let key = params.key.trim().to_string();
        if key.is_empty() {
            return Err(RpcError::invalid_params("the key is empty"));
        }
        let server = self.clone();
        let (settings, status) = tokio::task::spawn_blocking(move || server.web_search_now()).await.map_err(|e| RpcError::internal(e.to_string()))??;
        let source = status.sources.iter().find(|s| s.id == params.source).ok_or_else(|| RpcError::invalid_params(format!("no search service '{}'", params.source)))?;
        if source.needs == WebSearchNeeds::Account {
            return Err(RpcError::invalid_params(format!("{} uses its model account's key", source.name)));
        }
        let test = web_search::test(&settings, &self.0.llm, &source.id, Some(key.clone()), &CancellationToken::new()).await.map_err(RpcError::invalid_params)?;
        if test.error == Some(WebSearchErrorKind::AuthFailed) {
            return Ok(WebSearchSetKeyResult { saved: false, test });
        }
        let name = format!("{}{}", web_search::CREDENTIAL_PREFIX, source.id);
        tokio::task::spawn_blocking(move || her_llm::credentials::set(&name, &key))
            .await
            .map_err(|e| RpcError::internal(e.to_string()))?
            .map_err(crate::customize::store_error)?;
        let added = source.key.is_none();
        let mut edits = Vec::new();
        if added {
            let mut order: Vec<&str> = vec![source.id.as_str()];
            order.extend(status.sources.iter().map(|s| s.id.as_str()).filter(|id| *id != source.id));
            edits.push(ConfigEdit { key_path: "web_search.order".into(), value: json!(order), merge: Default::default() });
        }
        if settings.is_disabled(&source.id) {
            let disabled: Vec<&String> = settings.disabled.iter().filter(|id| **id != source.id).collect();
            edits.push(ConfigEdit { key_path: "web_search.disabled".into(), value: json!(disabled), merge: Default::default() });
        }
        if !edits.is_empty() {
            self.config_write(ConfigWriteParams { layer: ConfigLayer::User, cwd: None, edits, expected_version: None }).await?;
        }
        Ok(WebSearchSetKeyResult { saved: true, test })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::server::ServerOptions;
    use her_core::HerHome;
    use her_llm::credentials::CredentialStore;

    #[tokio::test]
    async fn guarded_web_search_key_rechecks_store_after_synthetic_probe() {
        const SOURCE: &str = "tavily";
        const NAME: &str = "web-search.tavily";
        let dir = tempfile::tempdir().unwrap();
        let home = HerHome::new(dir.path().join("home"));
        home.ensure().unwrap();
        let external = crate::model_key::test_credential_store();
        let server = Server::new(ServerOptions {
            home, cwd: dir.path().to_owned(), overrides: vec![], mcp_servers: vec![], doc_worker: her_docs::Launcher::Thread,
        }).unwrap();
        let offer = |action| {
            let server = &server;
            async move { server.web_search_key_offer(WebSearchKeyOfferParams { source: SOURCE.into(), action }).await.unwrap() }
        };
        let params = |offer: WebSearchKeyOfferResult, key: &str| WebSearchUpdateKeyParams {
            source: offer.source, action: offer.action, token: offer.token, key: Some(key.into()),
        };
        let ok = WebSearchTestResult { ok: true, count: 3, elapsed_ms: 1, error: None };
        let rejected = WebSearchTestResult { ok: false, count: 0, elapsed_ms: 1, error: Some(WebSearchErrorKind::AuthFailed) };

        let review = offer(WebSearchKeyAction::Add).await;
        let reply = server.update_web_search_key_with(params(review, "fixture-rejected"), |_, _| async { rejected }).await.unwrap();
        assert!(!reply.updated && reply.test == Some(rejected));
        assert!(external.get(NAME).unwrap().is_none());

        let review = offer(WebSearchKeyAction::Add).await;
        let reply = server.update_web_search_key_with(params(review, "fixture-original"), |source, key| async move {
            assert!(source == SOURCE && key == "fixture-original");
            ok
        }).await.unwrap();
        assert!(reply.updated && reply.test == Some(ok));

        let review = offer(WebSearchKeyAction::Replace).await;
        let result = server.update_web_search_key_with(params(review, "fixture-race"), |_, _| async {
            // A legacy writer can change and restore a key while the probe is pending.
            credentials::set(NAME, "fixture-other").unwrap();
            credentials::set(NAME, "fixture-original").unwrap();
            ok
        }).await;
        assert_eq!(result.err().unwrap().kind(), Some("web_search_key_stale"));
        assert!(external.get(NAME).unwrap().as_deref() == Some("fixture-original"));

        let review = offer(WebSearchKeyAction::Replace).await;
        let result = server.update_web_search_key_with(params(review, "fixture-race"), |_, _| async {
            // A separate CLI process does not share Her's local generation or cache.
            external.set(NAME, "fixture-external").unwrap();
            ok
        }).await;
        assert_eq!(result.err().unwrap().kind(), Some("web_search_key_stale"));
        assert!(external.get(NAME).unwrap().as_deref() == Some("fixture-external"));

        let review = offer(WebSearchKeyAction::Replace).await;
        let reply = server.update_web_search_key_with(params(review, "fixture-confirmed"), |_, _| async { ok }).await.unwrap();
        assert!(reply.updated && reply.test == Some(ok));
        assert!(external.get(NAME).unwrap().as_deref() == Some("fixture-confirmed"));
    }
}
