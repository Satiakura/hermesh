//! First-time mobile key setup uses only the shipped provider endpoints. A probe never
//! updates the model directory or exposes the provider's response body as an error.

use std::sync::LazyLock;
use std::time::Duration;

use crate::auth::AuthConfig;
use crate::catalog::{Catalog, ProviderConfig};
use crate::discovery::{ListedModel, parse_page, read_limited};
use crate::registry::ModelRegistry;

static BUILTIN: LazyLock<Option<Catalog>> = LazyLock::new(|| Catalog::builtin().ok());
const DIRECT_PROVIDERS: &[&str] = &[
    "deepseek",
    "openai",
    "anthropic",
    "google",
    "qwen",
    "kimi",
    "glm",
    "openrouter",
];

fn supported_provider(id: &str) -> bool {
    DIRECT_PROVIDERS.contains(&id)
}

#[derive(Clone)]
pub struct VerifiedProvider {
    id: String,
    base_url: String,
    models_path: String,
    anthropic: bool,
}

#[derive(Debug, PartialEq, Eq)]
pub enum ProbeError {
    Rejected,
    Unverified,
}

/// Return a capability carrying the same fixed endpoint that the probe will use. Ordinary
/// catalog edits to model descriptions don't change the route; endpoint, list, credential
/// configuration and header overrides do.
pub fn verified_provider(registry: &ModelRegistry, id: &str) -> Option<VerifiedProvider> {
    if !supported_provider(id) {
        return None;
    }
    let official = BUILTIN.as_ref()?.providers.get(id)?;
    let provider = registry.provider(id)?;
    if !canonical_route(&provider, official) {
        return None;
    }
    Some(VerifiedProvider {
        id: id.to_owned(),
        base_url: official.base_url.to_owned(),
        models_path: official.listing.path.clone()?,
        anthropic: official.api == "anthropic-messages",
    })
}

fn canonical_route(provider: &ProviderConfig, official: &ProviderConfig) -> bool {
    !provider.custom
        && provider.plan.is_none()
        && matches!(provider.auth, AuthConfig::ApiKey { .. })
        && provider.auth == official.auth
        && provider.api == official.api
        && provider.base_url == official.base_url
        && official.base_url.starts_with("https://")
        && provider.endpoints == official.endpoints
        && provider.headers == official.headers
        && provider.compat.auth_header == official.compat.auth_header
        && provider.listing.path == official.listing.path
        && provider.listing.from.is_none()
        && provider.listing.details == official.listing.details
        && provider.listing.entries.iter().all(|entry| {
            entry
                .base_url
                .as_ref()
                .is_none_or(|url| url == &official.base_url)
                && entry.api.as_ref().is_none_or(|api| api == &official.api)
                && entry
                    .compat
                    .as_ref()
                    .is_none_or(|compat| compat.auth_header.is_none())
        })
}

impl VerifiedProvider {
    pub async fn check(
        &self,
        registry: &ModelRegistry,
        key: &str,
    ) -> Result<Vec<ListedModel>, ProbeError> {
        let http = registry.http_client().map_err(|_| ProbeError::Unverified)?;
        let (name, value) = if self.anthropic {
            ("x-api-key", key.to_owned())
        } else {
            ("authorization", format!("Bearer {key}"))
        };
        let mut value =
            reqwest::header::HeaderValue::from_str(&value).map_err(|_| ProbeError::Unverified)?;
        value.set_sensitive(true);
        let checked = |path: &str| {
            let request = http
                .get(format!("{}{path}", self.base_url))
                .timeout(Duration::from_secs(8))
                .header(reqwest::header::ACCEPT, "application/json")
                .header(name, value.clone());
            if self.anthropic {
                request.header("anthropic-version", "2023-06-01")
            } else {
                request
            }
        };
        if self.id == "openrouter" {
            // Its models endpoint is public. Ask the authenticated current-key endpoint first.
            let key_info = response(checked("/key")).await?;
            if key_info
                .pointer("/data/label")
                .and_then(serde_json::Value::as_str)
                .is_none()
                || key_info
                    .pointer("/data/is_free_tier")
                    .and_then(serde_json::Value::as_bool)
                    .is_none()
            {
                return Err(ProbeError::Unverified);
            }
        }
        advertised_models(&response(checked(&self.models_path)).await?, key)
    }
}

async fn response(request: reqwest::RequestBuilder) -> Result<serde_json::Value, ProbeError> {
    let reply = request.send().await.map_err(|_| ProbeError::Unverified)?;
    match reply.status().as_u16() {
        401 | 403 => return Err(ProbeError::Rejected),
        200 => {}
        _ => return Err(ProbeError::Unverified),
    }
    let body = read_limited(reply, 16 * 1024 * 1024)
        .await
        .map_err(|_| ProbeError::Unverified)?;
    serde_json::from_slice(&body).map_err(|_| ProbeError::Unverified)
}

