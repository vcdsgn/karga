//! Performance plan §5: does the client-leg gzip (X1-C, `compress_for_client` in the upstream→client
//! pump) delay traffic on another connection?
//!
//! One connection receives fixture-shaped histories from the upstream; another makes small RPC round
//! trips through the same sidecar. The negotiated leg alternates off/on in blocks, so drift cancels; a
//! block with no history traffic at all is the baseline. Ordering and byte-exact frames are asserted;
//! the latencies are printed.
//!
//! Opt-in, and it has to be a release build (`lto = true` in Cargo.toml): flate2 in a debug build is
//! many times slower than the binary V runs, which would invent a stall.
//!
//!   cd karga-core && cargo test --release --offline --test e2e -- --ignored --nocapture compress_cross
//!
//! Two runtimes, as two tests: every core (production is `#[tokio::main]`) and two workers (a small host,
//! where one blocked worker is half the runtime). Two loads on the history connection: a burst (as many
//! frames as the sidecar takes; the most gzip work there can be, at whatever rate that leaves) and a
//! steady 10 frames a second (the same rate with and without gzip, so the rates are comparable).

use crate::common::*;
use futures_util::stream::{SplitSink, SplitStream};
use futures_util::{SinkExt, StreamExt};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::sync::{watch, Mutex as AsyncMutex};
use tokio_tungstenite::tungstenite::Message as TM;

/// One block of measurement.
const BLOCK: Duration = Duration::from_secs(4);
/// How many blocks per (pace, leg); the leg order alternates between them.
const REPEATS: usize = 3;
/// The paced profile: one history frame every so often, as a resume followed by a steady read.
const PACED_EVERY: Duration = Duration::from_millis(100);
/// Frames whose bytes are compared exactly (the first of each block); the rest are counted by marker.
const VERIFIED_FRAMES: usize = 200;

#[derive(Clone, Copy, PartialEq, Eq)]
enum Pace {
    /// Back to back: the sidecar's own read loop is the only brake.
    Burst,
    /// One history frame every [`PACED_EVERY`].
    Paced,
}

impl Pace {
    fn label(self) -> &'static str {
        match self {
            Pace::Burst => "burst",
            Pace::Paced => "paced 10/s",
        }
    }

    fn code(self) -> usize {
        usize::from(self == Pace::Paced)
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Leg {
    /// The app never advertised the capability: verbatim frames.
    Off,
    /// `x-karga-compress: gzip1`: a text frame of at least 1 KiB rides gzipped when that is smaller.
    Gzip1,
}

impl Leg {
    fn label(self) -> &'static str {
        match self {
            Leg::Off => "off",
            Leg::Gzip1 => "gzip1",
        }
    }

    fn headers(self) -> &'static [(&'static str, &'static str)] {
        match self {
            Leg::Off => &[],
            Leg::Gzip1 => &[("x-karga-compress", "gzip1")],
        }
    }
}

/// The histories connection A receives, in turn: the two synthetic resume fixtures (their recorded
/// shape, placeholder text) and a transcript the size of the 1.77 MB resume HQ10 measured.
fn histories() -> Vec<String> {
    let mut out = Vec::new();
    for name in [
        "../testdata/fixtures/2026-10-09-09d40f-reopen.json",
        "../testdata/fixtures/N13-resume-live-shape-2026-10-08.json",
    ] {
        let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join(name);
        out.push(std::fs::read_to_string(&path).unwrap_or_else(|e| panic!("fixture {name}: {e}")));
    }
    out.push(transcript(1_770_000));
    out
}

/// A transcript-shaped text frame (the shape of `compress_leg`'s, at HQ10's size).
fn transcript(len: usize) -> String {
    let mut s = String::from("{\"jsonrpc\":\"2.0\",\"result\":{\"messages\":[");
    while s.len() < len {
        s.push_str("{\"role\":\"user\",\"text\":\"a real sentence from V's chat\",\"row_id\":7},");
    }
    s.pop();
    s.push_str("]}}");
    s
}

/// CPU time of this whole process (the sidecar and both clients run in it): utime + stime of
/// `/proc/self/stat`, in clock ticks. Linux's USER_HZ is 100, so a tick is 10 ms.
fn cpu_ticks() -> u64 {
    let stat = std::fs::read_to_string("/proc/self/stat").expect("/proc/self.stat");
    let after_comm = &stat[stat.rfind(')').expect("comm") + 2..];
    let fields: Vec<&str> = after_comm.split_whitespace().collect();
    // field 14 is utime and 15 is stime; the first field after comm is field 3
    fields[11].parse::<u64>().expect("utime") + fields[12].parse::<u64>().expect("stime")
}

