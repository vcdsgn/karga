//! B3 QA integration suite (AUDIT F10) — the real `router()` end to end.
//!
//! The sidecar is a binary crate (no lib target), so these tests pull the
//! real modules in via `#[path]` at the crate root — `crate::` paths inside
//! the sources resolve here. `src/` is not modified (B3 constraint).
//!
//! Fixtures (all bind 127.0.0.1 ephemeral; production ports are never touched):
//!   - fake upstream:  tokio-tungstenite `accept_hdr_async` on 127.0.0.1:0
//!   - sidecar:        the real `proxy::router()` served over hyper
//!   - client:         tokio-tungstenite doing the actual /challenge + sign handshake

#[allow(dead_code)]
#[path = "../src/api.rs"]
mod api;
#[allow(dead_code)]
#[path = "../src/auth.rs"]
mod auth;
#[allow(dead_code)]
#[path = "../src/automations.rs"]
mod automations;
#[path = "../src/capabilities.rs"]
mod capabilities;
#[allow(dead_code)]
#[path = "../src/bots.rs"]
mod bots;
#[allow(dead_code)]
#[path = "../src/branch_retries.rs"]
mod branch_retries;
#[path = "../src/chat_pins.rs"]
mod chat_pins;
#[allow(dead_code)]
#[path = "../src/cli.rs"]
mod cli;
#[allow(dead_code)]
#[path = "../src/compress.rs"]
mod compress;
#[allow(dead_code)]
#[path = "../src/config.rs"]
mod config;
#[allow(dead_code)]
#[path = "../src/devices.rs"]
mod devices;
#[allow(dead_code)]
#[path = "../src/dictation/mod.rs"]
mod dictation;
#[allow(dead_code)]
#[path = "../src/fcm.rs"]
mod fcm;
#[allow(dead_code)]
#[path = "../src/identity.rs"]
mod identity;
#[allow(dead_code)]
#[path = "../src/media.rs"]
mod media;
#[allow(dead_code)]
#[path = "../src/observer.rs"]
mod observer;
#[allow(dead_code)]
#[path = "../src/metrics.rs"]
mod metrics;
#[allow(dead_code)]
#[path = "../src/notifications.rs"]
mod notifications;
#[allow(dead_code)]
#[path = "../src/pairing.rs"]
mod pairing;
#[allow(dead_code)]
#[path = "../src/pairqr.rs"]
mod pairqr;
#[path = "../src/profile_guard.rs"]
mod profile_guard;
#[allow(dead_code)]
#[path = "../src/wire.rs"]
mod wire;
#[allow(dead_code)]
#[path = "../src/proxy.rs"]
mod proxy;
#[allow(dead_code)]
#[path = "../src/ratelimit.rs"]
mod ratelimit;
#[allow(dead_code)]
#[path = "../src/settings/mod.rs"]
mod settings;

#[path = "e2e/media.rs"]
mod media_routes;
#[path = "e2e/api_passthrough.rs"]
mod api_passthrough;
#[path = "e2e/authn.rs"]
mod authn;
#[path = "e2e/busy_ack.rs"]
mod busy_ack;
#[path = "e2e/commands_menu.rs"]
mod commands_menu;
#[path = "e2e/chat_pins.rs"]
mod chat_pins_routes;
#[path = "e2e/chat_pins_live.rs"]
mod chat_pins_live;
#[path = "e2e/common.rs"]
mod common;
#[path = "e2e/frames_tests.rs"]
mod frames_tests;
#[path = "e2e/compress_leg.rs"]
mod compress_leg;
#[path = "e2e/compress_cross.rs"]
mod compress_cross;
#[path = "e2e/framesize.rs"]
mod framesize;
#[allow(dead_code)]
#[path = "e2e/observer.rs"]
mod observer_tests;
#[allow(dead_code)]
#[path = "e2e/karga_pair.rs"]
mod karga_pair;
#[path = "e2e/push.rs"]
mod push_routes;
#[path = "e2e/devices.rs"]
mod devices_routes;
#[path = "e2e/stt_config.rs"]
mod stt_config;
#[path = "e2e/dictation_upload.rs"]
mod dictation_upload;
#[allow(dead_code)]
#[path = "e2e/notifications_live.rs"]
mod notifications_live;
#[path = "e2e/stop_notice.rs"]
mod stop_notice;
#[path = "e2e/subprocess.rs"]
mod subprocess;
#[allow(dead_code)]
#[path = "e2e/wire_live.rs"]
mod wire_live;
