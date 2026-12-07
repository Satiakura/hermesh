//! Exact model API key management on this Her host.

use std::collections::HashMap;
use std::future::Future;
use std::time::{Duration, Instant};

use her_llm::AuthConfig;
use her_llm::credentials::{self, EditStamp};
use her_llm::discovery::{self, ListSource, ListedModel, ModelList};
use her_llm::guarded_model_key::{ProbeError, VerifiedProvider, verified_provider};
use her_protocol::api::{
    AuthAddKeyParams, AuthAddKeyResult, AuthKeyOfferParams, AuthKeyOfferResult,
    AuthUpdateKeyParams, AuthUpdateKeyResult, ModelKeyAction, error_code,
};
use her_rpc::RpcError;
use parking_lot::Mutex;
use uuid::Uuid;

use crate::server::Server;

const OFFER_TTL: Duration = Duration::from_secs(120);
const MAX_OFFERS: usize = 64;

struct KeyOffer {
    provider: String,
    action: Option<ModelKeyAction>,
    prior: EditStamp,
    issued: Instant,
}

#[derive(Default)]
pub(crate) struct KeyOffers(Mutex<HashMap<String, KeyOffer>>);

fn stale() -> RpcError {
    RpcError::with_kind(
        error_code::CONFIG_VERSION_CONFLICT,
        "model_key_stale",
        "This model key or its provider changed. Review it again.",
    )
}

fn store_unavailable() -> RpcError {
    RpcError::internal("The model credential store was not available.")
}

fn unverified(message: &str) -> RpcError {
    RpcError::with_kind(
        error_code::MODEL_UNAVAILABLE,
        "model_key_unverified",
        message,
    )
}

impl Server {
    fn check_candidate(
        &self,
        id: &str,
        action: Option<ModelKeyAction>,
    ) -> Result<(VerifiedProvider, EditStamp), RpcError> {
        let llm = &self.0.llm;
        let verified = verified_provider(llm, id).ok_or_else(stale)?;
        let Some(AuthConfig::ApiKey { env, value: None }) =
            llm.provider(id).map(|provider| provider.auth)
        else {
            return Err(stale());
        };
        if env
            .iter()
            .any(|name| std::env::var(name).is_ok_and(|value| !value.trim().is_empty()))
        {
            return Err(stale());
        }
        let prior = credentials::edit_stamp(id).map_err(|_| store_unavailable())?;
        if prior.has_key() != action.is_some() {
            return Err(stale());
        }
        Ok((verified, prior))
    }

    pub(crate) async fn model_key_offer(
        &self,
        params: AuthKeyOfferParams,
    ) -> Result<AuthKeyOfferResult, RpcError> {
        let server = self.clone();
        tokio::task::spawn_blocking(move || {
            let AuthKeyOfferParams { provider, action } = params;
            let (_, prior) = server.check_candidate(&provider, action)?;
            let now = Instant::now();
            let mut offers = server.0.model_key_offers.0.lock();
            offers.retain(|_, offer| now.duration_since(offer.issued) < OFFER_TTL);
            if offers.len() >= MAX_OFFERS {
                return Err(RpcError::invalid_params(
                    "too many pending model key reviews",
                ));
            }
            let token = format!("{}{}", Uuid::new_v4().simple(), Uuid::new_v4().simple());
            offers.insert(
                token.clone(),
                KeyOffer {
                    provider: provider.clone(),
                    action,
                    prior,
                    issued: now,
                },
            );
            Ok(AuthKeyOfferResult {
                provider,
                token,
                action,
            })
        })
        .await
        .map_err(|_| store_unavailable())?
    }

    pub(crate) async fn add_verified_model_key(
        &self,
        params: AuthAddKeyParams,
    ) -> Result<AuthAddKeyResult, RpcError> {
        let llm = self.0.llm.clone();
        self.add_verified_model_key_with(params, |provider, key| async move {
            provider.check(&llm, &key).await
        })
        .await
    }

