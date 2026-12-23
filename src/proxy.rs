use crate::cfproxy::*;
use crate::config::*;
use crate::crypto::*;
use crate::faketls;
use crate::ws::*;
use crate::{ldebug, linfo, lwarn};
use byteorder::{ByteOrder, LittleEndian};
use rand::RngCore;
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Mutex;
use tokio::task::JoinSet;
use tokio_util::sync::CancellationToken;

// ---------------------------------------------------------------------------
// Fronting flag — proxy/pool.py::_WsPool.try_fronting_first (начинается true)
// ---------------------------------------------------------------------------

static TRY_FRONTING_FIRST: AtomicBool = AtomicBool::new(false);

#[derive(Default)]
struct TcpBackoff {
    failures: u32,
    retry_after: f64,
    connecting: bool,
}
static TCP_BACKOFF: once_cell::sync::Lazy<parking_lot::Mutex<HashMap<(String, u16), TcpBackoff>>> =
    once_cell::sync::Lazy::new(|| parking_lot::Mutex::new(HashMap::new()));
struct TcpAttempt {
    key: (String, u16),
    succeeded: bool,
}

#[derive(Debug, PartialEq, Eq)]
enum TcpSetupError {
    Unavailable,
    AlreadyConnecting,
    ClientGone,
}

impl TcpAttempt {
    fn begin(dst: &str, port: u16) -> Result<Self, TcpSetupError> {
        let key = (dst.to_string(), port);
        let mut states = TCP_BACKOFF.lock();
        let state = states.entry(key.clone()).or_default();
        if state.connecting {
            return Err(TcpSetupError::AlreadyConnecting);
        }
        if now_monotonic() < state.retry_after {
            return Err(TcpSetupError::Unavailable);
        }
        state.connecting = true;
        Ok(Self {
            key,
            succeeded: false,
        })
    }
    fn failed(&self) {
        let mut states = TCP_BACKOFF.lock();
        let state = states.entry(self.key.clone()).or_default();
        state.failures = state.failures.saturating_add(1);
        let delay = (30.0 * 2u32.pow((state.failures - 1).min(7)) as f64).min(3600.0);
        state.retry_after = now_monotonic() + delay;
    }
    fn success(mut self) {
        self.succeeded = true;
    }
}

impl Drop for TcpAttempt {
    fn drop(&mut self) {
        // Release the claim in one critical section. A successful attempt
        // must never clear the connecting flag of a later owner of this key.
        let mut states = TCP_BACKOFF.lock();
        if self.succeeded {
            states.remove(&self.key);
        } else if let Some(state) = states.get_mut(&self.key) {
            state.connecting = false;
        }
    }
}

pub fn ws_pool_fronting_first() -> bool {
    TRY_FRONTING_FIRST.load(Ordering::Relaxed)
}

pub fn set_ws_pool_fronting_first(v: bool) {
    TRY_FRONTING_FIRST.store(v, Ordering::Relaxed);
}

// ---------------------------------------------------------------------------
// Target resolution
// ---------------------------------------------------------------------------

pub fn resolve_configured_target(dc: i32, is_media: bool) -> Option<String> {
    let map = DC_OPT.read();
    if is_media {
        if let Some(t) = map.get(&(-dc)) {
            if !t.is_empty() {
                return Some(t.clone());
            }
        }
    }
    if let Some(t) = map.get(&dc) {
        if !t.is_empty() {
            return Some(t.clone());
        }
    }
    None
}

pub fn resolve_fallback_target(dc: i32, _is_media: bool, is_test: bool) -> String {
    if is_test {
        DC_TEST_IPS
            .get(&dc)
            .map(|s| s.to_string())
            .unwrap_or_default()
    } else {
        DC_DEFAULT_IPS
            .get(&dc)
            .map(|s| s.to_string())
            .unwrap_or_default()
    }
}

pub fn ws_domains(dc: i32, is_media: bool) -> Vec<String> {
    let mut effective_dc = dc;
    if let Some(o) = DC_OVERRIDES.get(&dc) {
        effective_dc = *o;
    }
    if is_media {
        vec![
            format!("kws{}-1.web.telegram.org", effective_dc),
            format!("kws{}.web.telegram.org", effective_dc),
        ]
    } else {
        vec![format!("kws{}.web.telegram.org", effective_dc)]
    }
}

pub fn ws_path_for(is_test: bool) -> &'static str {
    if is_test {
        WS_PATH_TEST
    } else {
        WS_PATH
    }
}

pub fn media_tag(is_media: bool) -> &'static str {
    if is_media {
        " media"
    } else {
        ""
    }
}

pub fn is_media_int(b: bool) -> i32 {
    if b {
        1
    } else {
        0
    }
}

// ---------------------------------------------------------------------------
// WsPool — порт proxy/pool.py::_WsPool
// refilling-backoff (1s..3600s), rotation протухших, fronting-first.
// ---------------------------------------------------------------------------

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
pub struct DcSlot {
    pub dc: i32,
    pub is_test: bool,
    pub is_media: i32,
}

pub struct PoolEntry {
    pub ws: RawWebSocket,
    pub created: f64, // monotonic, как time.monotonic() в оригинале
}

struct SlotState {
    queue: Mutex<VecDeque<PoolEntry>>,
    refilling: AtomicI32,
}

pub struct WsPool {
    slots: Mutex<HashMap<DcSlot, Arc<SlotState>>>,
    rotating: Mutex<HashSet<DcSlot>>,
    refill_failures: Mutex<HashMap<DcSlot, (u32, f64)>>,
    tasks: Mutex<JoinSet<()>>,
    cancel_token: CancellationToken,
}

impl WsPool {
    pub fn new(cancel_token: CancellationToken) -> WsPool {
        WsPool {
            slots: Mutex::new(HashMap::new()),
            rotating: Mutex::new(HashSet::new()),
            refill_failures: Mutex::new(HashMap::new()),
            tasks: Mutex::new(JoinSet::new()),
            cancel_token,
        }
    }

    async fn get_slot(&self, slot: DcSlot) -> Arc<SlotState> {
        let mut map = self.slots.lock().await;
        map.entry(slot)
            .or_insert_with(|| {
                Arc::new(SlotState {
                    queue: Mutex::new(VecDeque::with_capacity(16)),
                    refilling: AtomicI32::new(0),
                })
            })
            .clone()
    }

    pub async fn get(
        self: &Arc<Self>,
        dc: i32,
        is_media: bool,
        is_test: bool,
        target_ip: String,
        domains: Vec<String>,
    ) -> Option<RawWebSocket> {
        if POOL_SIZE.load(Ordering::Relaxed) <= 0 || self.cancel_token.is_cancelled() {
            return None;
        }
        let slot = DcSlot {
            dc,
            is_test,
            is_media: is_media_int(is_media),
        };
        let state = self.get_slot(slot).await;
        let now = now_monotonic();

        let mut ws: Option<RawWebSocket> = None;
        {
            let mut q = state.queue.lock().await;
            while let Some(entry) = q.pop_front() {
                let age = now - entry.created;
                if age > WS_POOL_REUSE_MAX_AGE || entry.ws.is_closed() {
                    continue;
                }
                STATS.pool_hits.fetch_add(1, Ordering::Relaxed);
                ldebug!(
                    "WS pool hit DC{}{} (age={:.1}s, left={})",
                    dc,
                    if is_media { "m" } else { "" },
                    age,
                    q.len()
                );
                ws = Some(entry.ws);
                break;
            }
            if ws.is_none() {
                STATS.pool_misses.fetch_add(1, Ordering::Relaxed);
            }
        }

        if ws.is_some() {
            self.report_success(dc, is_media, is_test).await;
        }
        self.schedule_refill(slot, target_ip, domains).await;
        ws
    }

    async fn schedule_refill(
        self: &Arc<Self>,
        slot: DcSlot,
        target_ip: String,
        domains: Vec<String>,
    ) {
        if POOL_SIZE.load(Ordering::Relaxed) <= 0 || self.cancel_token.is_cancelled() {
            return;
        }
        self.schedule_rotation(slot, target_ip.clone(), domains.clone())
            .await;
        // Backoff как в оригинале: не раньше _refill_after.
        {
            let failures = self.refill_failures.lock().await;
            if let Some((_, after)) = failures.get(&slot) {
                if now_monotonic() < *after {
                    return;
                }
            }
        }
        let state = self.get_slot(slot).await;
        let mut tasks = self.tasks.lock().await;
        if self.cancel_token.is_cancelled() || POOL_SIZE.load(Ordering::Relaxed) <= 0 {
            return;
        }
        if state
            .refilling
            .compare_exchange(0, 1, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            return;
        }
        while tasks.try_join_next().is_some() {}
        let pool = self.clone();
        spawn_refill_task(&mut tasks, pool, slot, state, target_ip, domains);
    }

    async fn refill(
        self: Arc<Self>,
        slot: DcSlot,
        state: Arc<SlotState>,
        target_ip: String,
        domains: Vec<String>,
    ) {
        let _guard = RefillGuard {
            state: state.clone(),
        };
        let cur_len = state.queue.lock().await.len();
        let pool_sz = POOL_SIZE.load(Ordering::Relaxed).max(0) as usize;
        if cur_len >= pool_sz || pool_sz == 0 {
            return;
        }
        let needed = pool_sz - cur_len;

        let mut handles = JoinSet::new();
        for _ in 0..needed {
            let target_ip = target_ip.clone();
            let domains = domains.clone();
            let cancel = self.cancel_token.clone();
            handles.spawn(async move {
                tokio::select! {
                    _ = cancel.cancelled() => None,
                    r = connect_one_ws_full(&target_ip, &domains, ws_path_for(slot.is_test), WS_POOL_CONNECT_TIMEOUT) => r,
                }
            });
        }

        let mut connected = 0;
        while let Some(handle) = handles.join_next().await {
            if let Ok(Some(ws)) = handle {
                let now = now_monotonic();
                let mut q = state.queue.lock().await;
                if !self.cancel_token.is_cancelled() && q.len() < 16 {
                    q.push_back(PoolEntry { ws, created: now });
                    connected += 1;
                }
            }
        }

        if self.cancel_token.is_cancelled() {
            return;
        }
        if connected > 0 {
            self.report_success(slot.dc, slot.is_media != 0, slot.is_test)
                .await;
            self.schedule_rotation(slot, target_ip, domains).await;
        } else {
            // Экспоненциальный backoff 1s..3600s как в оригинале.
            let mut failures = self.refill_failures.lock().await;
            let count = failures.get(&slot).map(|(c, _)| *c).unwrap_or(0) + 1;
            let shift = (count - 1).min(12);
            let delay = (WS_POOL_REFILL_BACKOFF_INITIAL * (2u64.pow(shift) as f64))
                .min(WS_POOL_REFILL_BACKOFF_MAX);
            failures.insert(slot, (count, now_monotonic() + delay));
            drop(failures);
            linfo!(
                "WS pool refill failed for DC{}{}, retry in {:.0}s",
                slot.dc,
                if slot.is_media != 0 { "m" } else { "" },
                delay
            );
        }
        ldebug!(
            "WS pool refilled DC{}{}: {} ready",
            slot.dc,
            if slot.is_media != 0 { "m" } else { "" },
            state.queue.lock().await.len()
        );
    }

