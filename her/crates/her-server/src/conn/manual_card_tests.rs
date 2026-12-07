use super::*;
use her_core::cards::test_support::show_mobile_manual_login;
use her_rpc::Client;
use serde_json::{Value, json};
use std::time::Duration;

#[tokio::test]
async fn mobile_manual_login_uses_only_the_current_native_attachment() {
    let dir = tempfile::tempdir().unwrap();
    let home = her_core::HerHome::new(dir.path().join("home"));
    home.ensure().unwrap();
    std::fs::write(home.root().join("models.toml"), r#"
[providers.fixture]
name = "Fixture"
api = "openai-chat"
base_url = "http://127.0.0.1:0"
auth = "none"

[[providers.fixture.models]]
id = "local"
name = "Local"
context_window = 8192
max_output_tokens = 1024
"#).unwrap();
    let server = Server::new(crate::server::ServerOptions {
        home,
        cwd: dir.path().to_path_buf(),
        overrides: vec!["model=fixture/local".into()],
        mcp_servers: Vec::new(),
        doc_worker: her_docs::Launcher::Thread,
    }).unwrap();

    tokio::time::timeout(Duration::from_secs(12), async {
        let (wire, transport) = tokio::io::duplex(64 * 1024);
        let (reader, writer) = tokio::io::split(transport);
        let protocol = crate::native::NativeProtocol::new(server.clone());
        let task = tokio::spawn(run_connection(server.clone(), reader, writer, protocol));
        let (reader, writer) = tokio::io::split(wire);
        let (client, mut events) = Client::connect(reader, writer);
        client.request("initialize", json!({"protocol_version": 2})).await.unwrap();
        let bots = client.request("bots/subscribe", json!({})).await.unwrap();
        let bot = json!({"bot_id": bots["bots"][0]["id"]});
        let opened = client.request("bots/open", bot.clone()).await.unwrap();
        let session = opened["session_id"].as_str().unwrap();
        let id = "c_0123456789";
        let cards = server.hub(session).unwrap().shared.cards.as_ref().unwrap().upgrade().unwrap();
        show_mobile_manual_login(&cards, id).unwrap();
        drop(cards);

        let target = json!({"session_id": session, "card_id": id});
        let review = client.request("cards/mobile_manual_review", target.clone()).await.unwrap();
        let mut decline = json!({"session_id": session, "card_id": id, "digest": review["digest"]});
        let mut unexpected = decline.clone();
        unexpected["fields"] = json!({"f1": "synthetic"});
        assert!(client.request("cards/mobile_manual_decline", unexpected).await.is_err());
        assert_eq!(review.as_object().unwrap().len(), 10);
        assert_eq!(review["origin"], "https://example.test");
        assert_eq!(review["host"], "example.test");
        assert_eq!(review["mode"], "fill");
        assert_eq!(review["state"], "open");
        assert_eq!(review["asked_by"], "owner");
        assert_eq!(review["verify_only"], false);
        assert_eq!(review["session_id"], session);
        assert_eq!(review["card_id"], id);
        chrono::DateTime::parse_from_rfc3339(review["expires_at"].as_str().unwrap()).unwrap();
        assert!(!review.to_string().contains("not-in-receipt"));
        assert!(!review.to_string().contains("unpublished-target"));

        client.request("session/detach", json!({"session_id": session})).await.unwrap();
        assert!(client.request("cards/mobile_manual_review", target.clone()).await.is_err());
        assert!(client.request("cards/mobile_manual_decline", decline.clone()).await.is_err());
        let reopened = client.request("bots/open", bot).await.unwrap();
        assert_eq!(reopened["session_id"], session);
        assert_eq!(client.request("cards/mobile_manual_decline", decline.clone()).await.unwrap_err().kind(), Some("card_ended"));
        let fresh = client.request("cards/mobile_manual_review", target.clone()).await.unwrap();
        assert_ne!(fresh["digest"], review["digest"]);
        decline["digest"] = fresh["digest"].clone();
        assert_eq!(client.request("cards/mobile_manual_decline", decline.clone()).await.unwrap(),
            json!({"session_id": session, "card_id": id, "digest": fresh["digest"], "declined": true}));
        assert!(client.request("cards/mobile_manual_decline", decline).await.is_err());
        assert!(client.request("cards/mobile_manual_review", target).await.is_err());
        loop {
            let msg = events.recv().await.expect("native connection closed");
            let event = &msg.params()["event"];
            if msg.method() == "session/event" && event["type"] == "card_changed" && event["card_id"] == id
                && event["state"] == "declined" {
                break;
            }
        }
        client.request("server/shutdown", Value::Null).await.unwrap();
        task.await.unwrap();
    }).await.expect("timed out exercising the native card transition");
    server.close_all().await;
}
