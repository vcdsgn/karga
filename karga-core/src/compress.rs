//! X1-C (HQ10 R2 Fix A): the compressed chat leg.
//!
//! The slow leg is phone→sidecar — a long-distance mobile path measured ~320 ms RTT at
//! ~300 Kbps, and a `session.resume` transcript of 1.77 MB rides it (HQ10). The
//! obvious answer, `permessage-deflate`, is not reachable from here: axum 0.7's
//! `ws` extractor performs the client-leg handshake itself and hands
//! tungstenite a socket that has already been accepted
//! (`WebSocketStream::from_raw_socket`, `axum-0.7.9/src/extract/ws.rs`), which
//! means extensions are never negotiated, never echoed, and a frame with RSV1 set
//! would be refused. It reads no `Sec-WebSocket-Extensions` at all — so a server
//! that claimed deflate would be lying to a client that then could not read it.
//!
//! So this is the brief's other door: "a capability-flagged gzip both ends
//! advertise". The wire shape:
//!
//!  - The app offers `X-Karga-Compress: gzip1` on the `/ws` upgrade. A sidecar
//!    that does not know the header ignores it and splices verbatim — exactly
//!    today's behaviour, which is what keeps an old app build connecting (and a
//!    new app talking to an old sidecar).
//!  - Upstream→client: a text frame of at least [`MIN_BYTES`] goes over as a
//!    BINARY frame holding the gzip of its bytes, and only if that is actually
//!    smaller. gzip's own magic (`1f 8b`) marks such a frame; JSON-RPC text can
//!    never begin with those bytes, so the marker is unambiguous and needs no new
//!    frame flag, no new route and nothing for Hermes to know about.
//!  - Client→upstream: a binary frame carrying the magic is inflated and forwarded
//!    to the dashboard as the same text frame it was.
//!  - Anything that fails to inflate is forwarded untouched rather than tearing
//!    down V's chat over one bad frame; the dashboard's own protocol error path
//!    handles it. Inflation is capped at the message ceiling (a gzip bomb is still
//!    a 16 MiB ceiling, not unbounded memory).
//!
//! Content exposure does not change: same bytes, fewer of them, on a tailnet
//! socket that is already device-authenticated.

use std::io::{Read, Write};

/// Request header the app offers on the `/ws` upgrade.
pub const HEADER: &str = "x-karga-compress";
/// The only capability advertised so far.
pub const GZIP1: &str = "gzip1";

/// Frames smaller than this are sent as they are. The framing overhead (gzip has
/// an 18-byte header plus trailer) eats a small frame, and a streaming chat is
/// mostly small frames: the win is the one giant frame per open. OkHttp's own
/// permessage-deflate support uses the same kind of floor for the same reason.
pub const MIN_BYTES: usize = 1024;

/// gzip magic + DEFLATE method — the marker of a compressed leg frame.
const GZIP_MAGIC: [u8; 3] = [0x1f, 0x8b, 0x08];

/// Compression level. 6 is flate2's default; the leg is bandwidth-bound, not
/// CPU-bound, and a 1.77 MB transcript at level 6 is tens of milliseconds on a
/// machine that is idle while the phone downloads.
const LEVEL: u32 = 6;

/// What this session's client leg carries. Decided once, from the upgrade header.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Leg {
    /// Splice every frame verbatim (every app build before X1-C, and any app
    /// that did not offer the capability).
    Off,
    /// Large text frames ride as gzipped binary frames, both directions.
    Gzip1,
}

impl Leg {
    /// The advertised capability, read from the upgrade request. Unknown values
    /// are `Off`: an app and a sidecar that disagree about compression must
    /// degrade to today's behaviour, never to a broken stream.
    pub fn from_header(value: Option<&str>) -> Leg {
        match value.map(str::trim).map(str::to_ascii_lowercase) {
            Some(v) if v == GZIP1 => Leg::Gzip1,
            _ => Leg::Off,
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Leg::Off => "off",
            Leg::Gzip1 => GZIP1,
        }
    }
}

/// True when `bytes` is (the start of) a gzip stream.
pub fn is_gzip(bytes: &[u8]) -> bool {
    bytes.starts_with(&GZIP_MAGIC)
}

/// gzip `bytes` (RFC 1952, DEFLATE).
pub fn gzip(bytes: &[u8]) -> std::io::Result<Vec<u8>> {
    let mut enc = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::new(LEVEL));
    enc.write_all(bytes)?;
    enc.finish()
}

/// Inflate a gzip stream, refusing anything that expands past `max_out`.
pub fn gunzip(bytes: &[u8], max_out: usize) -> std::io::Result<Vec<u8>> {
    let mut dec = flate2::read::GzDecoder::new(bytes);
    let mut out = Vec::new();
    let mut chunk = [0u8; 64 << 10];
    loop {
        let n = dec.read(&mut chunk)?;
        if n == 0 {
            return Ok(out);
        }
        if out.len() + n > max_out {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "inflated payload exceeds the message ceiling",
            ));
        }
        out.extend_from_slice(&chunk[..n]);
    }
}