    pub async fn report_success(&self, dc: i32, is_media: bool, is_test: bool) {
        let slot = DcSlot {
            dc,
            is_test,
            is_media: is_media_int(is_media),
        };
        self.refill_failures.lock().await.remove(&slot);
    }

    async fn schedule_rotation(
        self: &Arc<Self>,
        slot: DcSlot,
        target_ip: String,
        domains: Vec<String>,
    ) {
        let mut tasks = self.tasks.lock().await;
        if self.cancel_token.is_cancelled() || !self.rotating.lock().await.insert(slot) {
            return;
        }
        while tasks.try_join_next().is_some() {}
        let pool = self.clone();
        let cancel = self.cancel_token.clone();
        spawn_rotate_task(&mut tasks, pool, slot, target_ip, domains, cancel);
    }

    async fn rotate(
        self: Arc<Self>,
        slot: DcSlot,
        target_ip: String,
        domains: Vec<String>,
        cancel: CancellationToken,
    ) {
        loop {
            // Спим до ближайшего протухания, но не реже CHECK_INTERVAL.
            let sleep_dur = {
                let map = self.slots.lock().await;
                match map.get(&slot) {
                    Some(state) => {
                        let q = state.queue.lock().await;
                        if q.is_empty() {
                            None
                        } else {
                            let now = now_monotonic();
                            let min_expires = q
                                .iter()
                                .map(|e| e.created + WS_POOL_REUSE_MAX_AGE)
                                .fold(f64::INFINITY, f64::min);
                            Some((min_expires - now).clamp(0.0, WS_POOL_CHECK_INTERVAL))
                        }
                    }
                    None => None,
                }
            };
            let sleep_dur = match sleep_dur {
                Some(d) => d,
                None => WS_POOL_CHECK_INTERVAL,
            };
            tokio::select! {
                _ = cancel.cancelled() => break,
                _ = tokio::time::sleep(Duration::from_secs_f64(sleep_dur)) => {}
            }

            let now = now_monotonic();
            let expired_count: usize;
            let ready_count: usize;
            {
                let map = self.slots.lock().await;
                let state = match map.get(&slot) {
                    Some(s) => s.clone(),
                    None => break,
                };
                let mut q = state.queue.lock().await;
                let mut ready = VecDeque::with_capacity(q.len());
                let before = q.len();
                while let Some(e) = q.pop_front() {
                    if now - e.created < WS_POOL_REUSE_MAX_AGE && !e.ws.is_closed() {
                        ready.push_back(e);
                    }
                }
                *q = ready;
                ready_count = q.len();
                expired_count = before - ready_count;
            }
            if expired_count > 0 {
                ldebug!(
                    "WS pool rotated DC{}{}: {} stale, {} ready",
                    slot.dc,
                    if slot.is_media != 0 { "m" } else { "" },
                    expired_count,
                    ready_count
                );
            }
            let pool_sz = POOL_SIZE.load(Ordering::Relaxed).max(0) as usize;
            if ready_count < pool_sz {
                self.schedule_refill(slot, target_ip.clone(), domains.clone())
                    .await;
            }
        }
        self.rotating.lock().await.remove(&slot);
    }

    pub async fn warmup(self: &Arc<Self>, dc_opt_map: &HashMap<i32, String>) {
        let mut destinations = HashMap::<(i32, bool), String>::new();
        for (&dc, target) in dc_opt_map {
            if target.is_empty() {
                continue;
            }
            if dc > 0 {
                destinations.insert((dc, false), target.clone());
                destinations.insert((dc, true), dc_opt_map.get(&(-dc)).unwrap_or(target).clone());
            } else {
                destinations.insert((-dc, true), target.clone());
            }
        }
        let ndcs = destinations
            .keys()
            .map(|(dc, _)| *dc)
            .collect::<HashSet<_>>()
            .len();
        for ((dc, is_media), target_ip) in destinations {
            let slot = DcSlot {
                dc,
                is_media: is_media_int(is_media),
                is_test: FORCE_TEST_DC.load(Ordering::Relaxed),
            };
            self.schedule_refill(slot, target_ip, ws_domains(dc, is_media))
                .await;
        }
        linfo!("WS pool warmup started for {} DC(s)", ndcs);
    }

    pub async fn idle_count(&self) -> usize {
        let map = self.slots.lock().await;
        let mut count = 0;
        for s in map.values() {
            count += s.queue.lock().await.len();
        }
        count
    }

    pub async fn close_all(&self) {
        self.tasks.lock().await.shutdown().await;
        let map = self.slots.lock().await;
        for s in map.values() {
            s.queue.lock().await.clear();
        }
    }

    pub async fn reset(&self) {
        self.close_all().await;
        self.slots.lock().await.clear();
        self.rotating.lock().await.clear();
        self.refill_failures.lock().await.clear();
        set_ws_pool_fronting_first(true);
    }
}

// RefillGuard снимает флаг refilling при выходе (аналог finally: discard).
struct RefillGuard {
    state: Arc<SlotState>,
}
impl Drop for RefillGuard {
    fn drop(&mut self) {
        self.state.refilling.store(0, Ordering::SeqCst);
    }
}

// Синхронные спавн-хелперы: разрывают цикл типов async-future
// (schedule_refill → refill → schedule_rotation → rotate → schedule_refill),
// о который спотыкается rustc (E0391). Sync-fn не вкладывает future одной
// async-функции в другую — внутри только JoinHandle.
fn spawn_refill_task(
    tasks: &mut JoinSet<()>,
    pool: Arc<WsPool>,
    slot: DcSlot,
    state: Arc<SlotState>,
    target_ip: String,
    domains: Vec<String>,
) {
    tasks.spawn(async move {
        pool.refill(slot, state, target_ip, domains).await;
    });
}

fn spawn_rotate_task(
    tasks: &mut JoinSet<()>,
    pool: Arc<WsPool>,
    slot: DcSlot,
    target_ip: String,
    domains: Vec<String>,
    cancel: CancellationToken,
) {
    tasks.spawn(async move {
        pool.rotate(slot, target_ip, domains, cancel).await;
    });
}

// ---------------------------------------------------------------------------
// CfWorkerPool — порт proxy/pool.py::_CfWorkerPool
// ---------------------------------------------------------------------------

pub struct CfWorkerEntry {
    pub ws: RawWebSocket,
    pub created: f64,
    pub worker_domain: String,
}

pub struct CfWorkerPool {
    idle: Mutex<HashMap<i32, VecDeque<CfWorkerEntry>>>,
    refilling: Mutex<HashMap<i32, tokio::task::JoinHandle<()>>>,
    rotating: Mutex<HashMap<i32, tokio::task::JoinHandle<()>>>,
    refill_failures: Mutex<HashMap<i32, CfRefillBackoff>>,
    exhausted_until: Arc<Mutex<HashMap<String, f64>>>,
    prefer_tls: AtomicBool,
    cancel_token: CancellationToken,
    timing: CfWorkerTiming,
    #[cfg(test)]
    connector: Option<CfTestConnector>,
}

#[cfg(test)]
type CfTestConnector = Arc<
    dyn Fn() -> std::pin::Pin<
            Box<dyn std::future::Future<Output = Option<(RawWebSocket, String)>> + Send>,
        > + Send
        + Sync,
>;

struct CfWorkerTiming {
    max_age: f64,
    check_interval: Duration,
    backoff_initial: f64,
    backoff_max: f64,
}

#[derive(Default)]
struct CfRefillBackoff {
    failures: u32,
    retry_at: f64,
}
impl CfRefillBackoff {
    fn failed(&mut self, now: f64, initial: f64, max: f64) -> f64 {
        self.failures = self.failures.saturating_add(1);
        let delay = (initial * 2u32.pow((self.failures - 1).min(12)) as f64).min(max);
        self.retry_at = now + delay;
        delay
    }
}

impl CfWorkerPool {
    pub fn new(cancel_token: CancellationToken) -> CfWorkerPool {
        Self::with_cooldowns(cancel_token, Arc::default())
    }

    fn with_cooldowns(
        cancel_token: CancellationToken,
        exhausted_until: Arc<Mutex<HashMap<String, f64>>>,
    ) -> Self {
        CfWorkerPool {
            idle: Mutex::new(HashMap::new()),
            refilling: Mutex::new(HashMap::new()),
            rotating: Mutex::new(HashMap::new()),
            refill_failures: Mutex::new(HashMap::new()),
            exhausted_until,
            prefer_tls: AtomicBool::new(true),
            cancel_token,
            timing: CfWorkerTiming {
                max_age: CF_WORKER_POOL_MAX_AGE,
                check_interval: Duration::from_secs(5),
                backoff_initial: 1.0,
                backoff_max: 3600.0,
            },
            #[cfg(test)]
            connector: None,
        }
    }

    pub async fn get(
        self: &Arc<Self>,
        dc: i32,
        fallback_dst: String,
        worker_domains: Vec<String>,
    ) -> Option<(RawWebSocket, String)> {
        if POOL_SIZE.load(Ordering::Relaxed) <= 0
            || worker_domains.is_empty()
            || self.cancel_token.is_cancelled()
        {
            return None;
        }
        let now = now_monotonic();
        let entry = {
            let mut map = self.idle.lock().await;
            let bucket = map.entry(dc).or_insert_with(VecDeque::new);
            let mut hit = None;
            while let Some(e) = bucket.pop_front() {
                if now - e.created >= self.timing.max_age || e.ws.transport_stale().await {
                    continue;
                }
                hit = Some(e);
                break;
            }
            hit
        };
        match entry {
            Some(e) => {
                STATS.cf_pool_hits.fetch_add(1, Ordering::Relaxed);
                ldebug!(
                    "CF worker pool hit DC{} via {} (age={:.1}s)",
                    dc,
                    e.worker_domain,
                    now - e.created
                );
                self.schedule_refill(dc, fallback_dst, worker_domains).await;
                Some((e.ws, e.worker_domain))
            }
            None => {
                STATS.cf_pool_misses.fetch_add(1, Ordering::Relaxed);
                self.schedule_refill(dc, fallback_dst, worker_domains).await;
                None
            }
        }
    }

    async fn schedule_refill(
        self: &Arc<Self>,
        dc: i32,
        fallback_dst: String,
        worker_domains: Vec<String>,
    ) {
        self.refill_now(dc, fallback_dst, worker_domains).await;
    }

    pub async fn refill_now(
        self: &Arc<Self>,
        dc: i32,
        fallback_dst: String,
        worker_domains: Vec<String>,
    ) {
        if POOL_SIZE.load(Ordering::Relaxed) <= 0
            || worker_domains.is_empty()
            || self.cancel_token.is_cancelled()
        {
            return;
        }
        {
            let mut rotating = self.rotating.lock().await;
            rotating.entry(dc).or_insert_with(|| {
                spawn_cf_rotation(
                    self.clone(),
                    dc,
                    fallback_dst.clone(),
                    worker_domains.clone(),
                )
            });
        }
        let now = now_monotonic();
        if self.next_worker_retry(&worker_domains, now).await.is_some()
            || self
                .refill_failures
                .lock()
                .await
                .get(&dc)
                .is_some_and(|state| now < state.retry_at)
        {
            return;
        }
        let mut refilling = self.refilling.lock().await;
        refilling
            .entry(dc)
            .or_insert_with(|| spawn_cf_refill(self.clone(), dc, fallback_dst, worker_domains));
    }

