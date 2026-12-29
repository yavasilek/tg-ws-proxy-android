//! Local, per-network hints. Only IDs from the current relay list can be
//! promoted. A hint never enables a transport or changes the TLS policy.
use parking_lot::Mutex;
use sha2::{Digest, Sha256};
use std::collections::{HashMap, VecDeque};
use std::path::PathBuf;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

static NEXT_FILE: Mutex<Option<PathBuf>> = Mutex::new(None);

pub(crate) fn select_file(path: String) {
    *NEXT_FILE.lock() = (!path.is_empty()).then(|| PathBuf::from(path));
}

const KEEP: u64 = 14 * 86_400;
const PAUSE: u64 = 30 * 60;
const FAILURE_MEMORY: Duration = Duration::from_secs(600);

fn epoch() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

#[derive(Clone, Copy, Hash, PartialEq, Eq)]
pub(crate) enum Way {
    Tls,
    Plain,
    H2,
}
impl Way {
    pub(crate) fn ws(tls: bool) -> Self {
        if tls {
            Self::Tls
        } else {
            Self::Plain
        }
    }
    fn key(self, dc: i32) -> String {
        format!("{}-{}", self as u8, dc)
    }
}

fn relay_id(name: &str) -> String {
    hex::encode(&Sha256::digest(name.as_bytes())[..12])
}

#[derive(Default, serde::Serialize, serde::Deserialize)]
struct Saved {
    best: HashMap<String, (String, u64)>,
    retry_h2: u64,
}

#[derive(Default)]
struct Timing {
    ms: Option<u64>,
    failure: Option<Instant>,
}

#[derive(Default)]
struct History {
    saved: Saved,
    timings: HashMap<(Way, String), Timing>,
    failures: VecDeque<Instant>,
    dirty: bool,
    last_flush: Option<Instant>,
}

#[derive(Default)]
pub(crate) struct Routes {
    path: Option<PathBuf>,
    state: Mutex<History>,
}

impl Routes {
    pub(crate) fn load() -> Self {
        Self::from_path(NEXT_FILE.lock().clone())
    }

    fn from_path(path: Option<PathBuf>) -> Self {
        let mut saved: Saved = path
            .as_ref()
            .filter(|p| p.metadata().is_ok_and(|m| m.len() <= 8192))
            .and_then(|p| std::fs::read(p).ok())
            .and_then(|bytes| serde_json::from_slice(&bytes).ok())
            .unwrap_or_default();
        let now = epoch();
        saved
            .best
            .retain(|_, (id, when)| id.len() == 24 && *when <= now && now - *when < KEEP);
        if saved.retry_h2.saturating_sub(now) > PAUSE {
            saved.retry_h2 = 0;
        }
        Self {
            path,
            state: Mutex::new(History {
                saved,
                ..History::default()
            }),
        }
    }

    // Piggyback on Android's existing IO stats call, network change and stop.
    // A steady route generates no writes, even with many media streams.
    pub(crate) fn flush(&self, force: bool) {
        let Some(path) = &self.path else { return };
        let mut state = self.state.lock();
        if !state.dirty
            || (!force
                && state
                    .last_flush
                    .is_some_and(|at| at.elapsed() < Duration::from_secs(300)))
        {
            return;
        }
        state.last_flush = Some(Instant::now());
        let Ok(bytes) = serde_json::to_vec(&state.saved) else {
            return;
        };
        let temp = path.with_extension("tmp");
        if std::fs::write(&temp, bytes)
            .and_then(|_| std::fs::rename(temp, path))
            .is_ok()
        {
            state.dirty = false;
        }
    }

    pub(crate) fn opened(&self, way: Way, name: &str, elapsed: Duration) {
        let mut state = self.state.lock();
        let timing = state.timings.entry((way, name.to_owned())).or_default();
        let ms = elapsed.as_millis().min(60_000) as u64;
        timing.ms = Some(timing.ms.map_or(ms, |old| (old * 3 + ms) / 4));
        timing.failure = None;
    }

    pub(crate) fn failed(&self, way: Way, name: &str) {
        self.state
            .lock()
            .timings
            .entry((way, name.to_owned()))
            .or_default()
            .failure = Some(Instant::now());
    }