/// `p` of `v` (0.95 = p95) in microseconds, after sorting a copy.
fn pct(v: &[Duration], p: f64) -> u64 {
    let mut s = v.to_vec();
    s.sort();
    s[(((s.len().max(1) - 1) as f64 * p).round() as usize).min(s.len() - 1)].as_micros() as u64
}

fn median(v: &[u64]) -> u64 {
    let mut s = v.to_vec();
    s.sort();
    s[s.len() / 2]
}

struct Block {
    pace: &'static str,
    leg: &'static str,
    frames: usize,
    wire_bytes: usize,
    raw_bytes: usize,
    rtts: Vec<Duration>,
    cpu: Duration,
}

impl Block {
    fn print(&self, workers: &str) {
        println!(
            "{workers:>9} {:>11} {:>5}  A {:>6} frames {:>7.1} MiB on the wire for {:>7.1} MiB of text  \
             B n={:>6}  p50 {:>5}  p95 {:>5}  p99 {:>5}  max {:>6} µs  cpu {:>5.1}%",
            self.pace,
            self.leg,
            self.frames,
            self.wire_bytes as f64 / (1u64 << 20) as f64,
            self.raw_bytes as f64 / (1u64 << 20) as f64,
            self.rtts.len(),
            pct(&self.rtts, 0.50),
            pct(&self.rtts, 0.95),
            pct(&self.rtts, 0.99),
            pct(&self.rtts, 1.0),
            100.0 * self.cpu.as_secs_f64() / BLOCK.as_secs_f64(),
        );
    }
}

/// What a block needs: the sidecar, the RPC connection's halves, and the upstream's slots.
struct Ctx {
    side_addr: std::net::SocketAddr,
    histories: Arc<Vec<String>>,
    next_is_history: Arc<AtomicBool>,
    /// The stop channel of the history source about to be accepted.
    stop_slot: Arc<Mutex<Option<watch::Receiver<bool>>>>,
    /// [`Pace::code`] for the history source about to be accepted.
    pace_slot: Arc<AtomicUsize>,
    /// Connection B, the RPC peer: locked by one block at a time.
    b_sink: Arc<AsyncMutex<SplitSink<Ws, TM>>>,
    b_stream: Arc<AsyncMutex<SplitStream<Ws>>>,
}