    async fn refill(self: Arc<Self>, dc: i32, fallback_dst: String, worker_domains: Vec<String>) {
        let target = CF_WORKER_PER_DC_LIMIT.min(POOL_SIZE.load(Ordering::Relaxed).max(0) as usize);
        let current = self
            .idle
            .lock()
            .await
            .get(&dc)
            .map_or(0, |bucket| bucket.len());
        if current < target {
            let connection = tokio::select! {
                biased;
                _ = self.cancel_token.cancelled() => None,
                result = self.connect_one(&worker_domains, &fallback_dst, dc, Duration::from_secs(8)) => result,
            };
            if let Some((ws, domain)) = connection {
                if self.cancel_token.is_cancelled() {
                    ws.close().await;
                } else {
                    self.idle
                        .lock()
                        .await
                        .entry(dc)
                        .or_default()
                        .push_back(CfWorkerEntry {
                            ws,
                            created: now_monotonic(),
                            worker_domain: domain,
                        });
                    self.refill_failures.lock().await.remove(&dc);
                    ldebug!("CF worker pool refilled DC{}: ready", dc);
                }
            } else if !self.cancel_token.is_cancelled() {
                let now = now_monotonic();
                if self.next_worker_retry(&worker_domains, now).await.is_some() {
                    self.refill_failures.lock().await.remove(&dc);
                } else {
                    let delay = self
                        .refill_failures
                        .lock()
                        .await
                        .entry(dc)
                        .or_default()
                        .failed(now, self.timing.backoff_initial, self.timing.backoff_max);
                    ldebug!(
                        "CF worker pool refill failed for DC{}, retry in {:.0}s",
                        dc,
                        delay
                    );
                }
            }
        }
        self.refilling.lock().await.remove(&dc);
    }

    async fn rotate(self: Arc<Self>, dc: i32, fallback_dst: String, worker_domains: Vec<String>) {
        loop {
            if self.cancel_token.is_cancelled() || POOL_SIZE.load(Ordering::Relaxed) <= 0 {
                break;
            }
            let now = now_monotonic();
            let mut sleep = self.timing.check_interval.as_secs_f64();
            let mut stale = Vec::new();
            let count = {
                let mut idle = self.idle.lock().await;
                let bucket = idle.entry(dc).or_default();
                let mut ready = VecDeque::new();
                while let Some(entry) = bucket.pop_front() {
                    let remaining = entry.created + self.timing.max_age - now;
                    if remaining <= 0.0 || entry.ws.transport_stale().await {
                        stale.push(entry.ws);
                    } else {
                        sleep = sleep.min(remaining);
                        ready.push_back(entry);
                    }
                }
                *bucket = ready;
                bucket.len()
            };
            for ws in stale {
                ws.close().await;
            }
            if count < CF_WORKER_PER_DC_LIMIT.min(POOL_SIZE.load(Ordering::Relaxed).max(0) as usize)
            {
                let now = now_monotonic();
                if let Some(retry) = self.next_worker_retry(&worker_domains, now).await {
                    sleep = retry - now;
                } else {
                    self.refill_now(dc, fallback_dst.clone(), worker_domains.clone())
                        .await;
                    if let Some(state) = self.refill_failures.lock().await.get(&dc) {
                        if state.retry_at > now {
                            sleep = sleep.min(state.retry_at - now);
                        }
                    }
                }
            }
            tokio::select! {
                _ = self.cancel_token.cancelled() => break,
                _ = tokio::time::sleep(Duration::from_secs_f64(sleep.max(0.001))) => {},
            }
        }
        self.rotating.lock().await.remove(&dc);
    }

    async fn connect_one(
        &self,
        worker_domains: &[String],
        fallback_dst: &str,
        dc: i32,
        timeout: Duration,
    ) -> Option<(RawWebSocket, String)> {
        #[cfg(test)]
        if let Some(connect) = &self.connector {
            return connect().await;
        }
        let force_plain = DISABLE_SECURE.load(Ordering::Relaxed);
        let allow_alternate = !force_plain && CF_PORT80_FALLBACK.load(Ordering::Relaxed);
        let preferred = !force_plain && self.prefer_tls.load(Ordering::Relaxed);
        let path = format!("/apiws?dst={}&dc={}", fallback_dst, dc);
        for worker_domain in self.available_domains(worker_domains).await {
            for secure in [preferred, !preferred]
                .into_iter()
                .take(if allow_alternate { 2 } else { 1 })
            {
                let dial = connect_cf_host(&worker_domain, &path, timeout, secure).await;
                match dial.result {
                    Ok(ws) => {
                        self.prefer_tls.store(secure, Ordering::Relaxed);
                        return Some((ws, worker_domain));
                    }
                    Err(error) => {
                        ldebug!(
                            "CF worker DC{} port={} stage={} failed: {}",
                            dc,
                            error.port,
                            error.stage,
                            error.cause.compact()
                        );
                        if allow_alternate && secure == preferred && dial.only_timeouts {
                            continue;
                        }
                        self.report_failure(&worker_domain, &error.cause).await;
                        break;
                    }
                }
            }
        }
        None
    }

    async fn available_domains(&self, worker_domains: &[String]) -> Vec<String> {
        let now = now_monotonic();
        let mut exhausted = self.exhausted_until.lock().await;
        exhausted.retain(|_, until| *until > now);
        let mut domains = Vec::new();
        let mut seen = HashSet::new();
        for domain in worker_domains {
            if seen.insert(domain) && !exhausted.contains_key(domain) {
                domains.push(domain.clone());
            }
        }
        drop(exhausted);
        // random.shuffle как в оригинале.
        {
            use rand::seq::SliceRandom;
            let mut rng = rand::thread_rng();
            domains.shuffle(&mut rng);
        }
        domains
    }

    async fn next_worker_retry(&self, domains: &[String], now: f64) -> Option<f64> {
        let exhausted = self.exhausted_until.lock().await;
        domains
            .iter()
            .map(|domain| exhausted.get(domain).copied().unwrap_or(now))
            .min_by(f64::total_cmp)
            .filter(|&until| until > now)
    }

    async fn report_failure(&self, worker_domain: &str, error: &WsError) {
        let (delay, reason, quota) = match error {
            WsError::Handshake(error) if error.status_code == 429 => (
                86400.0 - now_unix_f64().rem_euclid(86400.0),
                "HTTP 429",
                true,
            ),
            WsError::Handshake(error) if error.status_code >= 500 => (60.0, "HTTP 5xx", false),
            WsError::Io(_) | WsError::Timeout => (60.0, "network failure", false),
            _ => return,
        };
        let now = now_monotonic();
        let mut exhausted = self.exhausted_until.lock().await;
        let retry_at = now + delay;
        // A quota response can supersede a short network cooldown from another DC.
        if exhausted
            .get(worker_domain)
            .is_some_and(|&until| until > now && (!quota || until + 1.0 >= retry_at))
        {
            return;
        }
        exhausted.insert(worker_domain.to_owned(), retry_at);
        lwarn!("CF worker paused for {:.0}s: {}", delay.ceil(), reason);
    }

    pub async fn warmup(self: &Arc<Self>, dc_opt_map: &HashMap<i32, String>) {
        let worker_domains = CF_WORKER_DOMAINS.read().clone();
        if worker_domains.is_empty() || POOL_SIZE.load(Ordering::Relaxed) <= 0 {
            return;
        }
        // CF worker греем только для DC, которых НЕТ в прямых редиректах.
        let fallbacks: Vec<(i32, String)> = DC_DEFAULT_IPS
            .iter()
            .filter(|(dc, _)| !dc_opt_map.contains_key(dc))
            .map(|(dc, ip)| (*dc, ip.to_string()))
            .collect();
        if fallbacks.is_empty() {
            return;
        }
        for (dc, fallback_dst) in &fallbacks {
            self.refill_now(*dc, fallback_dst.clone(), worker_domains.clone())
                .await;
        }
        linfo!(
            "CF worker pool warmup started for {} DC(s)",
            fallbacks.len()
        );
    }

    pub async fn close_all(&self) {
        self.reset().await;
    }

    pub async fn reset(&self) {
        self.close_connections(true).await;
        self.refill_failures.lock().await.clear();
        self.exhausted_until.lock().await.clear();
        self.prefer_tls.store(true, Ordering::Relaxed);
    }

    async fn close_connections(&self, graceful: bool) {
        let rotations: Vec<_> = self
            .rotating
            .lock()
            .await
            .drain()
            .map(|(_, task)| task)
            .collect();
        for task in &rotations {
            task.abort();
        }
        for task in rotations {
            let _ = task.await;
        }
        let refills: Vec<_> = self
            .refilling
            .lock()
            .await
            .drain()
            .map(|(_, task)| task)
            .collect();
        for task in &refills {
            task.abort();
        }
        for task in refills {
            let _ = task.await;
        }
        let entries: Vec<_> = self
            .idle
            .lock()
            .await
            .drain()
            .flat_map(|(_, bucket)| bucket)
            .collect();
        if graceful {
            for entry in entries {
                entry.ws.close().await;
            }
        }
    }
}

fn spawn_cf_refill(
    pool: Arc<CfWorkerPool>,
    dc: i32,
    dst: String,
    domains: Vec<String>,
) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        pool.refill(dc, dst, domains).await;
    })
}

fn spawn_cf_rotation(
    pool: Arc<CfWorkerPool>,
    dc: i32,
    dst: String,
    domains: Vec<String>,
) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        pool.rotate(dc, dst, domains).await;
    })
}

// ---------------------------------------------------------------------------
// Shared pools (WS + CF worker) — один Arc на соединение.
// ---------------------------------------------------------------------------

pub struct ProxyPools {
    pub h2: crate::h2media::H2Pool,
    pub ws: Arc<WsPool>,
    pub cf_worker: Arc<CfWorkerPool>,
    cf_port80: Arc<CfPort80Fallback>,
}

impl ProxyPools {
    pub fn new(cancel_token: CancellationToken) -> Self {
        Self::with_worker_cooldowns(cancel_token, Arc::default())
    }

    fn with_worker_cooldowns(
        cancel_token: CancellationToken,
        worker_cooldowns: Arc<Mutex<HashMap<String, f64>>>,
    ) -> Self {
        ProxyPools {
            h2: crate::h2media::H2Pool::new(cancel_token.child_token()),
            ws: Arc::new(WsPool::new(cancel_token.clone())),
            cf_worker: Arc::new(CfWorkerPool::with_cooldowns(cancel_token, worker_cooldowns)),
            cf_port80: Arc::new(CfPort80Fallback::new(
                CF_PORT80_FALLBACK.load(Ordering::Relaxed),
            )),
        }
    }

    pub async fn warmup(&self, dc_opt_map: &HashMap<i32, String>) {
        self.ws.warmup(dc_opt_map).await;
        self.cf_worker.warmup(dc_opt_map).await;
    }

    pub(crate) fn cf_probe_uses_tls(&self) -> bool {
        self.cf_port80.use_tls()
    }

