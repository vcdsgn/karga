//! Shared legacy bridge runtime. Moving it must not alter wire or lifecycle behavior.

use crate::config::DeviceStore;
use crate::{cli, config, fcm, hermes, metrics, observer, pairing, proxy};
use anyhow::{Context, Result};
use std::future::IntoFuture;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::watch;
use tracing_subscriber::EnvFilter;

/// Bound on graceful-shutdown drain after SIGTERM/SIGINT (AUDIT F9).
const DRAIN_TIMEOUT: Duration = Duration::from_secs(10);
/// How long the configured address is waited for (BL-45): at boot this server can start before Tailscale has its
/// address, and a bind to it fails until then.
const BIND_WAIT: Duration = Duration::from_secs(120);
/// How often the config file is checked for allowlist changes (AUDIT F11:
/// `pair`/`unpair` take effect without bouncing live connections).
const RELOAD_POLL: Duration = Duration::from_secs(5);
/// How often the gateway is asked which bots it serves (karga-dev #14): one identify on its control socket
/// and one list, a few kilobytes. A profile added on the machine, or a gateway that started after karga-core,
/// is offered without a restart of karga-core.
const ASK_BOTS_EVERY: Duration = Duration::from_secs(30);

/// Ask the gateway which bots it serves and teach the roster (`bots.rs`), the way `karga setup` asks it
/// (`Gateway::profiles`). `Err` when the gateway could not be asked (not running, or not this machine's):
/// the roster then keeps what it last knew.
async fn ask_bots(home: &Path, roster: &crate::bots::Roster) -> hermes::Result<()> {
    let listed = hermes::Gateway::discover(home).await?.profiles().await?;
    let flags: Vec<(String, bool)> = listed
        .iter()
        .map(|profile| (profile.name.clone(), profile.served))
        .collect();
    roster.learn(&flags);
    Ok(())
}

/// Hermes' home, read as `karga setup` reads it (`setup::backend::from_environment`): `$HOME`, and
/// `HERMES_HOME` when it is set.
fn hermes_home() -> hermes::Result<PathBuf> {
    let user = std::env::var_os("HOME")
        .map(PathBuf::from)
        .filter(|p| p.is_absolute())
        .ok_or(hermes::Error::UnsafeControl)?;
    let explicit = std::env::var_os("HERMES_HOME").map(PathBuf::from);
    hermes::default_home(&user, explicit.as_deref())
}

/// [`ask_bots`] now and every [`ASK_BOTS_EVERY`]. A change of the bots gets a line, and a gateway that stops
/// answering one warning per streak: nothing is retried faster for being logged more. The task ends with
/// the process.
fn watch_bots(home: PathBuf, roster: Arc<crate::bots::Roster>) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        let mut last = roster.get();
        let mut warned = false;
        loop {
            match ask_bots(&home, &roster).await {
                Ok(()) => {
                    if warned {
                        tracing::info!("the gateway answers again: its bots are asked as before");
                        warned = false;
                    }
                    let now = roster.get();
                    if now != last {
                        tracing::info!(bots = ?now.health(), "the bots this server offers changed");
                        last = now;
                    }
                }
                Err(e) if !warned => {
                    tracing::warn!(
                        error = %e,
                        secs = ASK_BOTS_EVERY.as_secs(),
                        "the gateway could not be asked which bots it serves; they stay as last known and are asked again"
                    );
                    warned = true;
                }
                Err(_) => {}
            }
            tokio::time::sleep(ASK_BOTS_EVERY).await;
        }
    })
}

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
    // The bots this server offers a paired phone (karga-dev #14, #20): the default bot from the config, and every
    // profile of the machine from the gateway's own answer as it changes (`ask_bots`). A config change to the
    // default bot is a restart, like every key but `devices`.
    let roster = crate::bots::Roster::new(&cfg.profile);
    // The wire step's shared part (`wire.rs`): every phone socket's step, the observer and the model
    // probe see the same chats Karga opened, the same default bot's model and the same bots.
    let wire = crate::wire::Shared::load(
        config_file.parent().unwrap_or(std::path::Path::new(".")),
        roster.clone(),
    );
    let _observer = observer::spawn(
        cfg.clone(),
        push_hub.clone(),
        live.clone(),
        metrics.clone(),
        wire.clone(),
        roster.clone(),
    );
    let _watch = wire.clone().watch(cfg.upstream_url());
    // Which of them the gateway serves, asked now and every 30 s (`watch_bots`). A Hermes home that cannot
    // be read leaves the bots as the config names them: offered, and shown as not served.
    let _bots = match hermes_home() {
        Ok(home) => Some(watch_bots(home, roster.clone())),
        Err(e) => {
            tracing::warn!(error = %e, "Hermes' home could not be read: the bots stay as the config names them");
            None
        }
    };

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
        roster,
    );
    let listener = bind_when_there(&cfg.bind, BIND_WAIT, || tokio::net::TcpListener::bind(&cfg.bind)).await?;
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