/// One block, [`BLOCK`] long. With a pace and a leg, connection A receives histories meanwhile; B
/// makes RPC round trips throughout and is what gets measured.
async fn block(ctx: &Ctx, pace: Option<Pace>, leg: Option<Leg>) -> Block {
    let mut a_sink = None;
    let mut stop_tx = None;
    let mut a_reader = None;
    if let Some((pace, leg)) = pace.zip(leg) {
        let (tx, rx) = watch::channel(false);
        *ctx.stop_slot.lock().unwrap() = Some(rx);
        ctx.pace_slot.store(pace.code(), Ordering::SeqCst);
        ctx.next_is_history.store(true, Ordering::SeqCst);
        let cli_a = signed_connect_with(ctx.side_addr, &test_key(1), leg.headers())
            .await
            .unwrap_or_else(|e| panic!("upgrade A ({}): {e}", leg.label()));
        stop_tx = Some(tx);
        let (sink, stream) = cli_a.split();
        a_sink = Some(sink);
        let histories = ctx.histories.clone();
        let gzip = leg == Leg::Gzip1;
        a_reader = Some(tokio::spawn(async move {
            let (mut frames, mut wire, mut raw) = (0usize, 0usize, 0usize);
            let mut stream = stream;
            while let Some(Ok(m)) = stream.next().await {
                let (payload, on_wire) = match m {
                    TM::Text(t) => {
                        assert!(
                            !gzip || t.len() < crate::compress::MIN_BYTES,
                            "a negotiated leg sends big text gzipped"
                        );
                        let n = t.len();
                        (t.into_bytes(), n)
                    }
                    TM::Binary(b) => {
                        assert!(gzip, "no capability, no binary frames");
                        assert!(crate::compress::is_gzip(&b), "a compressed leg frame is marked gzip");
                        let n = b.len();
                        (crate::compress::gunzip(&b, 1 << 24).expect("inflate"), n)
                    }
                    TM::Close(_) => break,
                    _ => continue,
                };
                wire += on_wire;
                raw += payload.len();
                if frames < VERIFIED_FRAMES {
                    let expect = &histories[frames % histories.len()];
                    assert_eq!(payload, expect.as_bytes(), "frame {frames}: byte-exact, in order");
                }
                frames += 1;
            }
            (frames, wire, raw)
        }));
    }

    // B: one small RPC at a time, echoed by the upstream through the sidecar, until the block ends.
    let (b_stop_tx, b_stop) = watch::channel(false);
    let b_task = tokio::spawn({
        let b_sink = ctx.b_sink.clone();
        let b_stream = ctx.b_stream.clone();
        async move {
            let mut b_sink = b_sink.lock().await;
            let mut b_stream = b_stream.lock().await;
            let mut rtts = Vec::new();
            let mut id = 1u64;
            while !*b_stop.borrow() {
                let frame = TM::Text(format!(
                    "{{\"jsonrpc\":\"2.0\",\"id\":{id},\"method\":\"gateway.ping\"}}"
                ));
                let started = Instant::now();
                if b_sink.send(frame).await.is_err() {
                    panic!("B's connection ended in a block");
                }
                match tokio::time::timeout(RECV_SLACK, b_stream.next()).await {
                    Ok(Some(Ok(TM::Text(t)))) => assert!(t.contains(&format!("\"id\":{id}")), "ordering: {t}"),
                    other => panic!("B's echo {id}: {other:?}"),
                }
                rtts.push(started.elapsed());
                id += 1;
            }
            rtts
        }
    });

    let cpu0 = cpu_ticks();
    tokio::time::sleep(BLOCK).await;
    let cpu = Duration::from_millis(cpu_ticks().saturating_sub(cpu0) * 10);

    b_stop_tx.send(true).expect("stop B");
    let rtts = b_task.await.expect("B's task");
    let (frames, wire_bytes, raw_bytes) = match (stop_tx, a_sink, a_reader) {
        (Some(tx), Some(mut sink), Some(reader)) => {
            let _ = tx.send(true);
            let _ = sink.send(TM::Close(None)).await;
            let _ = sink.close().await;
            tokio::time::timeout(Duration::from_secs(5), reader)
                .await
                .expect("A's reader ends with the leg")
                .expect("A's reader task")
        }
        _ => (0, 0, 0),
    };
    Block {
        pace: pace.map(|p| p.label()).unwrap_or("none"),
        leg: leg.map(|l| l.label()).unwrap_or("-"),
        frames,
        wire_bytes,
        raw_bytes,
        rtts,
        cpu,
    }
}

/// Accepts the upgrade as it is (the handshake callback `accept_hdr_async` wants; a named function so
/// its lifetime is general enough for a spawned task).
fn callback(
    _req: &tokio_tungstenite::tungstenite::http::Request<()>,
    resp: tokio_tungstenite::tungstenite::http::Response<()>,
) -> Result<
    tokio_tungstenite::tungstenite::http::Response<()>,
    tokio_tungstenite::tungstenite::http::Response<Option<String>>,
> {
    Ok(resp)
}

/// The upstream: its next connection is the history source when the test says so, every other one
/// echoes what it is sent (the RPC peer). One listener, as the sidecar has one upstream URL.
async fn spawn_upstream(
    histories: Arc<Vec<String>>,
    next_is_history: Arc<AtomicBool>,
    stop_slot: Arc<Mutex<Option<watch::Receiver<bool>>>>,
    pace_slot: Arc<AtomicUsize>,
) -> u16 {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind upstream");
    let port = listener.local_addr().expect("addr").port();
    tokio::spawn(async move {
        loop {
            let Ok((stream, _)) = listener.accept().await else {
                return;
            };
            let ws = tokio_tungstenite::accept_hdr_async(stream, callback)
                .await
                .expect("upstream handshake");
            let (mut sink, mut src) = ws.split();
            if next_is_history.swap(false, Ordering::SeqCst) {
                // The history source: pushes frames until told to stop or the sidecar hangs up;
                // whatever A sends is discarded.
                let stop = stop_slot.lock().unwrap().take().expect("a stop channel per history leg");
                let pace = match pace_slot.load(Ordering::SeqCst) {
                    0 => Pace::Burst,
                    _ => Pace::Paced,
                };
                let histories = histories.clone();
                tokio::spawn(async move {
                    while let Some(Ok(_)) = src.next().await {}
                });
                tokio::spawn(async move {
                    let mut i = 0usize;
                    while !*stop.borrow() {
                        let text = histories[i % histories.len()].clone();
                        if sink.send(TM::Text(text)).await.is_err() {
                            break;
                        }
                        i += 1;
                        if pace == Pace::Paced {
                            tokio::time::sleep(PACED_EVERY).await;
                        }
                    }
                    let _ = sink.close().await;
                });
            } else {
                // An echo peer (an RPC connection).
                tokio::spawn(async move {
                    while let Some(Ok(m)) = src.next().await {
                        match m {
                            TM::Text(_) | TM::Binary(_) => {
                                if sink.send(m).await.is_err() {
                                    return;
                                }
                            }
                            TM::Close(_) => {
                                let _ = sink.send(m).await;
                                return;
                            }
                            _ => {}
                        }
                    }
                });
            }
        }
    });
    port
}