    pub(crate) fn worker_probe_uses_tls(&self) -> bool {
        !DISABLE_SECURE.load(Ordering::Relaxed) && self.cf_worker.prefer_tls.load(Ordering::Relaxed)
    }

    pub async fn close_all(&self) {
        self.h2.close().await;
        self.ws.close_all().await;
        self.cf_worker.close_all().await;
    }

    pub async fn reset(&self) {
        self.ws.reset().await;
        self.cf_worker.reset().await;
    }

    pub(crate) async fn close_for_network_change(&self) {
        self.h2.close().await;
        self.ws.close_all().await;
        self.cf_worker.close_connections(false).await;
    }
}

#[derive(Clone)]
pub(crate) struct ProxyNetwork {
    pub(crate) pools: Arc<ProxyPools>,
    pub(crate) cancel: CancellationToken,
}

impl ProxyNetwork {
    pub(crate) fn new(root: &CancellationToken) -> Self {
        let cancel = root.child_token();
        Self {
            pools: Arc::new(ProxyPools::new(cancel.clone())),
            cancel,
        }
    }

    fn next(&self, root: &CancellationToken) -> Self {
        let cancel = root.child_token();
        let worker_cooldowns = self.pools.cf_worker.exhausted_until.clone();
        let pools = Arc::new(ProxyPools::with_worker_cooldowns(
            cancel.clone(),
            worker_cooldowns,
        ));
        Self { pools, cancel }
    }
}

#[cfg(test)]
#[tokio::test]
async fn network_refresh_keeps_existing_worker_cooldowns() {
    let root = CancellationToken::new();
    let before = ProxyNetwork::new(&root);
    let worker = "quota.example".to_owned();
    before
        .pools
        .cf_worker
        .exhausted_until
        .lock()
        .await
        .insert(worker.clone(), now_monotonic() + 120.0);

    before.cancel.cancel();
    before.pools.close_for_network_change().await;
    let after = before.next(&root);
    assert!(!Arc::ptr_eq(&before.pools, &after.pools));
    assert!(!after.cancel.is_cancelled());
    assert!(after
        .pools
        .cf_worker
        .available_domains(&[worker])
        .await
        .is_empty());
    root.cancel();
    assert!(after.cancel.is_cancelled());
}

// ---------------------------------------------------------------------------
// HTTP transport detection
// ---------------------------------------------------------------------------

pub fn is_http_transport(data: &[u8]) -> bool {
    if data.len() < 4 {
        return false;
    }
    &data[..4] == b"POST"
        || &data[..3] == b"GET"
        || &data[..4] == b"HEAD"
        || (data.len() >= 7 && &data[..7] == b"OPTIONS")
}

// ---------------------------------------------------------------------------
// Bridge WS — generic core + TcpStream wrapper.
// Сессионная статистика как в bridge_ws_reencrypt оригинала.
// ---------------------------------------------------------------------------

pub async fn bridge_ws<R, W>(
    conn_read: R,
    conn_write: W,
    ws: RawWebSocket,
    label: String,
    dc: i32,
    is_media: bool,
    mut splitter: Option<MsgSplitter>,
    mut clt_dec: TrackedStream,
    mut clt_enc: TrackedStream,
    mut tg_enc: TrackedStream,
    mut tg_dec: TrackedStream,
    cancel_token: CancellationToken,
) where
    R: AsyncReadExt + Unpin + Send + 'static,
    W: AsyncWriteExt + Unpin + Send + 'static,
{
    let dc_tag = format!("DC{}{}", dc, if is_media { "m" } else { "" });
    let ws = Arc::new(ws);
    let cancel = cancel_token.child_token();
    let start = now_monotonic();
    let mut conn_read = conn_read;
    let mut conn_write = conn_write;

    // up: client -> ws
    let ws_up = ws.clone();
    let cancel_up = cancel.clone();
    let cancel_token_up = cancel_token.clone();
    let up_bytes = Arc::new(std::sync::atomic::AtomicI64::new(0));
    let up_packets = Arc::new(std::sync::atomic::AtomicI64::new(0));
    let up_bytes_c = up_bytes.clone();
    let up_packets_c = up_packets.clone();
    let close_reason_up = Arc::new(Mutex::new(String::new()));
    let close_reason_up_c = close_reason_up.clone();
    let up_task = async move {
        let mut buf = vec![0u8; WS_BRIDGE_CHUNK_SIZE];
        loop {
            let read_res = tokio::select! {
                _ = cancel_token_up.cancelled() => break,
                _ = cancel_up.cancelled() => break,
                r = conn_read.read(&mut buf) => r,
            };
            let n = match read_res {
                Ok(0) => {
                    // EOF: flush splitter tail
                    if let Some(sp) = splitter.as_mut() {
                        let tail = sp.flush();
                        if !tail.is_empty() {
                            let r = tokio::select! {
                                _ = cancel_up.cancelled() => break,
                                result = async {
                                    if tail.len() > 1 {
                                        ws_up.send_batch(&tail).await
                                    } else {
                                        ws_up.send(&tail[0]).await
                                    }
                                } => result,
                            };
                            if r.is_err() {
                                *close_reason_up_c.lock().await =
                                    "upstream: send_failed".to_string();
                                break;
                            }
                        }
                    }
                    break;
                }
                Ok(n) => n,
                Err(e) => {
                    *close_reason_up_c.lock().await = format!("client: {}", e.kind());
                    break;
                }
            };

            let chunk = &mut buf[..n];
            STATS.bytes_up.fetch_add(n as i64, Ordering::Relaxed);
            up_bytes_c.fetch_add(n as i64, Ordering::Relaxed);
            up_packets_c.fetch_add(1, Ordering::Relaxed);

            clt_dec.xor(chunk);

            let send = async {
                if let Some(sp) = splitter.as_mut() {
                    let parts = sp.split_plaintext(chunk, &mut tg_enc);
                    if parts.len() > 1 {
                        ws_up.send_batch(&parts).await.is_err()
                    } else if parts.len() == 1 {
                        ws_up.send(&parts[0]).await.is_err()
                    } else {
                        false
                    }
                } else {
                    tg_enc.xor(chunk);
                    ws_up.send(chunk).await.is_err()
                }
            };
            let send_err = tokio::select! {
                _ = cancel_up.cancelled() => break,
                result = send => result,
            };
            if send_err {
                *close_reason_up_c.lock().await = "upstream: send_failed".to_string();
                break;
            }
        }
        cancel_up.cancel();
    };

    // down: ws -> client
    let ws_down = ws.clone();
    let cancel_down = cancel.clone();
    let cancel_token_down = cancel_token.clone();
    let down_bytes = Arc::new(std::sync::atomic::AtomicI64::new(0));
    let down_packets = Arc::new(std::sync::atomic::AtomicI64::new(0));
    let down_bytes_c = down_bytes.clone();
    let down_packets_c = down_packets.clone();
    let close_reason_down = Arc::new(Mutex::new(String::new()));
    let close_reason_down_c = close_reason_down.clone();
    let down_task = async move {
        loop {
            let recv_res = tokio::select! {
                _ = cancel_token_down.cancelled() => break,
                _ = cancel_down.cancelled() => break,
                r = ws_down.recv() => r,
            };
            let mut data = match recv_res {
                Ok(d) => d,
                Err(WsError::Timeout) => {
                    *close_reason_down_c.lock().await = "upstream: timeout".to_string();
                    break;
                }
                Err(error) => {
                    let reason = match error {
                        WsError::PeerClosed(_) => error.compact(),
                        WsError::Io(error) if error.kind() == std::io::ErrorKind::UnexpectedEof => {
                            "eof".to_string()
                        }
                        WsError::Io(error) => error.kind().to_string(),
                        _ => "ws_error".to_string(),
                    };
                    *close_reason_down_c.lock().await = format!("upstream: {reason}");
                    break;
                }
            };
            let n = data.len();
            STATS.bytes_down.fetch_add(n as i64, Ordering::Relaxed);
            down_bytes_c.fetch_add(n as i64, Ordering::Relaxed);
            down_packets_c.fetch_add(1, Ordering::Relaxed);

            tg_dec.xor(&mut data);
            clt_enc.xor(&mut data);
            let written = tokio::select! {
                _ = cancel_down.cancelled() => break,
                result = conn_write.write_all(&data) => result,
            };
            if written.is_err() {
                *close_reason_down_c.lock().await = "client: write_failed".to_string();
                break;
            }
        }
        cancel_down.cancel();
    };

    tokio::join!(up_task, down_task);

    let close_reason = {
        let up_r = close_reason_up.lock().await.clone();
        let down_r = close_reason_down.lock().await.clone();
        if !down_r.is_empty() {
            down_r
        } else if !up_r.is_empty() {
            up_r
        } else {
            "normal".to_string()
        }
    };
    let elapsed = now_monotonic() - start;
    linfo!(
        "[{}] {} WS session closed ({}): ^{}{} ({} pkts) v{}{} ({} pkts) in {:.1}s",
        label,
        dc_tag,
        close_reason,
        human_bytes(up_bytes.load(Ordering::Relaxed)),
        "",
        up_packets.load(Ordering::Relaxed),
        human_bytes(down_bytes.load(Ordering::Relaxed)),
        "",
        down_packets.load(Ordering::Relaxed),
        elapsed
    );

    ws.close().await;
}

// ---------------------------------------------------------------------------
// Bridge TCP
// ---------------------------------------------------------------------------

pub async fn bridge_tcp<CR, CW>(
    mut c_read: CR,
    mut c_write: CW,
    mut remote: TcpStream,
    mut clt_dec: TrackedStream,
    mut clt_enc: TrackedStream,
    mut tg_enc: TrackedStream,
    mut tg_dec: TrackedStream,
    cancel_token: CancellationToken,
) where
    CR: AsyncReadExt + Unpin + Send + 'static,
    CW: AsyncWriteExt + Unpin + Send + 'static,
{
    let (mut r_read, mut r_write) = remote.split();

    let cancel = cancel_token.child_token();

    let cancel_up = cancel.clone();
    let up = async move {
        let mut buf = vec![0u8; 131072];
        loop {
            let n = tokio::select! {
                _ = cancel_up.cancelled() => break,
                r = c_read.read(&mut buf) => match r {
                    Ok(0) => break,
                    Ok(n) => n,
                    _ => break,
                },
            };
            let chunk = &mut buf[..n];
            STATS.bytes_up.fetch_add(n as i64, Ordering::Relaxed);
            clt_dec.xor(chunk);
            tg_enc.xor(chunk);
            let written = tokio::select! {
                _ = cancel_up.cancelled() => break,
                result = r_write.write_all(chunk) => result,
            };
            if written.is_err() {
                break;
            }
        }
        cancel_up.cancel();
    };

    let cancel_down = cancel.clone();
    let down = async move {
        let mut buf = vec![0u8; 131072];
        loop {
            let n = tokio::select! {
                _ = cancel_down.cancelled() => break,
                r = r_read.read(&mut buf) => match r {
                    Ok(0) => break,
                    Ok(n) => n,
                    _ => break,
                },
            };
            let chunk = &mut buf[..n];
            STATS.bytes_down.fetch_add(n as i64, Ordering::Relaxed);
            tg_dec.xor(chunk);
            clt_enc.xor(chunk);
            let written = tokio::select! {
                _ = cancel_down.cancelled() => break,
                result = c_write.write_all(chunk) => result,
            };
            if written.is_err() {
                break;
            }
        }
        cancel_down.cancel();
    };

    tokio::join!(up, down);
}

