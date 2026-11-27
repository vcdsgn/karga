//! Per-key token buckets, hand-rolled (AUDIT F4) — no external crates.
//!
//! Integer math under one mutex; plenty fast for a tailnet-facing bridge.
//! Refill granularity is one second (see [`Limiter::new`]); buckets that
//! must refill slower than one token per second (N12 push-wake: register
//! 1/10 s, per-device 1/60 s) use [`Limiter::new_slow`] with nanosecond
//! math. Bounded memory: entries unused for `STALE_AFTER` are pruned on
//! every check, and at most `MAX_TRACKED_KEYS` distinct keys are tracked
//! (newcomers are denied while the table is full). Keyed by IP for the
//! public routes (`IpLimiter`), by device id for the media claim route
//! (`DeviceLimiter`) — same math, different key space.

use std::collections::HashMap;
use std::hash::Hash;
use std::sync::Mutex;
use std::time::{Duration, Instant};

pub const STALE_AFTER: Duration = Duration::from_secs(300);
pub const MAX_TRACKED_KEYS: usize = 4096;

#[derive(Debug)]
struct Bucket {
    tokens: u32,
    last: Instant,
}

#[derive(Debug)]
pub struct Limiter<K> {
    inner: Mutex<HashMap<K, Bucket>>,
    capacity: u32,
    refill_per_sec: u32,
    /// Nanoseconds between single-token refills for `new_slow` buckets —
    /// `None` keeps the original whole-second refill math untouched (the
    /// media buckets' timing must not shift under N12).
    refill_ns: Option<u128>,
}

/// Per-IP bucket (challenge/ws/pair) — the original AUDIT F4 limiter.
pub type IpLimiter = Limiter<std::net::IpAddr>;
/// Per-device bucket (media claims, push register) — keyed by the verified
/// device id.
pub type DeviceLimiter = Limiter<String>;

impl<K: Eq + Hash + Clone> Limiter<K> {
    pub fn new(capacity: u32, refill_per_sec: u32) -> Self {
        Self {
            inner: Mutex::new(HashMap::new()),
            capacity,
            refill_per_sec,
            refill_ns: None,
        }
    }

    /// A bucket that refills one token per `refill_every` — expressible
    /// below one token per second, unlike [`new`] (N12, push-wake contract
    /// §2.2: per-IP register 1/10 s, per-device 1/60 s). Panics on a
    /// sub-second interval (that is `new`'s domain).
    pub fn new_slow(capacity: u32, refill_every: Duration) -> Self {
        assert!(refill_every >= Duration::from_secs(1), "sub-second refill belongs to new()");
        Self {
            inner: Mutex::new(HashMap::new()),
            capacity,
            refill_per_sec: 0,
            refill_ns: Some(refill_every.as_nanos()),
        }
    }

    /// Allow one request from `key`?
    pub fn check(&self, key: K) -> bool {
        self.check_at(key, Instant::now())
    }