async fn run(workers: &'static str) {
    let histories = Arc::new(histories());
    let round: usize = histories.iter().map(|h| h.len()).sum();
    let next_is_history = Arc::new(AtomicBool::new(false));
    let stop_slot: Arc<Mutex<Option<watch::Receiver<bool>>>> = Arc::default();
    let pace_slot = Arc::new(AtomicUsize::new(0));
    let upstream_port = spawn_upstream(
        histories.clone(),
        next_is_history.clone(),
        stop_slot.clone(),
        pace_slot.clone(),
    )
    .await;
    let side = spawn_sidecar(upstream_port, 600, &[&test_key(1)]).await;

    // Connection B, the RPC peer. One round trip first, so its echo is known to be up before the next
    // upstream connection can be taken for the history source.
    let cli_b = signed_connect(side.addr, &test_key(1)).await.expect("upgrade B");
    let (b_sink, b_stream) = cli_b.split();
    let ctx = Ctx {
        side_addr: side.addr,
        histories,
        next_is_history,
        stop_slot,
        pace_slot,
        b_sink: Arc::new(AsyncMutex::new(b_sink)),
        b_stream: Arc::new(AsyncMutex::new(b_stream)),
    };
    let _ = block(&ctx, None, None).await; // B's first round trip (and the handshake's warm path)

    println!("\n{workers}: B makes one small RPC at a time through the sidecar; A receives histories in turn");
    println!("  (a round of histories is {round} bytes of text); one block is {BLOCK:?}; B's round trips in µs");
    let mut blocks = Vec::new();
    let baseline = block(&ctx, None, None).await; // no history traffic at all
    baseline.print(workers);
    blocks.push(baseline);
    let _ = block(&ctx, Some(Pace::Burst), Some(Leg::Gzip1)).await; // warm-up
    for pace in [Pace::Burst, Pace::Paced] {
        for r in 0..REPEATS {
            let order = if r % 2 == 0 {
                [Leg::Off, Leg::Gzip1]
            } else {
                [Leg::Gzip1, Leg::Off]
            };
            for leg in order {
                let b = block(&ctx, Some(pace), Some(leg)).await;
                b.print(workers);
                blocks.push(b);
            }
        }
    }
    println!("\n{workers}: medians of {REPEATS} blocks per cell (p95 per block in brackets)");
    println!("  {:>11} {:>5}  p50 µs  p95 µs  p99 µs  max µs", "histories", "leg");
    for (pace, leg) in [
        ("none", "-"),
        ("burst", "off"),
        ("burst", "gzip1"),
        ("paced 10/s", "off"),
        ("paced 10/s", "gzip1"),
    ] {
        let sel: Vec<&Block> = blocks.iter().filter(|b| b.pace == pace && b.leg == leg).collect();
        if sel.is_empty() {
            continue;
        }
        let each: Vec<String> = sel
            .iter()
            .map(|b| format!("{}", pct(&b.rtts, 0.95)))
            .collect();
        let frames: Vec<usize> = sel.iter().map(|b| b.frames).collect();
        println!(
            "  {:>11} {:>5}  p50 {:>5}  p95 {:>5}  p99 {:>5}  max {:>6}   [{}]  A frames per block {frames:?}",
            pace,
            leg,
            median(&sel.iter().map(|b| pct(&b.rtts, 0.50)).collect::<Vec<_>>()),
            median(&sel.iter().map(|b| pct(&b.rtts, 0.95)).collect::<Vec<_>>()),
            median(&sel.iter().map(|b| pct(&b.rtts, 0.99)).collect::<Vec<_>>()),
            median(&sel.iter().map(|b| pct(&b.rtts, 1.0)).collect::<Vec<_>>()),
            each.join(" "),
        );
    }
}

/// Every core, as production (`#[tokio::main]`).
#[tokio::test(flavor = "multi_thread")]
#[ignore]
async fn compress_cross_connection_delay_all_cores() {
    run("all cores").await;
}

/// Two workers: a small host, where one blocked worker is half the runtime.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
#[ignore]
async fn compress_cross_connection_delay_two_workers() {
    run("2 workers").await;
}