// ---------------------------------------------------------------------------
// TCP fallback — порт bridge._tcp_fallback
// ---------------------------------------------------------------------------

// Cancels an upstream dial on EOF. fill_buf is cancellation-safe and keeps
// any pending client bytes for the bridge, including with Fake TLS.
async fn during_client_setup<R, F>(reader: &mut BufReader<R>, setup: F) -> Option<F::Output>
where
    R: AsyncReadExt + Unpin,
    F: std::future::Future,
{
    tokio::pin!(setup);
    tokio::select! {
        biased;
        read = reader.fill_buf() => match read {
            Ok(bytes) if !bytes.is_empty() => Some(setup.await),
            _ => None,
        },
        result = &mut setup => Some(result),
    }
}

async fn connect_tcp_fallback<R>(
    conn_read: &mut BufReader<R>,
    dst: &str,
    port: u16,
    init: &[u8],
    label: &str,
) -> Result<TcpStream, TcpSetupError>
where
    R: AsyncReadExt + Unpin,
{
    let attempt = TcpAttempt::begin(dst, port)?;
    let setup = tokio::time::timeout(Duration::from_secs(10), async {
        let mut remote = TcpStream::connect((dst, port)).await?;
        let _ = remote.set_nodelay(true);
        remote.write_all(init).await?;
        Ok::<_, std::io::Error>(remote)
    });
    let remote = match during_client_setup(conn_read, setup).await {
        Some(Ok(Ok(remote))) => remote,
        Some(Ok(Err(error))) => {
            attempt.failed();
            lwarn!(
                "[{}] TCP fallback to {}:{} failed: {}",
                label,
                dst,
                port,
                error.kind()
            );
            return Err(TcpSetupError::Unavailable);
        }
        Some(Err(_)) => {
            attempt.failed();
            lwarn!(
                "[{}] TCP fallback to {}:{} failed: timeout",
                label,
                dst,
                port
            );
            return Err(TcpSetupError::Unavailable);
        }
        None => return Err(TcpSetupError::ClientGone),
    };

    STATS
        .connections_tcp_fallback
        .fetch_add(1, Ordering::Relaxed);
    STATS.record_upstream_route(UpstreamRoute::TelegramTcp);
    attempt.success();
    Ok(remote)
}

// ---------------------------------------------------------------------------
// Cfproxy fallback — мобильная версия (параллель + 429 cooldown + DoH),
// путь и secure как в оригинале.
// ---------------------------------------------------------------------------

async fn try_cfproxy_base_domain(
    dc: i32,
    base_domain: &str,
    ws_path: &str,
    fallback: &CfPort80Fallback,
    early_retry: bool,
) -> Option<(RawWebSocket, String)> {
    let base_domain = normalize_cf_domain(base_domain);
    if base_domain.is_empty() {
        return None;
    }
    let remaining = cfproxy_429_cooldown_remaining(&base_domain);
    if remaining > Duration::ZERO {
        ldebug!(
            " CF skip {}: 429 cooldown {:.0}s",
            base_domain,
            remaining.as_secs_f64().ceil()
        );
        return None;
    }
    let _permit = if early_retry {
        None
    } else {
        Some(acquire_cfproxy_attempt_slot().await?)
    };
    if cfproxy_429_cooldown_remaining(&base_domain) > Duration::ZERO {
        return None;
    }

    let domain = format!("kws{}.{}", dc, base_domain);
    ldebug!(" CF try {}", domain);

    let CfDial {
        result, via_doh, ..
    } = if early_retry {
        cf_connect_domain_early(&base_domain, &domain, ws_path, fallback).await?
    } else {
        cf_connect_domain(&base_domain, &domain, ws_path, fallback).await?
    };
    let via = if via_doh { "DNS fallback" } else { "hostname" };
    match result {
        Ok(ws) => {
            clear_cfproxy_429_cooldown(&base_domain);
            ldebug!(
                " CF ok {} via {} port={}",
                domain,
                via,
                if ws.secure { 443 } else { 80 }
            );
            Some((ws, base_domain))
        }
        Err(e) => {
            if is_http_status_error(&e.cause, 429) {
                mark_cfproxy_429_cooldown(&base_domain, &e.cause);
            }
            log_cf_conn_error(
                &format!(
                    " CF fail {} via {} port={} stage={}: {}",
                    domain,
                    via,
                    e.port,
                    e.stage,
                    e.cause.compact()
                ),
                &e.cause,
            );
            None
        }
    }
}

// Только устанавливает WS-соединение через CF, НЕ трогая conn.
async fn cfproxy_acquire_ws(
    dc: i32,
    is_media: bool,
    ws_path: &str,
    fallback: &Arc<CfPort80Fallback>,
    cancel_token: &CancellationToken,
    early_retry: bool,
) -> Option<(RawWebSocket, String)> {
    let (enabled, domains) = {
        let cfg = CFPROXY.read();
        (CFPROXY_ENABLED.load(Ordering::Relaxed), cfg.domains.clone())
    };
    if !enabled || domains.is_empty() {
        return None;
    }

    let ordered = if is_media && !early_retry {
        let secure = fallback.use_tls();
        crate::balancer::BALANCER.write().media_domains(dc, |base| {
            let base = normalize_cf_domain(base);
            !base.is_empty()
                && !fallback.is_cooling(&base, secure)
                && cfproxy_429_cooldown_remaining(&base).is_zero()
        })
    } else {
        crate::balancer::BALANCER.read().get_domains_for_dc(dc)
    };
    if ordered.is_empty() {
        return None;
    }

    let m_tag = if is_media { " media" } else { "" };
    ldebug!(
        " CF fallback DC{}{}: {} домен(ов)",
        dc,
        m_tag,
        ordered.len()
    );

    let mut selected = if early_retry {
        let base = ordered
            .iter()
            .map(|domain| normalize_cf_domain(domain))
            .find(|base| {
                !base.is_empty()
                    && fallback.can_retry_early(base)
                    && cfproxy_429_cooldown_remaining(base).is_zero()
            })?;
        try_cfproxy_base_domain(dc, &base, ws_path, fallback, true).await
    } else {
        try_cfproxy_base_domain(dc, &ordered[0], ws_path, fallback, false).await
    };
    if !early_retry && selected.is_none() && ordered.len() > 1 {
        let sem = Arc::new(tokio::sync::Semaphore::new(CFPROXY_FALLBACK_PARALLEL));
        let mut attempts = tokio::task::JoinSet::new();
        for bd in ordered.into_iter().skip(1) {
            let sem = sem.clone();
            let cancel = cancel_token.clone();
            let fallback = fallback.clone();
            let ws_path = ws_path.to_string();
            attempts.spawn(async move {
                tokio::select! {
                    _ = cancel.cancelled() => None,
                    r = async {
                        let _p = sem.acquire().await.ok()?;
                        try_cfproxy_base_domain(dc, &bd, &ws_path, &fallback, false).await
                    } => r,
                }
            });
        }
        while let Some(attempt) = attempts.join_next().await {
            if let Ok(Some(connection)) = attempt {
                selected = Some(connection);
                break;
            }
        }
    }

    match selected {
        Some((ws, chosen_domain)) => {
            if !is_media
                && crate::balancer::BALANCER
                    .write()
                    .update_domain_for_dc(dc, &chosen_domain)
            {
                linfo!(" CF домен для DC{} -> {}", dc, chosen_domain);
            }
            Some((ws, chosen_domain))
        }
        None => {
            ldebug!(" CF fallback DC{}{}: все CF домены недоступны", dc, m_tag);
            None
        }
    }
}

// ---------------------------------------------------------------------------
// doFallback — порт bridge.do_fallback: cf_worker -> cf -> tcp.
// CF не "съедает" conn при провале: тот же conn уходит в TCP fallback.
// halves передаются дальше только в успешную ветвь: worker-ws и cf-ws
// добываются БЕЗ halves, затем halves уходят в bridge/tcp.
// ---------------------------------------------------------------------------

pub async fn do_fallback<R, W>(
    pools: &ProxyPools,
    mut conn_read: BufReader<R>,
    conn_write: W,
    relay_init: &[u8],
    label: String,
    dc: i32,
    is_test: bool,
    is_media: bool,
    proto_tag: u32,
    splitter: Option<MsgSplitter>,
    clt_dec: &TrackedStream,
    clt_enc: &TrackedStream,
    tg_enc: &TrackedStream,
    tg_dec: &TrackedStream,
    cancel_token: CancellationToken,
) -> bool
where
    R: AsyncReadExt + Unpin + Send + 'static,
    W: AsyncWriteExt + Unpin + Send + 'static,
{
    let m_tag = if is_media { " media" } else { "" };
    let fallback_dst = resolve_fallback_target(dc, is_media, is_test);
    let use_cf = CFPROXY_ENABLED.load(Ordering::Relaxed) && !is_test;
    let worker_domains = CF_WORKER_DOMAINS.read().clone();
    let ws_path = ws_path_for(is_test);
    let use_worker = !worker_domains.is_empty() && !fallback_dst.is_empty();

    // Шаг 1: worker-ws (без halves) — порт _cfproxy_worker_fallback.
    if use_worker {
        let pooled = if is_test {
            None
        } else {
            pools
                .cf_worker
                .get(dc, fallback_dst.clone(), worker_domains.clone())
                .await
        };
        let worker_ws = if let Some((ws, worker_domain)) = pooled {
            linfo!(
                "[{}] DC{}{} -> CF worker pool hit via {} for {}",
                label,
                dc,
                m_tag,
                worker_domain,
                fallback_dst
            );
            Some(ws)
        } else {
            let dial = pools.cf_worker.connect_one(
                &worker_domains,
                &fallback_dst,
                dc,
                Duration::from_secs(10),
            );
            let Some(connected) = during_client_setup(&mut conn_read, dial).await else {
                return false;
            };
            connected.map(|(ws, _)| ws)
        };
        if let Some(ws) = worker_ws {
            let Some(init) = during_client_setup(&mut conn_read, ws.send_init(relay_init)).await
            else {
                return false;
            };
            if init.is_ok() {
                STATS.connections_cfproxy.fetch_add(1, Ordering::Relaxed);
                STATS.record_upstream_route(if ws.secure {
                    UpstreamRoute::WorkerTls
                } else {
                    UpstreamRoute::WorkerHttp
                });
                bridge_ws(
                    conn_read,
                    conn_write,
                    ws,
                    label,
                    dc,
                    is_media,
                    None, // оригинал: splitter=None для worker
                    clt_dec.clone_state(),
                    clt_enc.clone_state(),
                    tg_enc.clone_state(),
                    tg_dec.clone_state(),
                    cancel_token,
                )
                .await;
                return true;
            }
        }
    }

    // H2 belongs only to CF media fallback, after worker WS and after a direct pool miss.
    if use_cf && is_media && H2_MEDIA_ENABLED.load(Ordering::Relaxed) && pools.cf_port80.use_tls() {
        let dial = pools.h2.open(dc, &label, &pools.cf_port80);
        let Some(lane) = during_client_setup(&mut conn_read, dial).await else {
            return false;
        };
        if let Some(lane) = lane {
            STATS.connections_h2.fetch_add(1, Ordering::Relaxed);
            STATS.connections_cfproxy.fetch_add(1, Ordering::Relaxed);
            STATS.record_upstream_route(UpstreamRoute::CloudflareH2);
            crate::h2media::bridge(
                conn_read,
                conn_write,
                lane,
                clt_dec.clone_state(),
                clt_enc.clone_state(),
                proto_tag,
                label,
                cancel_token,
            )
            .await;
            return true;
        }
    }

    // Exhaust normal Cloudflare routes and try TCP before spending an early retry.
    let mut early_retry = false;
    while !cancel_token.is_cancelled() {
        if use_cf {
            let dial = cfproxy_acquire_ws(
                dc,
                is_media,
                ws_path,
                &pools.cf_port80,
                &cancel_token,
                early_retry,
            );
            let Some(connected) = during_client_setup(&mut conn_read, dial).await else {
                return false;
            };
            if let Some((ws, _chosen_domain)) = connected {
                let Some(init) =
                    during_client_setup(&mut conn_read, ws.send_init(relay_init)).await
                else {
                    return false;
                };
                if init.is_ok() {
                    STATS.connections_cfproxy.fetch_add(1, Ordering::Relaxed);
                    STATS.record_upstream_route(if ws.secure {
                        UpstreamRoute::CloudflareTls
                    } else {
                        UpstreamRoute::CloudflareHttp
                    });
                    pools.cf_port80.remember_transport(ws.secure);
                    linfo!(" DC{}{} подключен через CF", dc, m_tag);
                    bridge_ws(
                        conn_read,
                        conn_write,
                        ws,
                        label,
                        dc,
                        is_media,
                        splitter,
                        clt_dec.clone_state(),
                        clt_enc.clone_state(),
                        tg_enc.clone_state(),
                        tg_dec.clone_state(),
                        cancel_token,
                    )
                    .await;
                    return true;
                }
            }
        }
        if early_retry || fallback_dst.is_empty() {
            break;
        }
        linfo!(
            "[{}] DC{}{} -> TCP fallback to {}:{}",
            label,
            dc,
            m_tag,
            fallback_dst,
            443
        );
        match connect_tcp_fallback(&mut conn_read, &fallback_dst, 443, relay_init, &label).await {
            Ok(remote) => {
                bridge_tcp(
                    conn_read,
                    conn_write,
                    remote,
                    clt_dec.clone_state(),
                    clt_enc.clone_state(),
                    tg_enc.clone_state(),
                    tg_dec.clone_state(),
                    cancel_token,
                )
                .await;
                return true;
            }
            Err(TcpSetupError::Unavailable) if use_cf => early_retry = true,
            Err(_) => break,
        }
    }

    false
}