    async fn add_verified_model_key_with<
        F: Future<Output = Result<Vec<ListedModel>, ProbeError>>,
    >(
        &self,
        params: AuthAddKeyParams,
        probe: impl FnOnce(VerifiedProvider, String) -> F,
    ) -> Result<AuthAddKeyResult, RpcError> {
        let AuthAddKeyParams {
            provider,
            token,
            key,
        } = params;
        let models = self
            .save_verified_model_key(&provider, &token, None, key, probe)
            .await?;
        Ok(AuthAddKeyResult {
            provider,
            saved: true,
            verified: true,
            models,
        })
    }

    pub(crate) async fn update_verified_model_key(
        &self,
        params: AuthUpdateKeyParams,
    ) -> Result<AuthUpdateKeyResult, RpcError> {
        let llm = self.0.llm.clone();
        self.update_verified_model_key_with(params, |provider, key| async move {
            provider.check(&llm, &key).await
        })
        .await
    }

    async fn update_verified_model_key_with<
        F: Future<Output = Result<Vec<ListedModel>, ProbeError>>,
    >(
        &self,
        params: AuthUpdateKeyParams,
        probe: impl FnOnce(VerifiedProvider, String) -> F,
    ) -> Result<AuthUpdateKeyResult, RpcError> {
        let AuthUpdateKeyParams {
            provider,
            action,
            token,
            key,
        } = params;
        let models = match (action, key) {
            (ModelKeyAction::Replace, Some(key)) => Some(
                self.save_verified_model_key(&provider, &token, Some(action), key, probe)
                    .await?,
            ),
            (ModelKeyAction::Remove, None) => {
                let offer = self.take_key_offer(&provider, &token, Some(action))?;
                let server = self.clone();
                tokio::task::spawn_blocking(move || {
                    server.store_model_key(&offer, None)?;
                    server.0.llm.directory().invalidate();
                    server.models_changed();
                    Ok::<(), RpcError>(())
                })
                .await
                .map_err(|_| store_unavailable())??;
                None
            }
            _ => return Err(RpcError::invalid_params("invalid model key submission")),
        };
        Ok(AuthUpdateKeyResult {
            provider,
            action,
            updated: true,
            verified: models.map(|_| true),
            models,
        })
    }

    fn take_key_offer(
        &self,
        provider: &str,
        token: &str,
        action: Option<ModelKeyAction>,
    ) -> Result<KeyOffer, RpcError> {
        if token.len() != 64
            || !token
                .bytes()
                .all(|value| value.is_ascii_digit() || (b'a'..=b'f').contains(&value))
        {
            return Err(RpcError::invalid_params("invalid model key review"));
        }
        let mut offers = self.0.model_key_offers.0.lock();
        if !offers.get(token).is_some_and(|offer| {
            offer.provider == provider
                && offer.action == action
                && offer.issued.elapsed() < OFFER_TTL
        }) {
            return Err(stale());
        }
        offers.remove(token).ok_or_else(stale)
    }

    fn store_model_key(&self, offer: &KeyOffer, key: Option<&str>) -> Result<(), RpcError> {
        if offer.issued.elapsed() >= OFFER_TTL
            || self.check_candidate(&offer.provider, offer.action)?.1 != offer.prior
            || !credentials::update_if_unchanged(&offer.provider, &offer.prior, key)
                .map_err(|_| store_unavailable())?
        {
            return Err(stale());
        }
        Ok(())
    }

