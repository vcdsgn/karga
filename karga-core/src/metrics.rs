//! Lock-free process counters and gauges (AUDIT F8).
//!
//! Everything is an atomic; `snapshot()` is a point-in-time view surfaced in
//! `/health`. No Prometheus endpoint yet — add a text-format route when a
//! scraper actually exists.

use std::sync::atomic::{AtomicI64, AtomicU64, Ordering};

/// All counters + the active-connection gauge.
#[derive(Debug, Default)]
pub struct Metrics {
    pub handshakes_accepted: AtomicU64,
    pub handshakes_rejected: AtomicU64,
    pub challenges_issued: AtomicU64,
    pub nonce_cap_rejections: AtomicU64,
    pub rate_limited_challenge: AtomicU64,
    pub rate_limited_ws: AtomicU64,
    pub rate_limited_pair: AtomicU64,
    pub pair_accepted: AtomicU64,
    pub pair_rejected: AtomicU64,
    pub upstream_connect_failures: AtomicU64,
    pub connections_total: AtomicU64,
    pub connections_active: AtomicI64,
    /// client → upstream (forwarded frames/payload bytes)
    pub frames_up: AtomicU64,
    pub bytes_up: AtomicU64,
    /// upstream → client (forwarded frames/payload bytes)
    pub frames_down: AtomicU64,
    pub bytes_down: AtomicU64,
    /// media claims admitted (M1) and streams served.
    pub media_claims: AtomicU64,
    pub media_claim_rejections: AtomicU64,
    pub media_streams: AtomicU64,
    /// M2: media-flavoured challenges issued / refused, media-request
    /// bucket rejections, and stream-slot refusals (per-device cap).
    pub media_challenges_issued: AtomicU64,
    pub media_nonce_cap_rejections: AtomicU64,
    pub rate_limited_media_challenge: AtomicU64,
    pub rate_limited_media_request: AtomicU64,
    pub media_streams_refused: AtomicU64,
    /// N12 push-wake (contract §8): sends, gates and failures, plus the
    /// observer/sweep telemetry.
    pub push_sent: AtomicU64,
    pub push_debounced_suppressed: AtomicU64,
    pub push_capped: AtomicU64,
    pub push_failed_auth: AtomicU64,
    pub push_unregistered: AtomicU64,
    pub push_failed_payload: AtomicU64,
    pub push_failed_upstream: AtomicU64,
    pub push_auth_refresh: AtomicU64,
    pub push_registers: AtomicU64,
    pub push_unregisters: AtomicU64,
    pub push_challenge_issued: AtomicU64,
    pub push_nonce_cap_rejections: AtomicU64,
    pub rate_limited_push_challenge: AtomicU64,
    pub rate_limited_push_register: AtomicU64,
    pub observer_frames: AtomicU64,
    pub sweep_growth_pushes: AtomicU64,
    pub observer_reconnects: AtomicU64,
}

fn bump(f: &AtomicU64) {
    f.fetch_add(1, Ordering::Relaxed);
}

impl Metrics {
    pub fn handshakes_accepted(&self) {
        bump(&self.handshakes_accepted);
    }
    pub fn handshakes_rejected(&self) {
        bump(&self.handshakes_rejected);
    }
    pub fn challenges_issued(&self) {
        bump(&self.challenges_issued);
    }
    pub fn nonce_cap_rejection(&self) {
        bump(&self.nonce_cap_rejections);
    }
    pub fn rate_limited_challenge(&self) {
        bump(&self.rate_limited_challenge);
    }
    pub fn rate_limited_ws(&self) {
        bump(&self.rate_limited_ws);
    }
    pub fn rate_limited_pair(&self) {
        bump(&self.rate_limited_pair);
    }
    pub fn pair_accepted(&self) {
        bump(&self.pair_accepted);
    }
    pub fn pair_rejected(&self) {
        bump(&self.pair_rejected);
    }
    pub fn upstream_connect_failure(&self) {
        bump(&self.upstream_connect_failures);
    }
    /// Monotonic connection id (doubles as the `connections_total` counter).
    pub fn next_conn_id(&self) -> u64 {
        self.connections_total.fetch_add(1, Ordering::Relaxed) + 1
    }
    pub fn conn_opened(&self) {
        self.connections_active.fetch_add(1, Ordering::Relaxed);
    }
    pub fn conn_closed(&self) {
        self.connections_active.fetch_sub(1, Ordering::Relaxed);
    }
    /// Sessions live right now. The shutdown drain watches it: zero means
    /// every accepted session has finished (runtime.rs).
    pub fn connections_active(&self) -> i64 {
        self.connections_active.load(Ordering::Relaxed)
    }
    pub fn add_up(&self, frames: u64, bytes: u64) {
        self.frames_up.fetch_add(frames, Ordering::Relaxed);
        self.bytes_up.fetch_add(bytes, Ordering::Relaxed);
    }
    pub fn add_down(&self, frames: u64, bytes: u64) {
        self.frames_down.fetch_add(frames, Ordering::Relaxed);
        self.bytes_down.fetch_add(bytes, Ordering::Relaxed);
    }