fn advertised_models(body: &serde_json::Value, key: &str) -> Result<Vec<ListedModel>, ProbeError> {
    let mut parsed = Vec::new();
    parse_page(body, &mut parsed).map_err(|_| ProbeError::Unverified)?;
    let models = sanitized_models(parsed, key);
    if models.is_empty() {
        Err(ProbeError::Unverified)
    } else {
        Ok(models)
    }
}

pub(crate) fn sanitized_models(parsed: Vec<ListedModel>, key: &str) -> Vec<ListedModel> {
    parsed
        .into_iter()
        .filter(|row| {
            !row.id.contains(key) && row.chat != Some(false) && row.tool_call != Some(false)
        })
        .map(|row| ListedModel {
            id: row.id,
            context_window: row.context_window,
            max_output_tokens: row.max_output_tokens,
            chat: row.chat,
            tool_call: row.tool_call,
            images: row.images,
            reasoning: row.reasoning,
            ..Default::default()
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::RegistryOptions;
    use std::io::{BufRead, BufReader, Write};
    use std::net::TcpListener;

    #[test]
    fn model_key_guard_rejects_configuration_that_could_reroute_the_key() {
        let builtins = Catalog::builtin().unwrap();
        let builtin_registry = ModelRegistry::new(builtins, RegistryOptions::default());
        assert!(
            DIRECT_PROVIDERS
                .iter()
                .all(|id| verified_provider(&builtin_registry, id).is_some())
        );
        assert!(verified_provider(&builtin_registry, "deepseek-anthropic").is_none());
        assert!(verified_provider(&builtin_registry, "bailian-token-plan").is_none());
        let original = builtin_registry.provider("deepseek").unwrap();
        let mut override_catalog = Catalog::builtin().unwrap();
        let was = override_catalog.providers.get_mut("deepseek").unwrap();
        was.base_url = "https://fixture.invalid".into();
        assert!(!canonical_route(was, &original));
        *was = original.clone();
        was.listing.path = Some("/not-the-reviewed-list".into());
        assert!(!canonical_route(was, &original));
        *was = original.clone();
        was.listing.entries[0].base_url = Some("https://fixture.invalid".into());
        assert!(!canonical_route(was, &original));
        *was = original.clone();
        was.headers
            .insert("authorization".into(), "fixture-header".into());
        assert!(!canonical_route(was, &original));
        *was = original.clone();
        was.listing.entries[0].name = Some("Customized model title".into());
        assert!(canonical_route(was, &original));
    }

    #[tokio::test]
    async fn model_key_verification_asks_authentication_endpoint_and_never_follows_redirect() {
        let registry = ModelRegistry::new(Catalog::builtin().unwrap(), RegistryOptions::default());
        let server = |steps: Vec<(&'static str, &'static str, &'static str)>| {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let base_url = format!("http://{}", listener.local_addr().unwrap());
            let thread = std::thread::spawn(move || {
                for (path, status, body) in steps {
                    let (mut stream, _) = listener.accept().unwrap();
                    stream
                        .set_read_timeout(Some(Duration::from_secs(2)))
                        .unwrap();
                    let mut input = BufReader::new(&stream);
                    let mut line = String::new();
                    input.read_line(&mut line).unwrap();
                    assert!(line.starts_with(&format!("GET {path} ")));
                    let mut saw_auth = false;
                    loop {
                        line.clear();
                        if input.read_line(&mut line).unwrap() == 0 || line == "\r\n" {
                            break;
                        }
                        saw_auth |=
                            line.eq_ignore_ascii_case("authorization: Bearer fixture-key\r\n");
                    }
                    assert!(saw_auth);
                    writeln!(&mut stream, "HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\nLocation: /leak\r\n\r\n{body}", body.len()).unwrap();
                }
                listener
            });
            (
                VerifiedProvider {
                    id: "openrouter".into(),
                    base_url,
                    models_path: "/models".into(),
                    anthropic: false,
                },
                thread,
            )
        };

        let (provider, thread) = server(vec![
            (
                "/key",
                "200 OK",
                r#"{"data":{"label":"fixture","is_free_tier":false}}"#,
            ),
            ("/models", "200 OK", r#"{"data":[{"id":"fixture/model"}]}"#),
        ]);
        let models = provider.check(&registry, "fixture-key").await.unwrap();
        assert_eq!(models.len(), 1);
        assert_eq!(models[0].id, "fixture/model");
        thread.join().unwrap();

        let (provider, thread) = server(vec![(
            "/key",
            "401 Unauthorized",
            "provider echo: fixture-key",
        )]);
        assert_eq!(
            provider.check(&registry, "fixture-key").await,
            Err(ProbeError::Rejected)
        );
        thread.join().unwrap();

        let (provider, thread) = server(vec![("/key", "302 Found", "")]);
        assert_eq!(
            provider.check(&registry, "fixture-key").await,
            Err(ProbeError::Unverified)
        );
        let listener = thread.join().unwrap();
        listener.set_nonblocking(true).unwrap();
        assert_eq!(
            listener.accept().unwrap_err().kind(),
            std::io::ErrorKind::WouldBlock
        );
    }
}