/// Binds `addr`, waiting up to `limit` for this machine to have the address (BL-45). Any other failure, a port in
/// use among them, is the caller's at once.
async fn bind_when_there<T, F>(addr: &str, limit: Duration, mut bind: impl FnMut() -> F) -> Result<T>
where
    F: std::future::Future<Output = std::io::Result<T>>,
{
    let deadline = tokio::time::Instant::now() + limit;
    let mut pause = Duration::from_millis(500);
    let mut said = false;
    loop {
        match bind().await {
            Ok(listener) => return Ok(listener),
            Err(e) if e.kind() == std::io::ErrorKind::AddrNotAvailable => {
                if tokio::time::Instant::now() + pause > deadline {
                    anyhow::bail!(
                        "this computer does not have the address {addr}, after {} s of waiting. Is Tailscale running? If the \
                         address has changed, run karga setup again.",
                        limit.as_secs()
                    );
                }
                if !said {
                    tracing::info!("waiting for this computer to have the address {addr}");
                    said = true;
                }
                tokio::time::sleep(pause).await;
                pause = (pause * 2).min(Duration::from_secs(5));
            }
            Err(e) => return Err(e).with_context(|| format!("listening on {addr}")),
        }
    }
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
    mod bind {
        use super::super::*;
        use std::io::{Error, ErrorKind};

        /// A bind that fails `times` with `kind`, then answers how often it was asked.
        async fn after(times: u32, kind: ErrorKind) -> (Result<u32>, u32) {
            let asked = std::cell::Cell::new(0);
            let answer = bind_when_there("192.0.2.1:8904", Duration::from_secs(120), || {
                asked.set(asked.get() + 1);
                let n = asked.get();
                async move { if n <= times { Err(Error::from(kind)) } else { Ok(n) } }
            })
            .await;
            (answer, asked.get())
        }

        #[tokio::test(start_paused = true)]
        async fn an_address_that_comes_later_is_waited_for() {
            assert_eq!(after(4, ErrorKind::AddrNotAvailable).await.0.unwrap(), 5);
        }

        #[tokio::test(start_paused = true)]
        async fn an_address_that_never_comes_ends_in_plain_words() {
            let (answer, asked) = after(u32::MAX, ErrorKind::AddrNotAvailable).await;
            let words = answer.unwrap_err().to_string();
            assert!(words.contains("does not have the address 192.0.2.1:8904"), "{words}");
            assert!(asked > 5 && asked < 60, "asked {asked} times");
        }

        #[tokio::test(start_paused = true)]
        async fn a_port_in_use_fails_at_once() {
            let (answer, asked) = after(u32::MAX, ErrorKind::AddrInUse).await;
            assert!(answer.unwrap_err().to_string().contains("listening on"));
            assert_eq!(asked, 1);
        }
    }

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