    async fn save_verified_model_key<F: Future<Output = Result<Vec<ListedModel>, ProbeError>>>(
        &self,
        provider: &str,
        token: &str,
        action: Option<ModelKeyAction>,
        key: String,
        probe: impl FnOnce(VerifiedProvider, String) -> F,
    ) -> Result<u32, RpcError> {
        if key.is_empty() || key.len() > 4096 || !key.bytes().all(|value| value.is_ascii_graphic())
        {
            return Err(RpcError::invalid_params("invalid model API key"));
        }
        let offer = self.take_key_offer(provider, token, action)?;
        let server = self.clone();
        let (exact, offer) = tokio::task::spawn_blocking(move || {
            let (exact, stamp) = server.check_candidate(&offer.provider, offer.action)?;
            if offer.prior != stamp {
                return Err(stale());
            }
            Ok((exact, offer))
        })
        .await
        .map_err(|_| store_unavailable())??;
        let models =
            match tokio::time::timeout(Duration::from_secs(14), probe(exact, key.clone())).await {
                Ok(Ok(models)) if !models.is_empty() => models,
                Ok(Err(ProbeError::Rejected)) => {
                    return Err(RpcError::with_kind(
                        error_code::KEY_REJECTED,
                        "key_rejected",
                        "The provider rejected this API key.",
                    ));
                }
                _ => return Err(unverified("The provider did not verify this API key.")),
            };
        let server = self.clone();
        tokio::task::spawn_blocking(move || {
            let workspace = server.workspace(None).map_err(|_| store_unavailable())?;
            if let Some((provider, model)) = workspace
                .config
                .model
                .as_deref()
                .and_then(|value| value.split_once('/'))
                && provider == offer.provider
                && !models.iter().any(|row| row.id == model)
            {
                return Err(unverified(
                    "This key cannot use the model currently selected on the computer.",
                ));
            }
            let directory = server.0.llm.directory();
            let root = directory.lists_dir().ok_or_else(store_unavailable)?;
            server.store_model_key(&offer, Some(&key))?;
            let count = models.len() as u32;
            let now = discovery::now();
            let written = discovery::write_json(
                &root.join(format!("{}.json", offer.provider)),
                &ModelList {
                    version: 1,
                    fetched_at: Some(now.clone()),
                    checked_at: now,
                    source: ListSource::Provider,
                    credential: Some(discovery::fingerprint(&key)),
                    mobile_verified: true,
                    error: None,
                    models,
                },
            );
            directory.invalidate();
            server.models_changed();
            written.map_err(|_| {
                RpcError::internal("The key was saved but the model list could not be cached.")
            })?;
            Ok(count)
        })
        .await
        .map_err(|_| store_unavailable())?
    }
}