    /// Handshakes alone cannot establish that the far end delivers data.
    pub(crate) fn confirmed(&self, way: Way, dc: i32, name: &str) {
        let mut state = self.state.lock();
        let key = way.key(dc);
        let id = relay_id(name);
        let now = epoch();
        if !matches!(dc, 1..=5 | 203) {
            return;
        }
        if let Some((prev, at)) = state.saved.best.get(&key) {
            // Keep the faster working choice across simultaneous media transfers.
            if *prev == id && now.saturating_sub(*at) < 86400 {
                return;
            }
            if *prev != id && now.saturating_sub(*at) < KEEP {
                let current = state
                    .timings
                    .get(&(way, name.to_owned()))
                    .and_then(|v| v.ms);
                if state.timings.iter().any(|((w, base), t)| {
                    *w == way
                        && t.failure.is_none()
                        && t.ms.is_some()
                        && t.ms <= current
                        && relay_id(base) == *prev
                }) {
                    return;
                }
            }
        }
        state.saved.best.insert(key, (id, now));
        state.dirty = true;
    }

    pub(crate) fn order(&self, way: Way, dc: i32, domains: &mut [String], media: bool) {
        let state = self.state.lock();
        let remembered = state
            .saved
            .best
            .get(&way.key(dc))
            .filter(|(_, at)| epoch().saturating_sub(*at) < KEEP);
        // Keep rotating across fresh servers while the first media downloads
        // build a sample. Do not pin all parallel downloads to one warm domain.
        let samples = if media {
            state
                .timings
                .iter()
                .filter(|((w, _), entry)| {
                    *w == way && entry.ms.is_some() && entry.failure.is_none()
                })
                .take(3)
                .count()
        } else {
            0
        };
        let sampling = media && (1..3).contains(&samples);
        // Stable sort retains round-robin for media within the same latency band.
        domains.sort_by_cached_key(|name| {
            let record = state.timings.get(&(way, name.clone()));
            if record
                .and_then(|v| v.failure)
                .is_some_and(|at| at.elapsed() < FAILURE_MEMORY)
            {
                return (3, 0);
            }
            if sampling {
                return (0, 0);
            }
            if let Some(ms) = record.and_then(|v| v.ms) {
                return (0, if media { ms / 150 } else { ms });
            }
            if remembered.is_some_and(|(id, _)| relay_id(name) == *id) {
                return (1, 0);
            }
            (2, 0)
        });
    }

    pub(crate) fn h2_paused(&self) -> bool {
        let remaining = self.state.lock().saved.retry_h2.saturating_sub(epoch());
        (1..=PAUSE).contains(&remaining)
    }