// ---------------------------------------------------------------------------
// Client serving — порт tg_ws_proxy._handle_client (dd + ee/FakeTLS).
// ---------------------------------------------------------------------------

const BAD_HANDSHAKE_DRAIN_LIMIT: usize = 64 * 1024;
const BAD_HANDSHAKE_DRAIN_TIMEOUT: Duration = Duration::from_secs(10);

async fn drain_bad_handshake<R: AsyncReadExt + Unpin>(reader: &mut R) -> std::io::Result<()> {
    let mut remaining = BAD_HANDSHAKE_DRAIN_LIMIT;
    let mut buffer = [0u8; 4096];
    while remaining > 0 {
        let want = remaining.min(buffer.len());
        let read = reader.read(&mut buffer[..want]).await?;
        if read == 0 {
            break;
        }
        remaining -= read;
    }
    Ok(())
}

const PROXY_HEADER_LIMIT: usize = 108;

async fn read_proxy_protocol_line<R: AsyncReadExt + Unpin>(conn: &mut R) -> bool {
    // Only consume the line. Client-supplied addresses and free text must
    // never be copied into the journal, even when verbose logging is enabled.
    let read_line = async {
        let mut header = [0u8; PROXY_HEADER_LIMIT];
        for i in 0..header.len() {
            match conn.read_u8().await {
                Ok(b'\n') => return header[..i].starts_with(b"PROXY "),
                Ok(byte) => header[i] = byte,
                Err(_) => return false,
            }
        }
        false
    };
    tokio::time::timeout(Duration::from_secs(10), read_line)
        .await
        .unwrap_or(false)
}

pub async fn handle_client(
    pools: Arc<ProxyPools>,
    mut conn: TcpStream,
    cancel_token: CancellationToken,
) {
    let id = STATS.connections_total.fetch_add(1, Ordering::Relaxed) + 1;
    STATS.connections_active.fetch_add(1, Ordering::Relaxed);
    struct ActiveGuard;
    impl Drop for ActiveGuard {
        fn drop(&mut self) {
            if STATS.connections_active.load(Ordering::Relaxed) > 0 {
                STATS.connections_active.fetch_sub(1, Ordering::Relaxed);
            }
        }
    }
    let _guard = ActiveGuard;

    let label = format!("client-{id}");
    let _ = conn.set_nodelay(true);

    let current_secret = PROXY_SECRET.read().clone();
    let secret_bytes = hex::decode(&current_secret).unwrap_or_default();

    // PROXY protocol (proxy_config.proxy_protocol в оригинале).
    if PROXY_PROTOCOL.load(Ordering::Relaxed) {
        if !read_proxy_protocol_line(&mut conn).await {
            ldebug!("[{}] invalid or incomplete PROXY header", label);
            return;
        }
        ldebug!("[{}] PROXY header accepted", label);
    }

    // FakeTLS (ee-secret): первый байт решает всё — как _read_client_init.
    let masking = FAKE_TLS_DOMAIN.read().clone();
    if !masking.is_empty() {
        let mut first = [0u8; 1];
        match tokio::time::timeout(Duration::from_secs(10), conn.read_exact(&mut first)).await {
            Ok(Ok(_)) => {}
            _ => {
                ldebug!("[{}] client disconnected before handshake", label);
                return;
            }
        }
        if first[0] == faketls::TLS_RECORD_HANDSHAKE {
            match faketls::server_handshake(conn, first[0], &secret_bytes, &masking, &label).await {
                Some(plain) => {
                    serve_core(
                        &pools,
                        plain.read,
                        plain.write,
                        label,
                        secret_bytes,
                        cancel_token,
                    )
                    .await;
                }
                None => {}
            }
            return;
        } else {
            ldebug!(
                "[{}] non-TLS byte 0x{:02X} -> HTTP redirect",
                label,
                first[0]
            );
            let redirect = format!(
                "HTTP/1.1 301 Moved Permanently\r\nLocation: https://{}/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                masking
            );
            let _ = conn.write_all(redirect.as_bytes()).await;
            return;
        }
    }

    let (conn_read, conn_write) = tokio::io::split(conn);
    serve_core(
        &pools,
        conn_read,
        conn_write,
        label,
        secret_bytes,
        cancel_token,
    )
    .await;
}

/// Ядро обслуживания соединения: 64-байтный handshake → маршрут → bridge.
/// Generic над транспортом (TcpStream-halves или FakeTLS-duplex-halves).
async fn serve_core<R, W>(
    pools: &ProxyPools,
    mut conn_read: R,
    mut conn_write: W,
    label: String,
    secret_bytes: Vec<u8>,
    cancel_token: CancellationToken,
) where
    R: AsyncReadExt + Unpin + Send + 'static,
    W: AsyncWriteExt + Unpin + Send + 'static,
{
    // 64-байтный handshake
    let mut handshake = [0u8; 64];
    match tokio::time::timeout(
        Duration::from_secs(10),
        conn_read.read_exact(&mut handshake),
    )
    .await
    {
        Ok(Ok(_)) => {}
        _ => {
            ldebug!("[{}] client disconnected before handshake", label);
            return;
        }
    }

    if is_http_transport(&handshake) {
        STATS
            .connections_http_reject
            .fetch_add(1, Ordering::Relaxed);
        let _ = conn_write
            .write_all(b"HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n")
            .await;
        let _ = conn_write.shutdown().await;
        return;
    }

    // _try_handshake: key = SHA256(prekey + secret).
    let clt_dec_prekey = &handshake[SKIP_LEN..SKIP_LEN + PREKEY_LEN];
    let clt_dec_iv = &handshake[SKIP_LEN + PREKEY_LEN..SKIP_LEN + PREKEY_LEN + IV_LEN];
    let mut hash_dec = Sha256::new();
    hash_dec.update(clt_dec_prekey);
    hash_dec.update(&secret_bytes);
    let mut clt_decryptor = new_aes_ctr(&hash_dec.finalize(), clt_dec_iv);

    let mut decrypted = handshake;
    clt_decryptor.xor(&mut decrypted);

    let proto_tag = &decrypted[PROTO_TAG_POS..PROTO_TAG_POS + 4];
    let proto = LittleEndian::read_u32(proto_tag);
    if !valid_proto(proto) {
        STATS.connections_bad.fetch_add(1, Ordering::Relaxed);
        lwarn!("[{}] bad handshake (wrong secret or proto)", label);
        let _ = tokio::time::timeout(
            BAD_HANDSHAKE_DRAIN_TIMEOUT,
            drain_bad_handshake(&mut conn_read),
        )
        .await;
        return;
    }

    let dc_raw = LittleEndian::read_u16(&decrypted[DC_IDX_POS..DC_IDX_POS + 2]) as i16;
    let mut dc = dc_raw as i32;
    if dc < 0 {
        dc = -dc;
    }
    let is_media = dc_raw < 0;

    // Test DC: proxy_config.force_test_dc или dc >= 10000.
    let mut is_test_dc = FORCE_TEST_DC.load(Ordering::Relaxed) || dc >= 10000;
    if dc >= 10000 {
        linfo!("[{}] test DC{} -> DC{}", label, dc, dc - 10000);
        dc -= 10000;
    }
    // force_test_dc тянет весь трафик на тестовые IP/путь.
    if FORCE_TEST_DC.load(Ordering::Relaxed) {
        is_test_dc = true;
    }
    let m_tag = if is_media { " media" } else { "" };

    let proto_int = proto; // u32 tag; MsgSplitter маппит через proto_tag_to_type
    let dc_idx = if is_media { -dc } else { dc };

    ldebug!(
        "[{}] handshake ok: DC{}{} proto=0x{:08X}{}",
        label,
        dc,
        m_tag,
        proto_int,
        if is_test_dc { " test" } else { "" }
    );

    // relayInit генерация (1-в-1 c Go + RESERVED из utils.py).
    let mut relay_init = [0u8; 64];
    loop {
        rand::thread_rng().fill_bytes(&mut relay_init);
        if relay_init[0] == RESERVED_FIRST_BYTE {
            continue;
        }
        if is_reserved_start(&relay_init[..4]) {
            continue;
        }
        if relay_init[4] == 0 && relay_init[5] == 0 && relay_init[6] == 0 && relay_init[7] == 0 {
            continue;
        }
        break;
    }

    let mut tg_dec_prekey_and_iv = [0u8; 48];
    for i in 0..48 {
        tg_dec_prekey_and_iv[i] = relay_init[8 + 47 - i];
    }

    let mut tg_encryptor = new_aes_ctr(&relay_init[8..40], &relay_init[40..56]);
    let tg_decryptor = new_aes_ctr(&tg_dec_prekey_and_iv[..32], &tg_dec_prekey_and_iv[32..]);

    let mut dc_bytes = [0u8; 2];
    LittleEndian::write_u16(&mut dc_bytes, dc_idx as u16);

    let mut tail_plain = [0u8; 8];
    tail_plain[0..4].copy_from_slice(proto_tag);
    tail_plain[4..6].copy_from_slice(&dc_bytes);
    rand::thread_rng().fill_bytes(&mut tail_plain[6..8]);

    let mut encrypted_full = relay_init;
    tg_encryptor.xor(&mut encrypted_full);

    let mut keystream_tail = [0u8; 8];
    for i in 0..8 {
        keystream_tail[i] = encrypted_full[56 + i] ^ relay_init[56 + i];
        relay_init[56 + i] = tail_plain[i] ^ keystream_tail[i];
    }

    // clt_encryptor: prekey/iv = reverse(client_dec_prekey_iv), key=SHA256+secret.
    let mut clt_enc_prekey_and_iv = [0u8; 48];
    for i in 0..48 {
        clt_enc_prekey_and_iv[i] = handshake[8 + 47 - i];
    }
    let mut hash_enc = Sha256::new();
    hash_enc.update(&clt_enc_prekey_and_iv[..32]);
    hash_enc.update(&secret_bytes);
    let clt_encryptor = new_aes_ctr(&hash_enc.finalize(), &clt_enc_prekey_and_iv[32..]);

    let mut conn_read = BufReader::with_capacity(1, conn_read);
    let target = resolve_configured_target(dc, is_media);
    let mut ws = if let Some(target) = target {
        pools
            .ws
            .get(dc, is_media, is_test_dc, target, ws_domains(dc, is_media))
            .await
    } else {
        None
    };
    if let Some(direct) = ws.take() {
        let Some(init) = during_client_setup(&mut conn_read, direct.send_init(&relay_init)).await
        else {
            return;
        };
        if init.is_ok() {
            STATS.connections_ws.fetch_add(1, Ordering::Relaxed);
            STATS.record_upstream_route(UpstreamRoute::DirectWebSocket);
            let splitter = MsgSplitter::new(&relay_init, proto_int);
            bridge_ws(
                conn_read,
                conn_write,
                direct,
                label,
                dc,
                is_media,
                splitter,
                clt_decryptor,
                clt_encryptor,
                tg_encryptor,
                tg_decryptor,
                cancel_token,
            )
            .await;
            return;
        }
    }
    linfo!(
        "[{}] DC{}{} WS pool unavailable -> fallback",
        label,
        dc,
        m_tag
    );
    let splitter = MsgSplitter::new(&relay_init, proto_int);
    do_fallback(
        pools,
        conn_read,
        conn_write,
        &relay_init,
        label,
        dc,
        is_test_dc,
        is_media,
        proto_int,
        splitter,
        &clt_decryptor,
        &clt_encryptor,
        &tg_encryptor,
        &tg_decryptor,
        cancel_token,
    )
    .await;
}