    fn check_at(&self, key: K, now: Instant) -> bool {
        let mut g = self.inner.lock().expect("rate limiter lock");
        // Prune entries idle long enough to have fully refilled.
        g.retain(|_, b| now.saturating_duration_since(b.last) < STALE_AFTER);
        let (capacity, refill) = (self.capacity, self.refill_per_sec);
        let entry = match g.get_mut(&key) {
            Some(b) => b,
            None => {
                if g.len() >= MAX_TRACKED_KEYS {
                    return false; // table full: memory bound wins
                }
                g.entry(key).or_insert(Bucket {
                    tokens: capacity,
                    last: now,
                })
            }
        };
        if let Some(refill_ns) = self.refill_ns {
            // Sub-second-granularity refill: elapsed nanoseconds convert to
            // whole tokens; the remainder stays credit in `last` so partial
            // intervals accumulate across checks instead of resetting.
            let elapsed_ns = now.saturating_duration_since(entry.last).as_nanos();
            if elapsed_ns >= refill_ns {
                let gained = (elapsed_ns / refill_ns) as u32;
                entry.tokens = entry.tokens.saturating_add(gained).min(capacity);
                entry.last += Duration::from_nanos((elapsed_ns / refill_ns * refill_ns) as u64);
            }
        } else {
            let elapsed = now.saturating_duration_since(entry.last).as_secs() as u32;
            if elapsed > 0 {
                entry.tokens = entry
                    .tokens
                    .saturating_add(elapsed.saturating_mul(refill))
                    .min(capacity);
                entry.last = now;
            }
        }
        if entry.tokens > 0 {
            entry.tokens -= 1;
            true
        } else {
            false
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

    fn v4(n: u8) -> IpAddr {
        IpAddr::V4(Ipv4Addr::new(100, 64, 0, n))
    }

    #[test]
    fn burst_capacity_then_deny() {
        let l = IpLimiter::new(3, 1);
        let ip = v4(1);
        let t0 = Instant::now();
        for _ in 0..3 {
            assert!(l.check_at(ip, t0), "within burst");
        }
        assert!(!l.check_at(ip, t0), "burst exhausted");
    }

    #[test]
    fn refill_over_time() {
        let l = IpLimiter::new(2, 1);
        let ip = v4(2);
        let t0 = Instant::now();
        assert!(l.check_at(ip, t0));
        assert!(l.check_at(ip, t0));
        assert!(!l.check_at(ip, t0));
        // 3 seconds later: 3 tokens refilled, capped at capacity 2.
        let t3 = t0 + Duration::from_secs(3);
        assert!(l.check_at(ip, t3));
        assert!(l.check_at(ip, t3));
        assert!(!l.check_at(ip, t3));
        // Sub-second calls don't refill.
        let t3_5 = t3 + Duration::from_millis(500);
        assert!(!l.check_at(ip, t3_5));
    }

    #[test]
    fn ips_are_isolated() {
        let l = IpLimiter::new(1, 1);
        let t0 = Instant::now();
        let a = v4(10);
        let b = IpAddr::V6(Ipv6Addr::LOCALHOST);
        assert!(l.check_at(a, t0));
        assert!(!l.check_at(a, t0));
        assert!(l.check_at(b, t0), "different ip has its own bucket");
    }

    #[test]
    fn stale_entries_are_pruned() {
        let l = IpLimiter::new(10, 1);
        let old = v4(20);
        let t0 = Instant::now();
        assert!(l.check_at(old, t0));
        // A different IP checking 10 minutes later evicts the idle entry.
        let t600 = t0 + Duration::from_secs(600);
        assert!(l.check_at(v4(21), t600));
        let g = l.inner.lock().expect("lock in test");
        assert_eq!(g.len(), 1, "stale entry pruned");
        assert!(g.contains_key(&v4(21)));
    }

    #[test]
    fn tracked_key_cap() {
        let l = IpLimiter::new(10, 1);
        let t0 = Instant::now();
        for n in 0..MAX_TRACKED_KEYS {
            let ip = IpAddr::V4(Ipv4Addr::new(10, 0, (n >> 8) as u8, (n & 0xff) as u8));
            assert!(l.check_at(ip, t0), "filling table at {ip}");
        }
        assert!(
            !l.check_at(IpAddr::V4(Ipv4Addr::new(11, 0, 0, 1)), t0),
            "table full: newcomer denied"
        );
        // Existing entries still pass.
        assert!(l.check_at(IpAddr::V4(Ipv4Addr::new(10, 0, 0, 0)), t0));
    }

    #[test]
    fn device_limiter_buckets_by_key_string() {
        // The media claim limiter keys on the verified device id: two devices
        // never share a bucket, and the bucket drains per device.
        let l = DeviceLimiter::new(2, 1);
        let t0 = Instant::now();
        assert!(l.check_at("phone".into(), t0));
        assert!(l.check_at("phone".into(), t0));
        assert!(!l.check_at("phone".into(), t0), "phone burst drained");
        assert!(l.check_at("tablet".into(), t0), "other device unaffected");
        let t2 = t0 + Duration::from_secs(2);
        assert!(l.check_at("phone".into(), t2), "refilled");
    }

    #[test]
    fn slow_buckets_refill_fractionally_and_keep_remainder() {
        // N12 (push-wake contract §2.2): burst 5, one token per 10 s. A
        // sub-interval elapse must NOT refill, a full interval must, and
        // two half-intervals across checks must add up to one token.
        let l = IpLimiter::new_slow(5, Duration::from_secs(10));
        let ip = v4(30);
        let t0 = Instant::now();
        for _ in 0..5 {
            assert!(l.check_at(ip, t0), "burst");
        }
        assert!(!l.check_at(ip, t0), "drained");
        // 9 s later: still nothing.
        let t9 = t0 + Duration::from_secs(9);
        assert!(!l.check_at(ip, t9), "no refill before the full interval");
        // 1 more second: one token.
        let t10 = t0 + Duration::from_secs(10);
        assert!(l.check_at(ip, t10), "refill after a full interval");
        assert!(!l.check_at(ip, t10), "only one token per interval");

        // Remainder credit: drain again, then two checks 5 s apart — the
        // second must see the accumulated 10 s as one token.
        let l2 = IpLimiter::new_slow(1, Duration::from_secs(10));
        let t0 = Instant::now();
        assert!(l2.check_at(ip, t0));
        assert!(!l2.check_at(ip, t0));
        let t5 = t0 + Duration::from_secs(5);
        assert!(!l2.check_at(ip, t5), "half an interval is not a token");
        let t10 = t0 + Duration::from_secs(10);
        assert!(l2.check_at(ip, t10), "two half-intervals accumulated");
    }

    #[test]
    fn slow_bucket_per_device_60s() {
        // The register per-device bucket: burst 2, refill 1/60 s.
        let l = DeviceLimiter::new_slow(2, Duration::from_secs(60));
        let t0 = Instant::now();
        assert!(l.check_at("phone".into(), t0));
        assert!(l.check_at("phone".into(), t0));
        assert!(!l.check_at("phone".into(), t0));
        assert!(!l.check_at("phone".into(), t0 + Duration::from_secs(59)));
        assert!(l.check_at("phone".into(), t0 + Duration::from_secs(60)));
    }
}