    /// Count independent IO failures on established media requests, never
    /// cancelled tasks, quota responses, Telegram errors or a single burst.
    pub(crate) fn media_failure(&self, now: Instant) -> bool {
        let mut s = self.state.lock();
        let wall = epoch();
        if (1..=PAUSE).contains(&s.saved.retry_h2.saturating_sub(wall)) {
            return false;
        }
        s.failures
            .retain(|t| now.saturating_duration_since(*t) < Duration::from_secs(300));
        if s.failures
            .back()
            .is_some_and(|last| now.saturating_duration_since(*last) < Duration::from_secs(15))
        {
            return false;
        }
        s.failures.push_back(now);
        if s.failures.len() < 3 {
            return false;
        }
        s.failures.clear();
        s.saved.retry_h2 = wall + PAUSE;
        s.dirty = true;
        s.last_flush = None;
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn order(routes: &Routes, way: Way, dc: i32) -> Vec<String> {
        let mut items = vec!["cold".into(), "slow".into(), "fast".into()];
        routes.order(way, dc, &mut items, false);
        items
    }

    #[test]
    fn latency_and_failures_reorder_only_that_transport() {
        let r = Routes::default();
        r.opened(Way::Tls, "fast", Duration::from_millis(90));
        r.opened(Way::Tls, "slow", Duration::from_millis(500));
        assert_eq!(order(&r, Way::Tls, 2), ["fast", "slow", "cold"]);
        r.failed(Way::Tls, "fast");
        assert_eq!(order(&r, Way::Tls, 2), ["slow", "cold", "fast"]);
        assert_eq!(order(&r, Way::Plain, 2)[0], "cold");
        r.opened(Way::Tls, "fast", Duration::from_millis(100));
        assert_eq!(order(&r, Way::Tls, 2)[0], "fast");
        let mut pool = vec!["slow".to_owned(), "cold".to_owned()];
        r.order(Way::Tls, 2, &mut pool, false);
        assert_eq!(pool.len(), 2);
        assert!(!pool.contains(&"fast".to_owned()));
    }

    #[test]
    fn media_keeps_round_robin_for_similarly_fast_domains() {
        let r = Routes::default();
        r.opened(Way::Tls, "one", Duration::from_millis(40));
        r.opened(Way::Tls, "two", Duration::from_millis(90));
        let mut pool = vec!["two".to_owned(), "one".to_owned()];
        r.order(Way::Tls, 2, &mut pool, true);
        assert_eq!(pool[0], "two");
    }

    #[test]
    fn only_confirmed_routes_survive_return_to_the_same_network() {
        let dir = std::env::temp_dir().join(format!("tg-routes-{}", rand::random::<u64>()));
        std::fs::create_dir(&dir).unwrap();
        let path = dir.join("wifi.json");
        let wifi = Routes::from_path(Some(path.clone()));
        wifi.opened(Way::Tls, "fast", Duration::from_millis(100));
        wifi.flush(false);
        assert!(!path.exists());
        wifi.confirmed(Way::Tls, 2, "fast");
        wifi.flush(false);
        let bytes = std::fs::read_to_string(&path).unwrap();
        assert!(!bytes.contains("fast"));
        let restored = Routes::from_path(Some(path.clone()));
        assert_eq!(order(&restored, Way::Tls, 2)[0], "fast");
        assert_eq!(order(&restored, Way::Tls, 4)[0], "cold");
        assert_eq!(order(&restored, Way::H2, 2)[0], "cold");
        let mobile = Routes::from_path(Some(dir.join("mobile.json")));
        assert_eq!(order(&mobile, Way::Tls, 2)[0], "cold");
        restored.confirmed(Way::Tls, 2, "fast");
        assert!(!restored.state.lock().dirty);
        let mut saved: Saved = serde_json::from_str(&bytes).unwrap();
        saved.best.get_mut(&Way::Tls.key(2)).unwrap().1 = epoch() - KEEP;
        std::fs::write(&path, serde_json::to_vec(&saved).unwrap()).unwrap();
        assert_eq!(
            order(&Routes::from_path(Some(path.clone())), Way::Tls, 2)[0],
            "cold"
        );
        std::fs::write(&path, b"{").unwrap();
        assert_eq!(
            order(&Routes::from_path(Some(path.clone())), Way::Tls, 2)[0],
            "cold"
        );
        std::fs::remove_file(path).unwrap();
        std::fs::remove_dir(dir).unwrap();
    }

    #[tokio::test]
    async fn repeated_media_failure_bypasses_h2_pool_before_any_dial() {
        let cf = crate::cfproxy::CfPort80Fallback::new(false);
        let now = Instant::now();
        for i in 0..3 {
            cf.routes.media_failure(now + Duration::from_secs(i * 20));
        }
        let pool = crate::h2media::H2Pool::new(tokio_util::sync::CancellationToken::new());
        assert!(cf.routes.h2_paused());
        assert!(pool.open(2, "paused", &cf).await.is_none());
        assert!(cf.use_tls());
    }

    #[test]
    fn h2_single_burst_is_ignored_and_repeated_failures_pause_one_network() {
        let r = Routes::default();
        let t = Instant::now();
        for _ in 0..30 {
            assert!(!r.media_failure(t));
        }
        assert!(!r.media_failure(t + Duration::from_secs(500)));
        assert!(!r.media_failure(t + Duration::from_secs(515)));
        assert!(r.media_failure(t + Duration::from_secs(530)));
        assert!(r.h2_paused());
        assert!(!Routes::default().h2_paused());
        r.state.lock().saved.retry_h2 = epoch() - 1;
        assert!(!r.h2_paused());
    }
}
