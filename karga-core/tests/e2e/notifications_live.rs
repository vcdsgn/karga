//! Live check of the key check against Google — ignored by default: it
//! needs a real service-account key and talks to Google.
//!
//! ```text
//! KARGA_LIVE_KEY_FILE=/path/to/key.json \
//! KARGA_LIVE_CLIENT_PROPERTIES=android/local-firebase.properties \
//! cargo test --test e2e -- --ignored live_key --nocapture
//! ```
//!
//! Read-only: the token exchange, the empty-message probe (nothing is sent)
//! and three lookups. Prints no secret — the project id, the project number
//! and the Android app id are the public settings any client bundles; the
//! API key is only compared with the one the app build uses; a refusal
//! prints its step, HTTP status and the transport's own wording; and the
//! shape test prints key names only, with every value replaced by its type.

fn endpoints() -> crate::notifications::GoogleEndpoints {
    crate::notifications::GoogleEndpoints::production()
}

#[tokio::test]
#[ignore]
async fn live_key_check() {
    let path = std::env::var("KARGA_LIVE_KEY_FILE").expect("set KARGA_LIVE_KEY_FILE");
    let result = crate::notifications::verify_key_file(std::path::Path::new(&path), &endpoints())
        .await;
    let verified = match &result {
        Ok(v) => v,
        Err(stopped) => {
            eprintln!(
                "REFUSED: {} at {:?} (http status: {:?}; {})",
                stopped.refusal.as_str(),
                stopped.step,
                stopped.status,
                stopped.detail.as_deref().unwrap_or("Google answered")
            );
            if let Some(link) = stopped.refusal.recovery_link("karga-b6d14") {
                eprintln!("recovery link: {link}");
            }
            panic!("the key was refused: {}", stopped.refusal.as_str());
        }
    };
    eprintln!("key accepted by Google (token exchange)");
    eprintln!("messaging is on for the project (the empty-message probe was refused as invalid)");
    eprintln!("project_id={}", verified.project_id);
    eprintln!("sender_id={}", verified.client.sender_id);
    eprintln!("application_id={}", verified.client.application_id);
    let prefix = "KARGA_FIREBASE_API_KEY=";
    let expected = std::env::var("KARGA_LIVE_CLIENT_PROPERTIES")
        .ok()
        .and_then(|p| std::fs::read_to_string(p).ok())
        .and_then(|t| {
            t.lines()
                .find(|l| l.starts_with(prefix))
                .map(|l| l[prefix.len()..].trim().to_string())
        });
    match expected {
        Some(k) => eprintln!("api_key matches the app build's: {}", k == verified.client.api_key),
        None => eprintln!("api_key: not compared (set KARGA_LIVE_CLIENT_PROPERTIES)"),
    }
}

#[tokio::test]
#[ignore]
async fn live_key_shapes() {
    let path = std::env::var("KARGA_LIVE_KEY_FILE").expect("set KARGA_LIVE_KEY_FILE");
    let json = std::fs::read_to_string(&path).expect("read the key file");
    match crate::notifications::shapes(&json, &endpoints()).await {
        Ok(out) => {
            for (name, shape) in out {
                eprintln!("{name}: {shape}");
            }
        }
        Err(stopped) => eprintln!(
            "stopped: {} at {:?} (http status: {:?}; {})",
            stopped.refusal.as_str(),
            stopped.step,
            stopped.status,
            stopped.detail.as_deref().unwrap_or("Google answered")
        ),
    }
}