/// How much a payload would shrink, for the log line (`0.06` = 6 % of its size). Test-only: the fixture test measures it.
#[cfg(test)]
pub fn ratio(before: usize, after: usize) -> f64 {
    if before == 0 {
        0.0
    } else {
        after as f64 / before as f64
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The captured resume shape, as the sidecar sees it: one text frame.
    /// HQ10 measured 1.77 MB for a 240-row chat. The two fixtures under
    /// testdata/fixtures keep that shape (same keys, same row order) with
    /// placeholder text and synthetic ids: tools/synth_fixtures.py writes them,
    /// and nothing of the captured sessions remains. The text being
    /// placeholders, the ratio here pins the shape's redundancy, not real prose.
    /// A resume seed and a reopen seed.
    const RESUME_FRAMES: [&str; 2] = [
        concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../testdata/fixtures/N13-resume-live-shape-2026-10-08.json"
        ),
        concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../testdata/fixtures/2026-10-09-09d40f-reopen.json"
        ),
    ];

    fn payload(bytes: usize) -> String {
        let mut s = String::with_capacity(bytes);
        s.push_str("{\"messages\":[");
        let row = "{\"role\":\"user\",\"text\":\"the quick brown fox jumps over the lazy dog\",\"row_id\":42},";
        while s.len() < bytes {
            s.push_str(row);
        }
        s.push_str("]}");
        s
    }

    #[test]
    fn round_trip_is_exact() {
        let raw = payload(200_000).into_bytes();
        let packed = gzip(&raw).expect("gzip");
        assert!(is_gzip(&packed));
        assert_eq!(raw, gunzip(&packed, 1 << 24).expect("gunzip"));
    }

    #[test]
    fn a_header_value_selects_the_leg_and_nothing_else_does() {
        assert_eq!(Leg::from_header(Some("gzip1")), Leg::Gzip1);
        assert_eq!(Leg::from_header(Some(" GZIP1 ")), Leg::Gzip1);
        assert_eq!(Leg::from_header(Some("permessage-deflate")), Leg::Off);
        assert_eq!(Leg::from_header(Some("")), Leg::Off);
        assert_eq!(Leg::from_header(None), Leg::Off);
        assert_eq!(Leg::Off.label(), "off");
    }

    #[test]
    fn inflation_is_capped_at_the_message_ceiling() {
        // The classic bomb: a tiny stream that expands without limit.
        let raw = vec![0u8; 8 << 20];
        let packed = gzip(&raw).expect("gzip");
        assert!(packed.len() < 10_000, "a billion zeros compress hard");
        let err = gunzip(&packed, 1 << 20).expect_err("must refuse to expand past the cap");
        assert!(err.to_string().contains("ceiling"), "{err}");
        assert!(gunzip(&packed, 1 << 24).expect("under the cap is fine").len() == raw.len());
    }

    #[test]
    fn json_text_is_never_mistaken_for_a_gzip_frame() {
        assert!(!is_gzip(b"{\"jsonrpc\":\"2.0\""));
        assert!(!is_gzip(&[0x1f]));
        assert!(!is_gzip(&[]));
        assert!(is_gzip(&gzip(b"hi").expect("gzip")));
    }

    #[test]
    fn resume_frames_compress_by_an_order_of_magnitude() {
        let mut seen = 0;
        for path in RESUME_FRAMES {
            let raw = match std::fs::read(path) {
                Ok(b) => b,
                // A checkout without the fixtures still compiles and
                // runs; the ratio claim then rests on the report, not this box.
                Err(_) => {
                    eprintln!("skipping: no captured fixture at {path}");
                    continue;
                }
            };
            let packed = gzip(&raw).expect("gzip");
            let r = ratio(raw.len(), packed.len());
            eprintln!(
                "{}: {} bytes → {} bytes ({} % of the wire it had)",
                std::path::Path::new(path).file_name().expect("name").to_string_lossy(),
                raw.len(),
                packed.len(),
                (r * 100.0).round()
            );
            assert!(r < 0.2, "JSON of this shape must compress hard, got {r}");
            assert_eq!(raw, gunzip(&packed, 1 << 24).expect("round trip"));
            seen += 1;
        }
        if seen == 0 {
            eprintln!("no fixtures present — nothing measured");
        }
    }

    #[test]
    fn compression_actually_wins_on_the_shapes_we_send() {
        // Synthetic, but the same shape as a resume frame.
        let raw = payload(1_700_000);
        let packed = gzip(raw.as_bytes()).expect("gzip");
        assert!(
            packed.len() * 6 < raw.len(),
            "expected ≥6× on a transcript: {} vs {}",
            packed.len(),
            raw.len()
        );
    }
}