    pub fn snapshot(&self) -> Snapshot {
        let load = |f: &AtomicU64| f.load(Ordering::Relaxed);
        Snapshot {
            handshakes_accepted: load(&self.handshakes_accepted),
            handshakes_rejected: load(&self.handshakes_rejected),
            challenges_issued: load(&self.challenges_issued),
            nonce_cap_rejections: load(&self.nonce_cap_rejections),
            rate_limited_challenge: load(&self.rate_limited_challenge),
            rate_limited_ws: load(&self.rate_limited_ws),
            rate_limited_pair: load(&self.rate_limited_pair),
            pair_accepted: load(&self.pair_accepted),
            pair_rejected: load(&self.pair_rejected),
            upstream_connect_failures: load(&self.upstream_connect_failures),
            connections_total: load(&self.connections_total),
            connections_active: self.connections_active.load(Ordering::Relaxed),
            frames_up: load(&self.frames_up),
            bytes_up: load(&self.bytes_up),
            frames_down: load(&self.frames_down),
            bytes_down: load(&self.bytes_down),
            media_claims: load(&self.media_claims),
            media_claim_rejections: load(&self.media_claim_rejections),
            media_streams: load(&self.media_streams),
            media_challenges_issued: load(&self.media_challenges_issued),
            media_nonce_cap_rejections: load(&self.media_nonce_cap_rejections),
            rate_limited_media_challenge: load(&self.rate_limited_media_challenge),
            rate_limited_media_request: load(&self.rate_limited_media_request),
            media_streams_refused: load(&self.media_streams_refused),
            push_sent: load(&self.push_sent),
            push_debounced_suppressed: load(&self.push_debounced_suppressed),
            push_capped: load(&self.push_capped),
            push_failed_auth: load(&self.push_failed_auth),
            push_unregistered: load(&self.push_unregistered),
            push_failed_payload: load(&self.push_failed_payload),
            push_failed_upstream: load(&self.push_failed_upstream),
            push_auth_refresh: load(&self.push_auth_refresh),
            push_registers: load(&self.push_registers),
            push_unregisters: load(&self.push_unregisters),
            push_challenge_issued: load(&self.push_challenge_issued),
            push_nonce_cap_rejections: load(&self.push_nonce_cap_rejections),
            rate_limited_push_challenge: load(&self.rate_limited_push_challenge),
            rate_limited_push_register: load(&self.rate_limited_push_register),
            observer_frames: load(&self.observer_frames),
            sweep_growth_pushes: load(&self.sweep_growth_pushes),
            observer_reconnects: load(&self.observer_reconnects),
        }
    }

    pub fn media_claim(&self) {
        bump(&self.media_claims);
    }
    pub fn media_claim_rejection(&self) {
        bump(&self.media_claim_rejections);
    }
    pub fn media_stream(&self) {
        bump(&self.media_streams);
    }
    pub fn media_challenge_issued(&self) {
        bump(&self.media_challenges_issued);
    }
    pub fn media_nonce_cap_rejection(&self) {
        bump(&self.media_nonce_cap_rejections);
    }
    pub fn rate_limited_media_challenge(&self) {
        bump(&self.rate_limited_media_challenge);
    }
    pub fn rate_limited_media_request(&self) {
        bump(&self.rate_limited_media_request);
    }
    pub fn media_stream_refused(&self) {
        bump(&self.media_streams_refused);
    }

    // N12 push-wake counters (contract §8).
    pub fn push_sent(&self) {
        bump(&self.push_sent);
    }
    pub fn push_debounced_suppressed(&self) {
        bump(&self.push_debounced_suppressed);
    }
    pub fn push_capped(&self) {
        bump(&self.push_capped);
    }
    pub fn push_failed_auth(&self) {
        bump(&self.push_failed_auth);
    }
    pub fn push_unregistered(&self) {
        bump(&self.push_unregistered);
    }
    pub fn push_failed_payload(&self) {
        bump(&self.push_failed_payload);
    }
    pub fn push_failed_upstream(&self) {
        bump(&self.push_failed_upstream);
    }
    pub fn push_auth_refresh(&self) {
        bump(&self.push_auth_refresh);
    }
    pub fn push_registers(&self) {
        bump(&self.push_registers);
    }
    pub fn push_unregisters(&self) {
        bump(&self.push_unregisters);
    }
    pub fn push_challenge_issued(&self) {
        bump(&self.push_challenge_issued);
    }
    pub fn push_nonce_cap_rejection(&self) {
        bump(&self.push_nonce_cap_rejections);
    }
    pub fn rate_limited_push_challenge(&self) {
        bump(&self.rate_limited_push_challenge);
    }
    pub fn rate_limited_push_register(&self) {
        bump(&self.rate_limited_push_register);
    }
    pub fn observer_frame(&self) {
        bump(&self.observer_frames);
    }
    pub fn sweep_growth_push(&self) {
        bump(&self.sweep_growth_pushes);
    }
    pub fn observer_reconnect(&self) {
        bump(&self.observer_reconnects);
    }
}

