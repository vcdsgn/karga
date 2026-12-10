//! Shared legacy bridge runtime. Moving it must not alter wire or lifecycle behavior.

use crate::config::DeviceStore;
use crate::{cli, config, fcm, metrics, observer, pairing, proxy};
use anyhow::{Context, Result};
use std::future::IntoFuture;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::watch;
use tracing_subscriber::EnvFilter;

/// Bound on graceful-shutdown drain after SIGTERM/SIGINT (AUDIT F9).
const DRAIN_TIMEOUT: Duration = Duration::from_secs(10);
/// How often the config file is checked for allowlist changes (AUDIT F11:
/// `pair`/`unpair` take effect without bouncing live connections).
const RELOAD_POLL: Duration = Duration::from_secs(5);

pub async fn run_legacy(args: Vec<String>) -> Result<()> {
    crate::identity::check()?;
    match args.first().map(String::as_str) {
        None | Some("serve") => serve().await,
        Some("pair") | Some("pair-qr") | Some("unpair") | Some("list") => {
            // Pairing is a quick CLI action — no tracing setup needed.
            cli::run(&args)
        }
        Some(other) => {
            anyhow::bail!("unknown subcommand {other:?} — try 'karga-core pair', 'unpair', 'list', or 'serve'");
        }
    }
}

async fn serve() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info")),
        )
        .init();

    // load() validates: token present after the env overlay, no wildcard
    // bind, sane upstream URL (AUDIT F13).
    let cfg = config::load()?;
    let store = DeviceStore::new(cfg.device_keys()?);
    tracing::info!(
        bind = %cfg.bind,
        upstream = %cfg.upstream,
        devices = store.len(),
        version = %crate::version::describe(),
        "karga-core starting"
    );
    // K50: where dictation goes, surfaced once at boot — never a key.
    if let Some(d) = &cfg.dictation {
        tracing::info!(provider = ?d.provider, url = %d.url, "dictation config");
    }

    let (shutdown_tx, _shutdown_rx) = watch::channel(false);
    let shutdown = Arc::new(shutdown_tx);
    let config_file = config::config_path();
    let pairing = pairing::PairingSessions::new(pairing::session_file_for(&config_file));

    // N12: hub/live/metrics are built once and shared by the router, the
    // register routes and the observer — one push state, one live-device
    // truth. Unreachable error: `config::load()` already refused an enabled
    // non-dry-run config with a broken service account (contract §7).
    let metrics = Arc::new(metrics::Metrics::default());
    let push_hub = fcm::PushHub::production(&cfg.push, metrics.clone())
        .expect("push hub (config validation covers the service account)");
    let live = proxy::LiveDevices::default();
    // The wire step's shared part (`wire.rs`): every phone socket's step, the observer and the model
    // probe see the same chats Karga opened and the same profile model.
    let wire = crate::wire::Shared::load(config_file.parent().unwrap_or(std::path::Path::new(".")));
    let _observer = observer::spawn(cfg.clone(), push_hub.clone(), live.clone(), metrics.clone(), wire.clone());
    let _models = wire.models.clone().keep_fresh(cfg.upstream_url());

    let app = proxy::router_with_push(
        cfg.clone(),
        store.clone(),
        shutdown.clone(),
        pairing.clone(),
        config_file,
        push_hub,
        live,
        metrics.clone(),
        wire,
    );
    let listener = tokio::net::TcpListener::bind(&cfg.bind).await?;
    tracing::info!("listening on {}", cfg.bind);

    spawn_device_reload(store, config::config_path());
    spawn_pairing_reload(pairing);

    let server = axum::serve(
        listener,
        app.into_make_service_with_connect_info::<SocketAddr>(),
    )
    .with_graceful_shutdown(shutdown_signal(shutdown))
    // WithGracefulShutdown is IntoFuture-only (opaque ServeFuture); realize
    // it so we can pin + select on it.
    .into_future();
    tokio::pin!(server);

    // F9-REG fix (B6, docs/QA.md): the process runs indefinitely until a
    // signal arrives — only then does the drain budget arm. Never wrap the
    // server lifetime itself in the timeout (that crash-looped production
    // with a ~10 s-up / 5 s-down cycle).
    tokio::select! {
        res = &mut server => {
            // serve ended without a signal (listener error / premature end).
            return res.context("server ended before a shutdown signal");
        }
        () = wait_for_signal() => {}
    }

    // Signal received: live connections are already closing on the watch
    // (1001 "sidecar shutting down"); bound the drain FROM HERE so a wedged
    // connection can't hang the exit (AUDIT F9).
    let deadline = tokio::time::Instant::now() + DRAIN_TIMEOUT;
    match tokio::time::timeout_at(deadline, server).await {
        Ok(result) => result?,
        Err(_) => {
            tracing::warn!(
                secs = DRAIN_TIMEOUT.as_secs(),
                "drain deadline exceeded; exiting"
            );
        }
    }
    // The serve future ends with the accept loop. It has not waited for the
    // sessions: a WebSocket left hyper's books at its upgrade and runs in a
    // task of its own, which may still be writing its 1001 close frame.
    // Returning now would close the socket in front of that frame, and the
    // phone would see a bare EOF where 1001 was promised. Every accepted
    // session holds an ActiveGuard until its frame is sent, so no session
    // live means every frame is on the wire. Wait for that, same budget.
    drain_sessions(&metrics, deadline).await;
    Ok(())
}