#[cfg(test)]
pub(crate) fn test_credential_store() -> credentials::FileStore {
    use std::sync::OnceLock;
    static TEMP: OnceLock<tempfile::TempDir> = OnceLock::new();
    let dir = TEMP.get_or_init(|| {
        let dir = tempfile::tempdir().unwrap();
        credentials::install(Box::new(credentials::FileStore {
            path: dir.path().join("credentials.toml"),
        }));
        dir
    });
    credentials::FileStore {
        path: dir.path().join("credentials.toml"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::server::ServerOptions;
    use her_core::HerHome;
    use her_llm::credentials::CredentialStore;
    use her_protocol::api::CredentialState;

    #[tokio::test]
    async fn first_model_key_requires_verified_current_offer_and_never_replaces() {
        const PROVIDER: &str = "deepseek";
        let external = test_credential_store();
        let dir = tempfile::tempdir().unwrap();
        let home = HerHome::new(dir.path().join("home"));
        home.ensure().unwrap();
        let server = Server::new(ServerOptions {
            home,
            cwd: dir.path().to_owned(),
            overrides: vec![],
            mcp_servers: vec![],
            doc_worker: her_docs::Launcher::Thread,
        })
        .unwrap();
        let row = || {
            server
                .list_models()
                .providers
                .into_iter()
                .find(|row| row.id == PROVIDER)
                .unwrap()
        };
        let offer = || {
            server.model_key_offer(AuthKeyOfferParams {
                provider: PROVIDER.into(),
                action: None,
            })
        };
        let request = |offer: &AuthKeyOfferResult, key: &str| AuthAddKeyParams {
            provider: offer.provider.clone(),
            token: offer.token.clone(),
            key: key.into(),
        };
        assert!(row().mobile_key_add);
        assert_eq!(row().credential, CredentialState::Missing);
        let reviewed = offer().await.unwrap();
        let mut wrong = request(&reviewed, "fixture-key");
        wrong.provider = "openai".into();
        let err = server
            .add_verified_model_key_with(wrong, |_, _| async {
                panic!("an offer for another provider must never send a probe")
            })
            .await
            .unwrap_err();
        assert_eq!(err.kind(), Some("model_key_stale"));
        let denied = server
            .add_verified_model_key_with(request(&reviewed, "fixture-rejected"), |_, _| async {
                Err(ProbeError::Rejected)
            })
            .await
            .unwrap_err();
        assert_eq!(denied.kind(), Some("key_rejected"));
        assert!(external.get(PROVIDER).unwrap().is_none());
        let stale = server
            .add_verified_model_key_with(request(&reviewed, "fixture-key"), |_, _| async {
                panic!("a rejected attempt must still consume its review")
            })
            .await
            .unwrap_err();
        assert_eq!(stale.kind(), Some("model_key_stale"));

        let reviewed = offer().await.unwrap();
        let unverified = server
            .add_verified_model_key_with(request(&reviewed, "fixture-unverified"), |_, _| async {
                Err(ProbeError::Unverified)
            })
            .await
            .unwrap_err();
        assert_eq!(unverified.kind(), Some("model_key_unverified"));
        assert!(external.get(PROVIDER).unwrap().is_none());

        let reviewed = offer().await.unwrap();
        server
            .add_verified_model_key_with(request(&reviewed, "fixture-racing"), |_, _| async {
                // A separate process saves its own key after verification starts.
                external.set(PROVIDER, "fixture-other-writer").unwrap();
                Ok(vec![ListedModel {
                    id: "fixture-model".into(),
                    ..Default::default()
                }])
            })
            .await
            .expect_err("different writer wins");
        assert_eq!(
            external.get(PROVIDER).unwrap().as_deref(),
            Some("fixture-other-writer")
        );
        let blocked = offer().await.unwrap_err();
        assert_eq!(blocked.kind(), Some("model_key_stale"));
        credentials::delete(PROVIDER).unwrap();

        let selected = HerHome::new(dir.path().join("configured"));
        selected.ensure().unwrap();
        let configured = Server::new(ServerOptions {
            home: selected,
            cwd: dir.path().to_owned(),
            overrides: vec!["model=deepseek/deepseek-flash".into()],
            mcp_servers: vec![],
            doc_worker: her_docs::Launcher::Thread,
        })
        .unwrap();
        let reviewed = configured
            .model_key_offer(AuthKeyOfferParams {
                provider: PROVIDER.into(),
                action: None,
            })
            .await
            .unwrap();
        let wrong = configured
            .add_verified_model_key_with(request(&reviewed, "fixture-restricted"), |_, _| async {
                Ok(vec![ListedModel {
                    id: "fixture-restricted-model".into(),
                    ..Default::default()
                }])
            })
            .await
            .unwrap_err();
        assert_eq!(wrong.kind(), Some("model_key_unverified"));
        assert!(external.get(PROVIDER).unwrap().is_none());

        let reviewed = offer().await.unwrap();
        let reply = server
            .add_verified_model_key_with(
                request(&reviewed, "fixture-accepted"),
                |_, key| async move {
                    assert_eq!(key, "fixture-accepted");
                    Ok(vec![ListedModel {
                        id: "fixture-restricted-model".into(),
                        ..Default::default()
                    }])
                },
            )
            .await
            .unwrap();
        assert!(reply.saved && reply.verified && reply.models == 1 && reply.provider == PROVIDER);
        assert_eq!(
            external.get(PROVIDER).unwrap().as_deref(),
            Some("fixture-accepted")
        );
        assert!(!row().mobile_key_add);
        assert_eq!(row().credential, CredentialState::Stored);
        let listing = server.list_models();
        assert_eq!(
            listing.defaults.unwrap().model.as_deref(),
            Some("deepseek/fixture-restricted-model")
        );
        assert!(
            listing
                .models
                .iter()
                .any(|row| row.id == "deepseek/fixture-restricted-model" && row.available)
        );
        assert!(
            !listing
                .models
                .iter()
                .any(|row| row.id == "deepseek/deepseek-flash" && row.available)
        );
        lifecycle(&server, &external, PROVIDER).await;
    }

    async fn lifecycle(server: &Server, external: &credentials::FileStore, provider: &str) {
        use ModelKeyAction::{Remove, Replace};
        let offer = |action| {
            server.model_key_offer(AuthKeyOfferParams {
                provider: provider.into(),
                action: Some(action),
            })
        };
        let submit = |action, review: &AuthKeyOfferResult, key: Option<&str>| AuthUpdateKeyParams {
            provider: provider.into(),
            action,
            token: review.token.clone(),
            key: key.map(str::to_owned),
        };
        let saved = || external.get(provider).unwrap();
        let available = || {
            server
                .list_models()
                .providers
                .into_iter()
                .find(|row| row.id == provider)
                .unwrap()
                .mobile_key_actions
        };
        assert_eq!(available(), [Replace, Remove]);

        let reviewed = offer(Replace).await.unwrap();
        assert_eq!(reviewed.action, Some(Replace));
        let wrong = server
            .update_verified_model_key_with(submit(Remove, &reviewed, None), |_, _| async {
                panic!("a different action must not reach the provider")
            })
            .await
            .unwrap_err();
        assert_eq!(wrong.kind(), Some("model_key_stale"));
        let refused = server
            .update_verified_model_key_with(
                submit(Replace, &reviewed, Some("fixture-refused-renewal")),
                |_, _| async { Err(ProbeError::Rejected) },
            )
            .await
            .unwrap_err();
        assert_eq!(refused.kind(), Some("key_rejected"));
        assert_eq!(saved().as_deref(), Some("fixture-accepted"));
        assert_eq!(
            server.list_models().defaults.unwrap().model.as_deref(),
            Some("deepseek/fixture-restricted-model")
        );
        let stale = server
            .update_verified_model_key_with(
                submit(Replace, &reviewed, Some("fixture-try-again")),
                |_, _| async { panic!("a refused replacement must still consume the review") },
            )
            .await
            .unwrap_err();
        assert_eq!(stale.kind(), Some("model_key_stale"));

        let before_change = offer(Remove).await.unwrap();
        let reviewed = offer(Replace).await.unwrap();
        let replaced = server
            .update_verified_model_key_with(
                submit(Replace, &reviewed, Some("fixture-renewed")),
                |_, key| async move {
                    assert_eq!(key, "fixture-renewed");
                    Ok(vec![ListedModel {
                        id: "fixture-renewed-model".into(),
                        ..Default::default()
                    }])
                },
            )
            .await
            .unwrap();
        assert_eq!(replaced.action, Replace);
        assert_eq!(
            (replaced.updated, replaced.verified, replaced.models),
            (true, Some(true), Some(1))
        );
        assert_eq!(saved().as_deref(), Some("fixture-renewed"));
        assert_eq!(
            server.list_models().defaults.unwrap().model.as_deref(),
            Some("deepseek/fixture-renewed-model")
        );
        let stale = server
            .update_verified_model_key_with(submit(Remove, &before_change, None), |_, _| async {
                panic!("remove must never probe")
            })
            .await
            .unwrap_err();
        assert_eq!(stale.kind(), Some("model_key_stale"));
        assert_eq!(saved().as_deref(), Some("fixture-renewed"));

        let reviewed = offer(Replace).await.unwrap();
        let stale = server
            .update_verified_model_key_with(
                submit(Replace, &reviewed, Some("fixture-racing")),
                |_, _| async {
                    external.set(provider, "fixture-other-device").unwrap();
                    Ok(vec![ListedModel {
                        id: "fixture-model".into(),
                        ..Default::default()
                    }])
                },
            )
            .await
            .unwrap_err();
        assert_eq!(stale.kind(), Some("model_key_stale"));
        assert_eq!(saved().as_deref(), Some("fixture-other-device"));
        // The direct fixture writer doesn't touch Her's shared stamp; simulate the
        // watcher invalidating both caches when a different process changes a key.
        credentials::forget(provider);
        server.0.llm.directory().invalidate();
        assert!(
            !server
                .list_models()
                .models
                .iter()
                .any(|m| m.id == "deepseek/fixture-renewed-model" && m.available)
        );

        let reviewed = offer(Remove).await.unwrap();
        let removed = server
            .update_verified_model_key_with(submit(Remove, &reviewed, None), |_, _| async {
                panic!("remove must never probe")
            })
            .await
            .unwrap();
        assert_eq!(
            serde_json::to_value(removed).unwrap(),
            serde_json::json!({
                "provider": provider, "action": "remove", "updated": true,
            })
        );
        assert_eq!(saved(), None);
        assert!(available().is_empty());
        assert!(
            server
                .model_key_offer(AuthKeyOfferParams {
                    provider: provider.into(),
                    action: None
                })
                .await
                .is_ok()
        );
    }
}