// ---------------------------------------------------------------------------
// Server
// ---------------------------------------------------------------------------

// Bound task count and socket buffers on mobile. The kernel backlog absorbs
// short bursts while cancellation, refresh and completed tasks remain polled.
const MAX_CLIENTS: usize = 128;

pub(crate) async fn run_proxy(
    current_network: Arc<parking_lot::Mutex<ProxyNetwork>>,
    dc_opt_map: HashMap<i32, String>,
    cancel_root: CancellationToken,
    listener: TcpListener,
    accepting: Arc<AtomicBool>,
    mut refresh: tokio::sync::mpsc::Receiver<tokio::sync::oneshot::Sender<()>>,
) -> std::io::Result<()> {
    if cancel_root.is_cancelled() {
        return Ok(());
    }
    {
        let mut m = DC_OPT.write();
        *m = dc_opt_map.clone();
    }

    TCP_BACKOFF.lock().clear();
    let mut background = JoinSet::new();
    let masking_domain = FAKE_TLS_DOMAIN.read().clone();
    tokio::select! { _=cancel_root.cancelled()=>return Ok(()), _=faketls::profile_masking_site(&masking_domain)=>{} }

    let mut network = current_network.lock().clone();
    let warmup_pools = |pools: Arc<ProxyPools>| {
        let map = dc_opt_map.clone();
        async move { pools.warmup(&map).await }
    };
    let mut warmup = JoinSet::new();
    warmup.spawn(warmup_pools(network.pools.clone()));

    linfo!("━━━━━━━━━━━━━━━━━━━━━━━━━━━━");
    linfo!("  TG WS Proxy запущен");
    linfo!("  Target DC IPs:");
    let mut dcs: Vec<i32> = dc_opt_map.keys().copied().collect();
    dcs.sort();
    for dc in dcs {
        if let Some(ip) = dc_opt_map.get(&dc) {
            linfo!("    DC{}: {}", dc, ip);
        }
    }
    if CFPROXY_ENABLED.load(Ordering::Relaxed) {
        linfo!("  CF proxy:      enabled");
    }
    if !CF_WORKER_DOMAINS.read().is_empty() {
        linfo!(
            "  CF worker:     enabled ({})",
            CF_WORKER_DOMAINS.read().join(", ")
        );
    }
    if DISABLE_SECURE.load(Ordering::Relaxed) {
        linfo!("  No secure:     enabled (port 80 for CF proxy/worker)");
    }
    if !FAKE_TLS_DOMAIN.read().is_empty() {
        linfo!("  Fake TLS:      {}", FAKE_TLS_DOMAIN.read().clone());
    }

    let cancel_stats = cancel_root.clone();
    background.spawn(async move {
        let mut interval = tokio::time::interval(Duration::from_secs(60));
        interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        interval.tick().await;
        loop {
            tokio::select! {
                _ = cancel_stats.cancelled() => return,
                _ = interval.tick() => {
                    linfo!(" {}", STATS.summary_ru());
                }
            }
        }
    });

    let mut clients = JoinSet::new();
    accepting.store(true, Ordering::Release);
    loop {
        tokio::select! {
            biased;
            _ = cancel_root.cancelled() => {
                break;
            }
            Some(complete) = refresh.recv() => {
                if complete.is_closed() {
                    continue;
                }
                accepting.store(false, Ordering::Release);
                network.cancel.cancel();
                clients.shutdown().await;
                warmup.shutdown().await;
                network.pools.close_for_network_change().await;
                if cancel_root.is_cancelled() {
                    break;
                }

                crate::cfproxy::clear_doh_cache();
                TCP_BACKOFF.lock().clear();
                set_ws_pool_fronting_first(false);
                STATS.clear_upstream_route();

                network = network.next(&cancel_root);
                *current_network.lock() = network.clone();
                warmup.spawn(warmup_pools(network.pools.clone()));
                accepting.store(true, Ordering::Release);
                linfo!("Refreshed proxy connections after Android network change");
                let _ = complete.send(());
            }
            _=clients.join_next(),if !clients.is_empty()=>{},
            accept = listener.accept(), if clients.len() < MAX_CLIENTS => {
                match accept {
                    Ok((conn, _)) => {
                        let p = network.pools.clone();
                        let cancel = network.cancel.child_token();
                        clients.spawn(async move {
                            tokio::select! { biased; _=cancel.cancelled()=>{}, _=handle_client(p,conn,cancel.clone())=>{} }
                        });
                    }
                    Err(error) => {
                        accepting.store(false, Ordering::Release);
                        lwarn!("Listener accept failed: {}",error);
                        tokio::select!{_=cancel_root.cancelled()=>break,_=tokio::time::sleep(Duration::from_secs(1))=>{}}
                        accepting.store(true, Ordering::Release);
                    }
                }
            }
        }
    }

    accepting.store(false, Ordering::Release);
    drop(listener);
    cancel_root.cancel();
    while clients.join_next().await.is_some() {}
    warmup.shutdown().await;
    background.shutdown().await;
    network.pools.close_all().await;
    Ok(())
}

pub fn parse_cidr_pool(cidrs_str: &str) -> HashMap<i32, String> {
    let mut result = HashMap::new();
    if cidrs_str.trim().is_empty() {
        result.insert(2, "149.154.167.220".to_string());
        result.insert(4, "149.154.167.220".to_string());
        return result;
    }
    for pair in cidrs_str.split(',') {
        let parts: Vec<&str> = pair.split(':').collect();
        if parts.len() == 2 {
            let dc_raw = parts[0].trim();
            let ip_raw = parts[1].trim();
            if let Ok(dc) = dc_raw.parse::<i32>() {
                if !ip_raw.is_empty() {
                    if let Ok(ip) = ip_raw.parse::<std::net::IpAddr>() {
                        result.insert(dc, ip.to_string());
                    }
                }
            }
        }
    }
    result
}

#[cfg(test)]
mod fallback_regression_tests {
    use super::*;

    async fn wait_until(mut ready: impl AsyncFnMut() -> bool) {
        tokio::time::timeout(Duration::from_secs(2), async {
            while !ready().await {
                tokio::time::sleep(Duration::from_millis(1)).await;
            }
        })
        .await
        .unwrap();
    }

    fn worker_pool(
        results: Vec<Option<(RawWebSocket, String)>>,
    ) -> (CfWorkerPool, Arc<std::sync::atomic::AtomicUsize>) {
        let mut pool = CfWorkerPool::new(CancellationToken::new());
        pool.timing.check_interval = Duration::from_millis(5);
        pool.timing.backoff_initial = 0.03;
        let results = Arc::new(Mutex::new(VecDeque::from(results)));
        let calls = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        pool.connector = Some(Arc::new({
            let calls = calls.clone();
            move || {
                let results = results.clone();
                let calls = calls.clone();
                Box::pin(async move {
                    calls.fetch_add(1, Ordering::Relaxed);
                    results.lock().await.pop_front().flatten()
                })
            }
        }));
        (pool, calls)
    }

    #[test]
    fn worker_refill_backoff_is_exponential_capped_and_overflow_safe() {
        let mut state = CfRefillBackoff::default();
        for (index, expected) in [
            1., 2., 4., 8., 16., 32., 64., 128., 256., 512., 1024., 2048., 3600., 3600.,
        ]
        .into_iter()
        .enumerate()
        {
            assert_eq!(state.failed(100., 1., 3600.), expected);
            assert_eq!(state.retry_at, 100. + expected);
            assert_eq!(state.failures as usize, index + 1);
        }
        state.failures = u32::MAX;
        assert_eq!(state.failed(100., 1., 3600.), 3600.);
    }

    #[tokio::test]
    async fn failed_worker_warmup_recovers_without_client_requests() {
        let (ready, _peer) = crate::ws::test_socket().await;
        let (pool, calls) = worker_pool(vec![None, Some((ready, "worker.example".into()))]);
        let pool = Arc::new(pool);
        pool.refill_now(2, "192.0.2.2".into(), vec!["worker.example".into()])
            .await;
        wait_until(async || {
            pool.idle
                .lock()
                .await
                .get(&2)
                .is_some_and(|bucket| !bucket.is_empty())
        })
        .await;
        assert_eq!(calls.load(Ordering::Relaxed), 2);
        assert!(pool.refill_failures.lock().await.is_empty());
        pool.reset().await;
        assert!(pool.rotating.lock().await.is_empty());
        assert!(pool.refilling.lock().await.is_empty());
    }