/// Wait until no session is live, or until the drain deadline passes.
/// Polling, like the config reloads above: no new dependency, and one tick
/// is far shorter than the budget it guards.
async fn drain_sessions(metrics: &metrics::Metrics, deadline: tokio::time::Instant) {
    const TICK: Duration = Duration::from_millis(20);
    while metrics.connections_active() > 0 {
        if tokio::time::timeout_at(deadline, tokio::time::sleep(TICK))
            .await
            .is_err()
        {
            tracing::warn!(
                active = metrics.connections_active(),
                secs = DRAIN_TIMEOUT.as_secs(),
                "sessions still draining at the deadline; exiting"
            );
            break;
        }
    }
}

/// Poll the config file's (mtime, len); on change, swap the device
/// allowlist. Chose polling over inotify/SIGHUP: zero new deps, no user
/// action, and a 5 s staleness window is fine for pairing. Only `devices`
/// is applied live — other key changes are logged and need a restart.
fn spawn_device_reload(store: DeviceStore, path: PathBuf) {
    tokio::spawn(async move {
        let mut last = file_sig(&path);
        loop {
            tokio::time::sleep(RELOAD_POLL).await;
            let cur = file_sig(&path);
            if cur == last {
                continue;
            }
            last = cur;
            match config::load_raw_devices(&path) {
                Ok(keys) => {
                    let n = keys.len();
                    store.replace(keys);
                    tracing::info!(devices = n, "device allowlist reloaded");
                }
                Err(e) => {
                    // Keep the previous allowlist; the next file change retries.
                    tracing::warn!(error = %e, "config reload failed; keeping previous allowlist");
                }
            }
        }
    });
}

/// Poll the pairing session file (B11) so `pair-qr` sessions arm without
/// restarting the daemon; the same loop notices CLI cleanup (file gone).
fn spawn_pairing_reload(pairing: pairing::PairingSessions) {
    tokio::spawn(async move {
        let path = pairing.file().to_path_buf();
        let mut last = file_sig(&path);
        loop {
            tokio::time::sleep(Duration::from_millis(500)).await;
            let cur = file_sig(&path);
            if cur == last {
                pairing.clear_if_file_gone();
                continue;
            }
            last = cur;
            if !path.exists() {
                pairing.clear_if_file_gone();
                continue;
            }
            match pairing.refresh_from_file() {
                Ok(true) => tracing::info!("pairing session armed (5 min, single use)"),
                Ok(false) => {} // result write-back, not a session
                Err(e) => tracing::warn!(error = %e, "bad pairing session file; ignored"),
            }
        }
    });
}

fn file_sig(path: &std::path::Path) -> Option<(std::time::SystemTime, u64)> {
    let m = std::fs::metadata(path).ok()?;
    Some((m.modified().ok()?, m.len()))
}

/// Wait for SIGINT or SIGTERM (no side effects) — called by both the
/// graceful-shutdown driver and the drain-budget armer.
async fn wait_for_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };
    #[cfg(unix)]
    let terminate = async {
        match tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()) {
            Ok(mut sig) => {
                sig.recv().await;
            }
            Err(_) => futures_util::future::pending::<()>().await,
        }
    };
    #[cfg(not(unix))]
    let terminate = futures_util::future::pending::<()>();

    tokio::select! {
        _ = ctrl_c => {},
        _ = terminate => {},
    }
}

/// Resolve on SIGINT or SIGTERM, then flag every live connection to close
/// with 1001 "sidecar shutting down" (AUDIT F9).
async fn shutdown_signal(shutdown: Arc<watch::Sender<bool>>) {
    wait_for_signal().await;
    tracing::info!("shutdown signal received; draining connections");
    let _ = shutdown.send(true);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test(start_paused = true)]
    async fn the_drain_ends_once_the_last_session_has_closed() {
        let metrics = Arc::new(metrics::Metrics::default());
        metrics.conn_opened();
        metrics.conn_opened();
        metrics.conn_closed();
        let closing = metrics.clone();
        tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(150)).await;
            closing.conn_closed();
        });
        let start = tokio::time::Instant::now();
        drain_sessions(&metrics, start + DRAIN_TIMEOUT).await;
        let elapsed = start.elapsed();
        assert!(
            elapsed >= Duration::from_millis(150),
            "ended before the last session closed: {elapsed:?}"
        );
        assert!(
            elapsed < DRAIN_TIMEOUT,
            "waited for the deadline, not the session: {elapsed:?}"
        );
        assert_eq!(metrics.connections_active(), 0);
    }

    #[tokio::test(start_paused = true)]
    async fn a_session_that_never_closes_ends_the_drain_at_the_deadline() {
        let metrics = metrics::Metrics::default();
        metrics.conn_opened();
        let start = tokio::time::Instant::now();
        drain_sessions(&metrics, start + DRAIN_TIMEOUT).await;
        assert_eq!(start.elapsed(), DRAIN_TIMEOUT);
        assert_eq!(
            metrics.connections_active(),
            1,
            "the wedge is left to the exit"
        );
    }

    #[tokio::test(start_paused = true)]
    async fn with_no_session_live_the_drain_returns_at_once() {
        let metrics = metrics::Metrics::default();
        let start = tokio::time::Instant::now();
        drain_sessions(&metrics, start + DRAIN_TIMEOUT).await;
        assert_eq!(start.elapsed(), Duration::ZERO);
    }
}