/// Point-in-time view, serialized into `/health` (AUDIT F8).
#[derive(Debug, PartialEq, serde::Serialize)]
pub struct Snapshot {
    pub handshakes_accepted: u64,
    pub handshakes_rejected: u64,
    pub challenges_issued: u64,
    pub nonce_cap_rejections: u64,
    pub rate_limited_challenge: u64,
    pub rate_limited_ws: u64,
    pub rate_limited_pair: u64,
    pub pair_accepted: u64,
    pub pair_rejected: u64,
    pub upstream_connect_failures: u64,
    pub connections_total: u64,
    pub connections_active: i64,
    pub frames_up: u64,
    pub bytes_up: u64,
    pub frames_down: u64,
    pub bytes_down: u64,
    pub media_claims: u64,
    pub media_claim_rejections: u64,
    pub media_streams: u64,
    pub media_challenges_issued: u64,
    pub media_nonce_cap_rejections: u64,
    pub rate_limited_media_challenge: u64,
    pub rate_limited_media_request: u64,
    pub media_streams_refused: u64,
    pub push_sent: u64,
    pub push_debounced_suppressed: u64,
    pub push_capped: u64,
    pub push_failed_auth: u64,
    pub push_unregistered: u64,
    pub push_failed_payload: u64,
    pub push_failed_upstream: u64,
    pub push_auth_refresh: u64,
    pub push_registers: u64,
    pub push_unregisters: u64,
    pub push_challenge_issued: u64,
    pub push_nonce_cap_rejections: u64,
    pub rate_limited_push_challenge: u64,
    pub rate_limited_push_register: u64,
    pub observer_frames: u64,
    pub sweep_growth_pushes: u64,
    pub observer_reconnects: u64,
}

/// FNV-1a 64-bit fingerprint as 16 hex chars — log correlation only,
/// not a security hash. Lets logs cite a device without storing the key.
pub fn fingerprint(bytes: &[u8]) -> String {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for &b in bytes {
        h ^= u64::from(b);
        h = h.wrapping_mul(0x0000_0100_0000_01b3);
    }
    format!("{h:016x}")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fingerprint_known_vectors() {
        // FNV-1a 64 reference values.
        assert_eq!(fingerprint(b""), "cbf29ce484222325");
        assert_eq!(fingerprint(b"a"), "af63dc4c8601ec8c");
        assert_eq!(fingerprint(b"foobar").len(), 16);
        assert_ne!(fingerprint(b"foo"), fingerprint(b"bar"));
    }

    #[test]
    fn counters_and_gauge() {
        let m = Metrics::default();
        assert_eq!(m.next_conn_id(), 1);
        assert_eq!(m.next_conn_id(), 2);
        m.handshakes_accepted();
        m.handshakes_rejected();
        m.challenges_issued();
        m.nonce_cap_rejection();
        m.rate_limited_challenge();
        m.rate_limited_ws();
        m.upstream_connect_failure();
        m.conn_opened();
        m.conn_opened();
        m.add_up(3, 100);
        m.add_down(5, 200);

        let s = m.snapshot();
        assert_eq!(s.connections_total, 2);
        assert_eq!(s.connections_active, 2);
        assert_eq!(s.handshakes_accepted, 1);
        assert_eq!(s.frames_up, 3);
        assert_eq!(s.bytes_up, 100);
        assert_eq!(s.frames_down, 5);
        assert_eq!(s.bytes_down, 200);

        m.conn_closed();
        assert_eq!(m.snapshot().connections_active, 1);
    }

    #[test]
    fn snapshot_serializes_all_fields() {
        let v = serde_json::to_value(Metrics::default().snapshot()).unwrap();
        for key in [
            "handshakes_accepted",
            "handshakes_rejected",
            "challenges_issued",
            "nonce_cap_rejections",
            "rate_limited_challenge",
            "rate_limited_ws",
            "rate_limited_pair",
            "pair_accepted",
            "pair_rejected",
            "upstream_connect_failures",
            "connections_total",
            "connections_active",
            "frames_up",
            "bytes_up",
            "frames_down",
            "bytes_down",
            "media_claims",
            "media_claim_rejections",
            "media_streams",
            "media_challenges_issued",
            "media_nonce_cap_rejections",
            "rate_limited_media_challenge",
            "rate_limited_media_request",
            "media_streams_refused",
            "push_sent",
            "push_debounced_suppressed",
            "push_capped",
            "push_failed_auth",
            "push_unregistered",
            "push_failed_payload",
            "push_failed_upstream",
            "push_auth_refresh",
            "push_registers",
            "push_unregisters",
            "push_challenge_issued",
            "push_nonce_cap_rejections",
            "rate_limited_push_challenge",
            "rate_limited_push_register",
            "observer_frames",
            "sweep_growth_pushes",
            "observer_reconnects",
        ] {
            assert!(v.get(key).is_some(), "missing {key} in /health metrics");
        }
    }
}