    #[tokio::test]
    async fn worker_rotation_replaces_expired_idle_socket_without_clients() {
        let (stale, mut old_peer) = crate::ws::test_socket().await;
        let (ready, _new_peer) = crate::ws::test_socket().await;
        let (mut pool, calls) = worker_pool(vec![Some((ready, "worker.example".into()))]);
        pool.timing.max_age = 0.05;
        pool.idle.get_mut().insert(
            2,
            VecDeque::from([CfWorkerEntry {
                ws: stale,
                created: now_monotonic(),
                worker_domain: "worker.example".into(),
            }]),
        );
        let pool = Arc::new(pool);
        pool.refill_now(2, "192.0.2.2".into(), vec!["worker.example".into()])
            .await;
        wait_until(async || {
            calls.load(Ordering::Relaxed) == 1
                && pool
                    .idle
                    .lock()
                    .await
                    .get(&2)
                    .is_some_and(|bucket| !bucket.is_empty())
        })
        .await;
        let mut bytes = Vec::new();
        tokio::time::timeout(Duration::from_secs(1), old_peer.read_to_end(&mut bytes))
            .await
            .unwrap()
            .unwrap();
        pool.reset().await;
    }

    #[tokio::test]
    async fn worker_misses_respect_backoff_and_reset_cancels_retry() {
        let (mut pool, calls) = worker_pool(vec![]);
        pool.timing.backoff_initial = 0.1;
        let pool = Arc::new(pool);
        for _ in 0..10 {
            assert!(pool
                .get(2, "192.0.2.2".into(), vec!["worker.example".into()])
                .await
                .is_none());
        }
        wait_until(async || !pool.refill_failures.lock().await.is_empty()).await;
        for _ in 0..10 {
            assert!(pool
                .get(2, "192.0.2.2".into(), vec!["worker.example".into()])
                .await
                .is_none());
        }
        assert_eq!(calls.load(Ordering::Relaxed), 1);
        pool.reset().await;
        tokio::time::sleep(Duration::from_millis(120)).await;
        assert_eq!(calls.load(Ordering::Relaxed), 1);
        assert!(pool.rotating.lock().await.is_empty());
        assert!(pool.refilling.lock().await.is_empty());
        assert!(pool.refill_failures.lock().await.is_empty());
    }

    #[tokio::test]
    async fn worker_miss_replaces_eof_and_closed_sockets_and_empty_domains_disable_pool() {
        for closed in [false, true] {
            let (stale, peer) = crate::ws::test_socket().await;
            if closed {
                stale.closed.store(true, Ordering::Relaxed);
            }
            drop(peer);
            let (ready, _peer) = crate::ws::test_socket().await;
            let (mut pool, calls) = worker_pool(vec![Some((ready, "worker.example".into()))]);
            pool.idle.get_mut().insert(
                2,
                VecDeque::from([CfWorkerEntry {
                    ws: stale,
                    created: now_monotonic(),
                    worker_domain: "worker.example".into(),
                }]),
            );
            let pool = Arc::new(pool);
            assert!(pool.get(2, "192.0.2.2".into(), vec![]).await.is_none());
            assert_eq!(calls.load(Ordering::Relaxed), 0);
            tokio::time::sleep(Duration::from_millis(5)).await;
            assert!(pool
                .get(2, "192.0.2.2".into(), vec!["worker.example".into()])
                .await
                .is_none());
            wait_until(async || {
                pool.idle
                    .lock()
                    .await
                    .get(&2)
                    .is_some_and(|bucket| !bucket.is_empty())
            })
            .await;
            assert_eq!(calls.load(Ordering::Relaxed), 1);
            pool.reset().await;
        }
    }

    #[tokio::test]
    async fn proxy_header_is_bounded_and_does_not_consume_the_handshake() {
        let mut reader = &b"PROXY UNKNOWN\r\nhandshake"[..];
        assert!(read_proxy_protocol_line(&mut reader).await);
        assert_eq!(reader, b"handshake");

        let mut exact = b"PROXY UNKNOWN ".to_vec();
        exact.resize(PROXY_HEADER_LIMIT - 1, b'x');
        exact.push(b'\n');
        assert!(read_proxy_protocol_line(&mut exact.as_slice()).await);
        exact.insert(14, b'x');
        assert!(!read_proxy_protocol_line(&mut exact.as_slice()).await);

        let mut truncated = &b"PROXY UNKNOWN"[..];
        assert!(!read_proxy_protocol_line(&mut truncated).await);
        let mut other = &b"invalid header\n"[..];
        assert!(!read_proxy_protocol_line(&mut other).await);
    }

    #[tokio::test]
    async fn invalid_handshake_drain_stops_at_byte_limit_and_handles_eof() {
        let bytes = vec![0u8; BAD_HANDSHAKE_DRAIN_LIMIT + 10];
        let mut reader = bytes.as_slice();
        drain_bad_handshake(&mut reader).await.unwrap();
        assert_eq!(reader.len(), 10);
        let mut reader = &b"short"[..];
        drain_bad_handshake(&mut reader).await.unwrap();
        assert!(reader.is_empty());
        let (mut stalled, _peer) = tokio::io::duplex(16);
        assert!(
            tokio::time::timeout(Duration::from_millis(20), drain_bad_handshake(&mut stalled))
                .await
                .is_err()
        );
    }
    #[test]
    fn tcp_attempt_is_unique_and_failure_backs_off() {
        let dst = "192.0.2.123";
        let attempt = TcpAttempt::begin(dst, 443).unwrap();
        assert!(matches!(
            TcpAttempt::begin(dst, 443),
            Err(TcpSetupError::AlreadyConnecting)
        ));
        attempt.failed();
        drop(attempt);
        assert!(matches!(
            TcpAttempt::begin(dst, 443),
            Err(TcpSetupError::Unavailable)
        ));
        let key = (dst.to_string(), 443);
        let state = TCP_BACKOFF.lock();
        let entry = state.get(&key).unwrap();
        assert_eq!(entry.failures, 1);
        assert!(entry.retry_after - now_monotonic() > 29.0);
        drop(state);
        TCP_BACKOFF.lock().remove(&key);
        drop(TcpAttempt::begin(dst, 443).unwrap());
        TcpAttempt::begin(dst, 443).unwrap().success();
        assert!(!TCP_BACKOFF.lock().contains_key(&key));
        let next = TcpAttempt::begin(dst, 443).unwrap();
        assert!(matches!(
            TcpAttempt::begin(dst, 443),
            Err(TcpSetupError::AlreadyConnecting)
        ));
        next.success();
    }
    #[test]
    fn empty_android_override_uses_upstream_default_redirects() {
        let redirects = parse_cidr_pool("");
        assert_eq!(redirects.get(&2).unwrap(), "149.154.167.220");
        assert_eq!(redirects.get(&4).unwrap(), "149.154.167.220");
    }

    #[tokio::test]
    async fn client_disconnect_cancels_setup_and_buffered_data_survives_setup() {
        let (client, peer) = tokio::io::duplex(64);
        let mut reader = BufReader::with_capacity(1, client);
        drop(peer);
        assert_eq!(
            during_client_setup(&mut reader, std::future::pending::<()>()).await,
            None
        );

        let (client, mut peer) = tokio::io::duplex(64);
        let mut reader = BufReader::with_capacity(1, client);
        peer.write_all(b"first packet").await.unwrap();
        peer.shutdown().await.unwrap();
        assert_eq!(
            during_client_setup(&mut reader, async { 42 }).await,
            Some(42)
        );
        let mut payload = Vec::new();
        reader.read_to_end(&mut payload).await.unwrap();
        assert_eq!(payload, b"first packet");
    }

    #[tokio::test]
    async fn tcp_fallback_records_route_only_after_successful_setup() {
        const INIT: &[u8] = b"native-init";

        tokio::time::timeout(Duration::from_secs(5), async {
            let observation = || {
                let summary = STATS.summary();
                summary
                    .rsplit_once(" upstream_route=")
                    .unwrap()
                    .1
                    .to_owned()
            };
            let attempt = async |port| {
                let (reader, _client) = tokio::io::duplex(64);
                connect_tcp_fallback(
                    &mut BufReader::new(reader),
                    "127.0.0.1",
                    port,
                    INIT,
                    "local route test",
                )
                .await
            };

            // Keep this port reserved with no listener so the connect is refused.
            let refused = tokio::net::TcpSocket::new_v4().unwrap();
            refused.bind("127.0.0.1:0".parse().unwrap()).unwrap();
            let before = observation();
            assert!(matches!(
                attempt(refused.local_addr().unwrap().port()).await,
                Err(TcpSetupError::Unavailable)
            ));
            assert_eq!(observation(), before);

            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let port = listener.local_addr().unwrap().port();
            let (established, received) = tokio::join!(attempt(port), async {
                let (mut upstream, _) = listener.accept().await.unwrap();
                let mut received = [0; INIT.len()];
                upstream.read_exact(&mut received).await.unwrap();
                received
            });
            assert!(established.is_ok());
            assert_eq!(received.as_slice(), INIT);
            let timestamp = observation()
                .strip_prefix("telegram_tcp upstream_at_ms=")
                .expect("the established TCP route should be visible")
                .parse::<u64>()
                .unwrap();
            assert!(timestamp > 0);
        })
        .await
        .expect("both loopback TCP attempts should finish promptly");
    }

    #[tokio::test]
    async fn worker_failures_pause_domains_and_refill_waits_for_the_earliest_retry() {
        fn rejection(status_code: i32) -> WsError {
            WsError::Handshake(WsHandshakeError {
                status_code,
                status_line: String::new(),
                headers: HashMap::new(),
                location: String::new(),
            })
        }

        let (pool, calls) = worker_pool(vec![]);
        let pool = Arc::new(pool);
        let domains = vec![
            "limited.example".to_owned(),
            "unavailable.example".to_owned(),
        ];
        pool.report_failure(&domains[0], &rejection(403)).await;
        assert_eq!(pool.available_domains(&domains).await.len(), 2);
        pool.report_failure(&domains[0], &rejection(429)).await;
        pool.report_failure(&domains[1], &rejection(503)).await;
        assert!(pool.available_domains(&domains).await.is_empty());
        let now = now_monotonic();
        let exhausted = pool.exhausted_until.lock().await.clone();
        assert!(exhausted[&domains[0]] > now);
        assert!((exhausted[&domains[1]] - now - 60.0).abs() < 1.0);
        let earliest = exhausted.values().copied().reduce(f64::min);
        assert_eq!(pool.next_worker_retry(&domains, now).await, earliest);
        pool.refill_now(2, "192.0.2.2".into(), domains.clone())
            .await;
        assert!(pool.refilling.lock().await.is_empty());
        assert_eq!(calls.load(Ordering::Relaxed), 0);
        pool.reset().await;
        assert_eq!(pool.available_domains(&domains).await.len(), 2);
    }
}
