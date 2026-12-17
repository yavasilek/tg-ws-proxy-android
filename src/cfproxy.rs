use crate::config::*;
use crate::ws::{is_http_status_error, ws_connect_detailed, RawWebSocket, WsConnectError, WsError};
use crate::{ldebug, lerror, linfo, lwarn};
use serde::Deserialize;
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant, SystemTime};
use tokio::sync::Semaphore;

use once_cell::sync::Lazy;
static CFPROXY_SEM: Lazy<Semaphore> = Lazy::new(|| Semaphore::new(CFPROXY_GLOBAL_PARALLEL));

// ---------------------------------------------------------------------------
// Domain decoding
// ---------------------------------------------------------------------------

pub fn decode_cf_domain(s: &str) -> String {
    if !s.ends_with(".com") {
        return s.to_string();
    }
    let suffix = ".co.uk";
    let p = &s[..s.len() - 4];
    let mut n = 0i32;
    for c in p.chars() {
        if (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') {
            n += 1;
        }
    }
    let mut result: Vec<u8> = Vec::new();
    for &c in p.as_bytes() {
        if c >= b'a' && c <= b'z' {
            let v = (((c - b'a') as i32 - n % 26 + 26) % 26) as u8 + b'a';
            result.push(v);
        } else if c >= b'A' && c <= b'Z' {
            let v = (((c - b'A') as i32 - n % 26 + 26) % 26) as u8 + b'A';
            result.push(v);
        } else {
            result.push(c);
        }
    }
    let mut out = String::from_utf8_lossy(&result).to_string();
    out.push_str(suffix);
    out
}

pub fn normalize_cf_domain(s: &str) -> String {
    let mut decoded = decode_cf_domain(s.trim()).trim().to_lowercase();
    while decoded.ends_with('.') {
        decoded.pop();
    }
    if decoded.is_empty() || !decoded.ends_with(".co.uk") {
        return String::new();
    }
    decoded
}

pub fn default_cfproxy_domains() -> Vec<String> {
    let mut domains = Vec::with_capacity(CFPROXY_ENC.len());
    for enc in CFPROXY_ENC {
        let d = normalize_cf_domain(enc);
        if !d.is_empty() {
            domains.push(d);
        }
    }
    domains
}

pub fn merge_cfproxy_domains(lists: &[Vec<String>]) -> Vec<String> {
    let mut seen = std::collections::HashSet::new();
    let mut merged = Vec::new();
    for list in lists {
        for raw in list {
            let d = normalize_cf_domain(raw);
            if d.is_empty() || seen.contains(&d) {
                continue;
            }
            // Дополнительно валидируем как в _normalize_domain_pool оригинала.
            if !crate::config::is_valid_domain(&d) {
                continue;
            }
            seen.insert(d.clone());
            merged.push(d);
        }
    }
    merged
}

// ---------------------------------------------------------------------------
// 429 cooldown logic
// ---------------------------------------------------------------------------

pub fn clear_cfproxy_429_cooldowns() {
    CFPROXY_429.write().clear();
}

pub fn clear_cfproxy_429_cooldown(domain: &str) {
    let d = normalize_cf_domain(domain);
    if d.is_empty() {
        return;
    }
    // An earlier request may succeed after another connection received a 429.
    let now = Instant::now();
    let is_expired = |state: &Cfproxy429State| state.until.is_some_and(|until| until <= now);
    let expired = CFPROXY_429.read().get(&d).is_some_and(is_expired);
    if expired {
        let mut map = CFPROXY_429.write();
        if map.get(&d).is_some_and(is_expired) {
            map.remove(&d);
        }
    }
}

fn retry_after_delay(header: Option<&str>, now: SystemTime) -> Option<Duration> {
    let header = header?.trim();
    let delay = if !header.is_empty() && header.bytes().all(|byte| byte.is_ascii_digit()) {
        Duration::from_secs(header.parse().unwrap_or(u64::MAX))
    } else {
        httpdate::parse_http_date(header).ok()?.duration_since(now).ok()?
    };
    (!delay.is_zero()).then(|| delay.min(CFPROXY_429_MAX_COOLDOWN))
}

fn advance_cfproxy_429_cooldown(
    state: &mut Cfproxy429State,
    now: Instant,
    retry_after: Option<Duration>,
) -> Instant {
    if let Some(until) = state.until.filter(|until| *until > now) {
        // Responses already in flight count as one rate-limit episode. An
        // explicit longer Retry-After still extends the shared deadline.
        let until = retry_after.map_or(until, |delay| until.max(now + delay));
        state.until = Some(until);
        return until;
    }
    if state.until.is_none_or(|until| now.saturating_duration_since(until) > CFPROXY_429_MAX_COOLDOWN) {
        state.strikes = 0;
    }
    let delay = retry_after.unwrap_or_else(|| {
        let mut delay = CFPROXY_429_COOLDOWN;
        for _ in 0..state.strikes {
            delay = (delay * 2).min(CFPROXY_429_MAX_COOLDOWN);
            if delay == CFPROXY_429_MAX_COOLDOWN {
                break;
            }
        }
        delay
    });
    let until = now + delay;
    state.until = Some(until);
    state.strikes = state.strikes.saturating_add(1);
    until
}

pub fn mark_cfproxy_429_cooldown(domain: &str, err: &WsError) {
    let header = err.handshake()
        .and_then(|handshake| handshake.headers.get("retry-after"))
        .map(String::as_str);
    mark_cfproxy_429_from_header(domain, header);
}

pub(crate) fn mark_cfproxy_429_from_header(domain: &str, retry_after: Option<&str>) {
    let d = normalize_cf_domain(domain);
    if d.is_empty() {
        return;
    }
    let retry_after = retry_after_delay(retry_after, SystemTime::now());
    let mut map = CFPROXY_429.write();
    let state = map.entry(d.clone()).or_default();
    let previous = state.until;
    let now = Instant::now();
    let until = advance_cfproxy_429_cooldown(state, now, retry_after);
    drop(map);
    if previous != Some(until) {
        ldebug!(
            " CF cooldown {}: {:.0}s after 429",
            d,
            until.saturating_duration_since(now).as_secs_f64().ceil()
        );
    }
}

pub fn cfproxy_429_cooldown_remaining(domain: &str) -> Duration {
    let domain = normalize_cf_domain(domain);
    CFPROXY_429.read()
        .get(&domain)
        .and_then(|state| state.until)
        .map(|until| until.saturating_duration_since(Instant::now()))
        .unwrap_or_default()
}

pub async fn acquire_cfproxy_attempt_slot() -> Option<tokio::sync::SemaphorePermit<'static>> {
    CFPROXY_SEM.acquire().await.ok()
}

// ---------------------------------------------------------------------------
// Cache files
// ---------------------------------------------------------------------------

fn cfproxy_cache_path() -> Option<PathBuf> {
    let dir = CFPROXY.read().cache_dir.trim().to_string();
    if dir.is_empty() {
        return None;
    }
    Some(PathBuf::from(dir).join(CFPROXY_CACHE_FILE_NAME))
}

// Активный домен больше не сохраняется в отдельный файл. Балансер работает в памяти.

fn load_cfproxy_domains_from_cache() -> Vec<String> {
    let path = match cfproxy_cache_path() {
        Some(p) => p,
        None => return Vec::new(),
    };
    let data = match std::fs::read_to_string(&path) {
        Ok(d) => d,
        Err(_) => return Vec::new(),
    };
    let list: Vec<String> = data.split('\n').map(|s| s.to_string()).collect();
    merge_cfproxy_domains(&[list])
}

fn save_cfproxy_domains_to_cache(domains: &[String]) {
    let path = match cfproxy_cache_path() {
        Some(p) => p,
        None => return,
    };
    if domains.is_empty() {
        return;
    }
    if let Some(parent) = path.parent() {
        if let Err(e) = std::fs::create_dir_all(parent) {
            ldebug!(" CF: кеш создать не удалось: {}", e);
            return;
        }
    }
    let data = domains.join("\n");
    if let Err(e) = std::fs::write(&path, data) {
        ldebug!(" CF: кеш сохранить не удалось: {}", e);
    }
}

fn should_refresh_cfproxy_domains() -> bool {
    let path = match cfproxy_cache_path() {
        Some(p) => p,
        None => return true,
    };
    let meta = match std::fs::metadata(&path) {
        Ok(m) => m,
        Err(_) => return true,
    };
    let modified = match meta.modified() {
        Ok(t) => t,
        Err(_) => return true,
    };
    match modified.elapsed() {
        Ok(elapsed) => elapsed >= CFPROXY_REFRESH_INTERVAL,
        Err(_) => true,
    }
}

pub fn init_cfproxy_domains() {
    let defaults = default_cfproxy_domains();
    let cached = load_cfproxy_domains_from_cache();

    let mut cfg = CFPROXY.write();
    let user_domains = coerce_domain_list_str(&cfg.user_domain);
    if !user_domains.is_empty() {
        cfg.domains = user_domains;
        crate::balancer::BALANCER
            .write()
            .update_domains_list(&cfg.domains);
        return;
    }

    if !cached.is_empty() {
        let n = cached.len();
        cfg.domains = merge_cfproxy_domains(&[cached, defaults]);
        crate::balancer::BALANCER
            .write()
            .update_domains_list(&cfg.domains);
        drop(cfg);
        linfo!(" CF: кеш доменов загружен ({} шт.)", n);
    } else {
        cfg.domains = defaults;
        crate::balancer::BALANCER
            .write()
            .update_domains_list(&cfg.domains);
    }
}

pub async fn refresh_cfproxy_domains() {
    // Порт proxy/config.py::start_cfproxy_domain_refresh: сначала пробуем
    // обновить сразу (до 3 попыток), затем раз в час фоновым таском.
    // На мобиле уважаем свежесть дискового кеша для первой попытки.
    if should_refresh_cfproxy_domains() {
        for _ in 0..3 {
            if try_refresh_cfproxy_domains().await {
                break;
            }
            tokio::time::sleep(Duration::from_secs(10)).await;
        }
        if CFPROXY.read().domains.is_empty() {
            ldebug!(" CF: обновить список доменов не удалось, остаюсь на кеше/встроенном списке");
        }
    } else {
        ldebug!(" CF: кеш свежий, откладываю обновление списка на час");
    }
    loop {
        tokio::time::sleep(CFPROXY_REFRESH_INTERVAL).await;
        try_refresh_cfproxy_domains().await;
    }
}

pub async fn try_refresh_cfproxy_domains() -> bool {
    let has_user = !CFPROXY.read().user_domain.is_empty();
    if has_user {
        return true;
    }

    let client = match reqwest::Client::builder()
        .timeout(Duration::from_secs(10))
        .build()
    {
        Ok(c) => c,
        Err(_) => return false,
    };

    // Cache-buster как в оригинале ("?" + 7 случайных букв), UA tg-ws-proxy.
    let nonce: String = {
        use rand::Rng;
        let mut rng = rand::thread_rng();
        (0..7).map(|_| rng.gen_range(b'a'..=b'z') as char).collect()
    };
    let url = format!("{}?{}", CFPROXY_DOMAINS_URL, nonce);
    let resp = match client
        .get(&url)
        .header("User-Agent", "tg-ws-proxy")
        .send()
        .await
    {
        Ok(r) => r,
        Err(e) => {
            ldebug!(" CF: GitHub недоступен: {}", e);
            return false;
        }
    };
    if resp.status().as_u16() != 200 {
        ldebug!(" CF: GitHub вернул {}", resp.status().as_u16());
        return false;
    }
    let body = match resp.text().await {
        Ok(b) => b,
        Err(e) => {
            ldebug!(" CF: список доменов прочитать не удалось: {}", e);
            return false;
        }
    };

    let mut fetched_raw = Vec::new();
    for line in body.lines() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        fetched_raw.push(line.to_string());
    }

    // Валидация пула как в оригинале: минимум CFPROXY_MIN_VALID_DOMAINS
    // валидных доменов, иначе игнорируем payload и остаёмся на текущем пуле.
    let decoded: Vec<String> = fetched_raw.iter().map(|d| normalize_cf_domain(d)).collect();
    let pool = normalize_domain_pool(&decoded);
    if pool.len() >= CFPROXY_MIN_VALID_DOMAINS {
        let merged = merge_cfproxy_domains(&[pool.clone(), default_cfproxy_domains()]);
        {
            let mut cfg = CFPROXY.write();
            if !cfg.user_domain.is_empty() {
                return true;
            }
            cfg.domains = merged.clone();
            crate::balancer::BALANCER
                .write()
                .update_domains_list(&cfg.domains);
        }
        save_cfproxy_domains_to_cache(&merged);
        linfo!(" CF: список доменов обновлен ({} шт.)", pool.len());
        return true;
    }

    if !fetched_raw.is_empty() {
        lwarn!(
            " CF: игнорирую список доменов (total={}, valid={}, need>={}); остаюсь на текущем пуле",
            fetched_raw.len(),
            pool.len(),
            CFPROXY_MIN_VALID_DOMAINS
        );
    } else {
        ldebug!(" CF: обновить список доменов не удалось (пустой ответ), остаюсь на кеше/встроенном списке");
    }
    false
}

// ---------------------------------------------------------------------------
// DNS over HTTPS (DoH) resolve
// ---------------------------------------------------------------------------

#[derive(Deserialize)]
struct DohAnswer {
    #[serde(rename = "data")]
    data: String,
    #[serde(rename = "type")]
    type_: i32,
}
#[derive(Deserialize)]
struct DohResponse {
    #[serde(rename = "Answer", default)]
    answer: Vec<DohAnswer>,
}

static DOH_CACHE: Lazy<parking_lot::RwLock<std::collections::HashMap<String, (String, Instant)>>> =
    Lazy::new(|| parking_lot::RwLock::new(std::collections::HashMap::new()));

pub(crate) fn clear_doh_cache() {
    DOH_CACHE.write().clear();
}

fn pick_preferred_ip(candidates: &[String]) -> String {
    let mut fallback_v6 = String::new();
    for c in candidates {
        let c = c.trim();
        if let Ok(ip) = c.parse::<std::net::IpAddr>() {
            match ip {
                std::net::IpAddr::V4(v4) => return v4.to_string(),
                std::net::IpAddr::V6(v6) => {
                    if fallback_v6.is_empty() {
                        fallback_v6 = v6.to_string();
                    }
                }
            }
        }
    }
    fallback_v6
}

pub async fn resolve_doh(domain: &str) -> Option<String> {
    if let Some((ip, exp)) = DOH_CACHE.read().get(domain).cloned() {
        if Instant::now() < exp {
            return Some(ip);
        }
    }

    let endpoints = [
        "https://cloudflare-dns.com/dns-query",
        "https://dns.google/dns-query",
        "https://dns.quad9.net/dns-query",
        "https://dns.adguard-dns.com/dns-query",
    ];

    let client = reqwest::Client::builder()
        .timeout(Duration::from_millis(1500))
        .build()
        .ok()?;

    let mut tasks = tokio::task::JoinSet::new();

    for u in endpoints {
        let client = client.clone();
        let domain = domain.to_string();
        tasks.spawn(async move {
            let response = client
                .get(u)
                .query(&[("name", domain.as_str()), ("type", "A")])
                .header("Accept", "application/dns-json")
                .send()
                .await
                .ok()?
                .error_for_status()
                .ok()?;
            response.json::<DohResponse>().await.ok()?.answer.into_iter()
                .find(|answer| answer.type_ == 1 && answer.data.parse::<std::net::Ipv4Addr>().is_ok())
                .map(|answer| answer.data)
        });
    }

    // UDP-резолв через системный resolver как дополнительный кандидат
    {
        let domain = domain.to_owned();
        tasks.spawn(async move {
            let addrs = tokio::net::lookup_host((domain.as_str(), 443)).await.ok()?;
            let ips: Vec<String> = addrs.map(|address| address.ip().to_string()).collect();
            let preferred = pick_preferred_ip(&ips);
            (!preferred.is_empty()).then_some(preferred)
        });
    }

    let final_ip = tokio::time::timeout(Duration::from_millis(1500), async {
        while let Some(result) = tasks.join_next().await {
            if let Ok(Some(ip)) = result {
                return Some(ip);
            }
        }
        None
    })
    .await
    .ok()
    .flatten();
    tasks.shutdown().await;

    if let Some(ip) = &final_ip {
        DOH_CACHE.write().insert(
            domain.to_string(),
            (ip.clone(), Instant::now() + Duration::from_secs(300)),
        );
    }

    final_ip
}

// ---------------------------------------------------------------------------
// cfConnectDomain
// ---------------------------------------------------------------------------

const CF_TIMEOUT_COOLDOWN: Duration = Duration::from_secs(30);
const CF_EARLY_RETRY_MIN_AGE: Duration = Duration::from_secs(5);
const CF_EARLY_RETRY_DIAL_TIMEOUT: Duration = Duration::from_secs(2);
const CF_EARLY_RETRY_BUDGET: Duration = Duration::from_secs(6);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum CfPauseReason {
    Timeout,
    TransportError,
}

#[derive(Clone, Copy)]
struct CfTransportPause {
    until: Instant,
    reason: CfPauseReason,
}

#[derive(Default)]
struct CfPortHealth {
    pause: Option<CfTransportPause>,
    early_blocked_until: Option<Instant>,
}

impl CfPortHealth {
    fn is_live(&self, now: Instant) -> bool {
        self.pause.is_some_and(|pause| pause.until > now)
            || self.early_blocked_until.is_some_and(|until| until > now)
    }
}

// Kept in ProxyPools so Android's network recovery starts a fresh TLS preference.
pub(crate) struct CfPort80Fallback {
    enabled: bool,
    prefer_port80: AtomicBool,
    probe: tokio::sync::Mutex<()>,
    port_health: parking_lot::Mutex<HashMap<String, [CfPortHealth; 2]>>,
    early_retry_after: tokio::sync::Mutex<Option<Instant>>,
}

impl CfPort80Fallback {
    pub(crate) fn new(enabled: bool) -> Self {
        Self {
            enabled,
            prefer_port80: AtomicBool::new(false),
            probe: tokio::sync::Mutex::new(()),
            port_health: parking_lot::Mutex::new(HashMap::new()),
            early_retry_after: tokio::sync::Mutex::new(None),
        }
    }

    pub(crate) fn use_tls(&self) -> bool {
        !DISABLE_SECURE.load(Ordering::Relaxed) && !self.prefer_port80.load(Ordering::Relaxed)
    }

    pub(crate) fn is_cooling(&self, base: &str, secure: bool) -> bool {
        self.pause_reason(base, secure).is_some()
    }

    fn pause_reason(&self, base: &str, secure: bool) -> Option<CfPauseReason> {
        let now = Instant::now();
        self.port_health
            .lock()
            .get(base)
            .and_then(|ports| ports[usize::from(secure)].pause)
            .filter(|pause| pause.until > now)
            .map(|pause| pause.reason)
    }

    fn cool_after(&self, base: &str, secure: bool, reason: CfPauseReason) {
        let now = Instant::now();
        let mut health = self.port_health.lock();
        health.retain(|_, ports| ports.iter().any(|port| port.is_live(now)));
        let port = &mut health.entry(base.to_owned()).or_default()[usize::from(secure)];
        if reason == CfPauseReason::Timeout
            && port.early_blocked_until.is_some_and(|until| until > now)
        {
            return;
        }
        let active = &mut port.pause;
        if active.is_none_or(|pause| pause.until <= now) {
            *active = Some(CfTransportPause { until: now + CF_TIMEOUT_COOLDOWN, reason });
            ldebug!(" CF {} port={} {:?} cooldown 30s", base, if secure { 443 } else { 80 }, reason);
        } else if reason == CfPauseReason::TransportError {
            // A concurrent definitive error must not leave a timeout that permits a downgrade.
            if let Some(pause) = active {
                pause.reason = reason;
            }
        }
    }

    fn record_http_denial(&self, base: &str, secure: bool) {
        let now = Instant::now();
        let mut health = self.port_health.lock();
        health.retain(|_, ports| ports.iter().any(|port| port.is_live(now)));
        let port = &mut health.entry(base.to_owned()).or_default()[usize::from(secure)];
        port.pause = None;
        port.early_blocked_until = Some(now + CF_TIMEOUT_COOLDOWN);
    }

    pub(crate) fn can_retry_early(&self, base: &str) -> bool {
        self.early_retry_candidate(base, self.use_tls(), Instant::now())
    }

    fn early_retry_candidate(&self, base: &str, secure: bool, now: Instant) -> bool {
        self.port_health.lock().get(base).is_some_and(|ports| {
            let port = &ports[usize::from(secure)];
            !port.early_blocked_until.is_some_and(|until| until > now)
                && port.pause.is_some_and(|pause| {
                    pause.reason == CfPauseReason::Timeout
                        && pause.until > now
                        && pause.until - now <= CF_TIMEOUT_COOLDOWN - CF_EARLY_RETRY_MIN_AGE
                })
        })
    }

    fn try_claim_early_retry(&self, base: &str, secure: bool) -> Option<tokio::sync::MutexGuard<'_, Option<Instant>>> {
        let mut retry_after = self.early_retry_after.try_lock().ok()?;
        let now = Instant::now();
        if retry_after.is_some_and(|until| until > now) || !self.early_retry_candidate(base, secure, now) {
            return None;
        }
        *retry_after = Some(now + CF_TIMEOUT_COOLDOWN);
        Some(retry_after)
    }

    pub(crate) fn remember_transport(&self, secure: bool) {
        if self.enabled && !DISABLE_SECURE.load(Ordering::Relaxed) {
            let prefers_port80 = !secure;
            if self.prefer_port80.swap(prefers_port80, Ordering::Relaxed) != prefers_port80 {
                linfo!(" CF selected port={} for this network", if secure { 443 } else { 80 });
            }
        }
    }
}

pub(crate) struct CfDial {
    pub result: Result<RawWebSocket, WsConnectError>,
    pub via_doh: bool,
    pub only_timeouts: bool,
}

pub(crate) async fn cf_connect_domain(
    base_domain: &str,
    domain: &str,
    path: &str,
    fallback: &CfPort80Fallback,
) -> Option<CfDial> {
    let path = if path.is_empty() { "/apiws" } else { path };
    let first = fallback.use_tls();
    let alternate = fallback.enabled && !DISABLE_SECURE.load(Ordering::Relaxed);
    let mut failed = None;
    for secure in [first, !first].into_iter().take(if alternate { 2 } else { 1 }) {
        if let Some(reason) = fallback.pause_reason(base_domain, secure) {
            if secure == first && reason == CfPauseReason::TransportError {
                break;
            }
            continue;
        }
        let _probe = if !secure && first {
            let Ok(probe) = fallback.probe.try_lock() else { break };
            ldebug!(" CF {} trying port 80 after TLS timeouts", domain);
            Some(probe)
        } else {
            None
        };
        let dial = connect_cf_host(domain, path, CFPROXY_DIAL_PHASE_TIMEOUT, secure).await;
        // Keep the Android rule that downgrading CDN TLS requires timeouts
        // through both DNS routes. A timed-out plain dial can retry with TLS.
        let timed_out = dial.only_timeouts && (!secure || dial.via_doh);
        if !timed_out {
            if let Err(error) = &dial.result {
                if is_http_status_error(&error.cause, 403) {
                    fallback.record_http_denial(base_domain, secure);
                } else if is_immediate_transport_error(&error.cause) {
                    fallback.cool_after(base_domain, secure, CfPauseReason::TransportError);
                }
            }
            return Some(dial);
        }
        fallback.cool_after(base_domain, secure, CfPauseReason::Timeout);
        failed = Some(dial);
    }
    failed
}

pub(crate) async fn cf_connect_domain_early(
    base_domain: &str,
    domain: &str,
    path: &str,
    fallback: &CfPort80Fallback,
) -> Option<CfDial> {
    let _permit = CFPROXY_SEM.try_acquire().ok()?;
    if cfproxy_429_cooldown_remaining(base_domain) > Duration::ZERO {
        return None;
    }
    let secure = fallback.use_tls();
    let _claim = fallback.try_claim_early_retry(base_domain, secure)?;
    let path = if path.is_empty() { "/apiws" } else { path };
    ldebug!(" CF early retry {} port={}", base_domain, if secure { 443 } else { 80 });
    let dial = tokio::time::timeout(
        CF_EARLY_RETRY_BUDGET,
        connect_cf_host(domain, path, CF_EARLY_RETRY_DIAL_TIMEOUT, secure),
    ).await.ok()?;
    match &dial.result {
        Ok(_) => {
            if let Some(ports) = fallback.port_health.lock().get_mut(base_domain) {
                ports[usize::from(secure)].pause = None;
            }
        }
        Err(error) if is_http_status_error(&error.cause, 403) => {
            fallback.record_http_denial(base_domain, secure);
        }
        Err(error) if is_immediate_transport_error(&error.cause) => {
            fallback.cool_after(base_domain, secure, CfPauseReason::TransportError);
        }
        _ => {}
    }
    Some(dial)
}

fn is_immediate_transport_error(error: &WsError) -> bool {
    use std::io::ErrorKind::*;

    matches!(error, WsError::Io(error) if matches!(error.kind(),
        ConnectionRefused | ConnectionReset | ConnectionAborted | BrokenPipe | NotConnected |
        NetworkUnreachable | HostUnreachable | UnexpectedEof
    ))
}

pub(crate) async fn connect_cf_host(
    domain: &str, path: &str, timeout: Duration, secure: bool,
) -> CfDial {
    let first = ws_connect_detailed(domain, domain, path, timeout, None, secure).await;
    let host_error = match first {
        Ok(_) => return CfDial { result: first, via_doh: false, only_timeouts: false },
        Err(ref error) if is_http_status_error(&error.cause, 429) => {
            return CfDial { result: first, via_doh: false, only_timeouts: false };
        }
        Err(e) => e,
    };
    let host_timed_out = host_error.cause.is_timeout();
    let Some(resolved_ip) = resolve_doh(domain).await.filter(|ip| !ip.is_empty()) else {
        return CfDial { result: Err(host_error), via_doh: false, only_timeouts: host_timed_out };
    };
    ldebug!(" CF port={} stage={}: {}; trying DNS fallback", host_error.port,
        host_error.stage, host_error.cause.compact());
    let result = ws_connect_detailed(&resolved_ip, domain, path, timeout, None, secure).await;
    cf_dns_attempt_result(host_error, result)
}

fn cf_dns_attempt_result(
    host_error: WsConnectError,
    result: Result<RawWebSocket, WsConnectError>,
) -> CfDial {
    if is_http_status_error(&host_error.cause, 403)
        && result.as_ref().is_err_and(|error| !is_http_status_error(&error.cause, 429))
    {
        return CfDial { result: Err(host_error), via_doh: false, only_timeouts: false };
    }
    let only_timeouts = host_error.cause.is_timeout()
        && result.as_ref().is_err_and(|error| error.cause.is_timeout());
    CfDial { result, via_doh: true, only_timeouts }
}

pub fn log_cf_conn_error(msg: &str, err: &WsError) {
    if let WsError::Io(e) = err {
        if e.kind() == std::io::ErrorKind::ConnectionReset {
            return;
        }
    }
    if is_http_status_error(err, 429) {
        lwarn!("{}", msg);
    } else {
        lerror!("{}", msg);
    }
}

// активный домен set/save
pub fn set_active_domain_and_save(_chosen: &str) {
    // Больше не используется для файлов. Балансер обновляется внутри proxy.rs
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn retry_after_supports_seconds_and_http_dates() {
        let now = httpdate::parse_http_date("Sun, 06 Nov 1994 08:49:37 GMT").unwrap();
        let expected = Some(Duration::from_secs(120));
        assert_eq!(retry_after_delay(Some(" 120 "), now), expected);
        assert_eq!(retry_after_delay(Some("Sun, 06 Nov 1994 08:51:37 GMT"), now), expected);
        assert_eq!(
            retry_after_delay(Some("184467440737095516160"), now),
            Some(CFPROXY_429_MAX_COOLDOWN)
        );
        for invalid in ["-3", "", "invalid", "Sun, 06 Nov 1994 08:49:36 GMT", "0"] {
            assert_eq!(retry_after_delay(Some(invalid), now), None);
        }
    }

    #[test]
    fn overlapping_rate_limits_extend_only_with_a_later_retry_after() {
        let start = Instant::now();
        let mut state = Cfproxy429State::default();
        let first_deadline = advance_cfproxy_429_cooldown(&mut state, start, None);
        assert_eq!(first_deadline, start + CFPROXY_429_COOLDOWN);
        let later = start + Duration::from_secs(5);
        assert_eq!(advance_cfproxy_429_cooldown(&mut state, later, None), first_deadline);
        assert_eq!(
            advance_cfproxy_429_cooldown(&mut state, later, Some(Duration::from_secs(1))),
            first_deadline
        );
        let extended = advance_cfproxy_429_cooldown(&mut state, later, Some(Duration::from_secs(120)));
        assert_eq!(extended, later + Duration::from_secs(120));
        assert_eq!(state.strikes, 1);
        let second_deadline = advance_cfproxy_429_cooldown(&mut state, extended, None);
        assert_eq!(second_deadline, extended + CFPROXY_429_COOLDOWN * 2);
    }

    #[test]
    fn successful_connections_only_clear_expired_rate_limit_history() {
        let domain = "early-success-quota.co.uk";
        mark_cfproxy_429_from_header(domain, Some("120"));
        clear_cfproxy_429_cooldown("EARLY-SUCCESS-QUOTA.CO.UK.");
        assert!(cfproxy_429_cooldown_remaining(domain) > Duration::from_secs(100));

        CFPROXY_429.write().get_mut(domain).unwrap().until = Some(Instant::now());
        assert_eq!(cfproxy_429_cooldown_remaining(domain), Duration::ZERO);
        assert!(CFPROXY_429.read().contains_key(domain));
        clear_cfproxy_429_cooldown(domain);
        assert!(!CFPROXY_429.read().contains_key(domain));
    }

    #[test]
    fn configured_domain_list_stays_separate_when_proxy_initializes() {
        use crate::balancer::{Balancer, BALANCER};
        use std::ffi::CString;

        let saved_config = {
            let cfg = CFPROXY.read();
            (cfg.user_domain.clone(), cfg.domains.clone(), cfg.active.clone())
        };
        let saved_balancer = std::mem::replace(&mut *BALANCER.write(), Balancer::new());
        let was_enabled = CFPROXY_ENABLED.load(Ordering::Relaxed);
        let input = CString::new("first.co.uk, second.co.uk; FIRST.co.uk third.co.uk").unwrap();
        unsafe { crate::SetCfProxyConfig(1, 0, input.as_ptr()) };

        init_cfproxy_domains();
        let configured = CFPROXY.read().domains.clone();
        let mut available = BALANCER.read().get_domains_for_dc(2);
        available.sort_unstable();

        let mut cfg = CFPROXY.write();
        (cfg.user_domain, cfg.domains, cfg.active) = saved_config;
        *BALANCER.write() = saved_balancer;
        CFPROXY_ENABLED.store(was_enabled, Ordering::Relaxed);

        let expected = ["first.co.uk", "second.co.uk", "third.co.uk"];
        assert_eq!(configured, expected);
        assert_eq!(available, expected);
    }

    #[test]
    fn timeout_cooldown_is_shared_by_base_domain_but_separate_for_each_port() {
        let fallback = CfPort80Fallback::new(true);
        fallback.cool_after("relay.example", true, CfPauseReason::Timeout);
        assert!(fallback.is_cooling("relay.example", true));
        assert!(!fallback.is_cooling("relay.example", false));
        assert!(!fallback.is_cooling("other.example", true));
        assert!(!CfPort80Fallback::new(true).is_cooling("relay.example", true));
        fallback.port_health.lock().get_mut("relay.example").unwrap()[1].pause.as_mut().unwrap().until = Instant::now();
        assert!(!fallback.is_cooling("relay.example", true));
    }

    #[test]
    fn an_immediate_transport_error_does_not_inherit_timeout_policy() {
        use std::io::ErrorKind;

        let fallback = CfPort80Fallback::new(true);
        for kind in [ErrorKind::ConnectionReset, ErrorKind::ConnectionRefused, ErrorKind::NetworkUnreachable] {
            assert!(is_immediate_transport_error(&WsError::Io(kind.into())));
        }
        assert!(!is_immediate_transport_error(&WsError::Timeout));
        assert!(!is_immediate_transport_error(&WsError::Io(ErrorKind::InvalidData.into())));
        for status_code in [403, 429] {
            let error = WsError::Handshake(crate::ws::WsHandshakeError {
                status_code, status_line: String::new(), headers: HashMap::new(), location: String::new(),
            });
            assert!(!is_immediate_transport_error(&error));
        }

        fallback.cool_after("relay.example", true, CfPauseReason::Timeout);
        fallback.cool_after("relay.example", true, CfPauseReason::TransportError);
        fallback.cool_after("relay.example", true, CfPauseReason::Timeout);
        assert_eq!(fallback.pause_reason("relay.example", true), Some(CfPauseReason::TransportError));
        assert!(!fallback.is_cooling("relay.example", false));
    }

    #[test]
    fn early_retry_requires_an_aged_live_timeout_and_one_pool_reservation() {
        let fallback = CfPort80Fallback::new(true);
        let eligible = "one.co.uk";
        let other = "two.co.uk";
        let immediate = "three.co.uk";
        fallback.cool_after(eligible, true, CfPauseReason::Timeout);
        fallback.cool_after(other, true, CfPauseReason::Timeout);
        fallback.cool_after(immediate, true, CfPauseReason::TransportError);
        assert!(fallback.try_claim_early_retry(eligible, true).is_none());

        let now = Instant::now();
        {
            let mut health = fallback.port_health.lock();
            for base in [eligible, other, immediate] {
                health.get_mut(base).unwrap()[1].pause.as_mut().unwrap().until = now + Duration::from_secs(20);
            }
        }
        assert!(fallback.is_cooling(immediate, true));
        assert!(fallback.try_claim_early_retry(immediate, true).is_none());
        assert!(fallback.try_claim_early_retry(eligible, false).is_none());
        let claim = fallback.try_claim_early_retry(eligible, true).unwrap();
        assert!(fallback.try_claim_early_retry(other, true).is_none());
        drop(claim);
        assert!(fallback.try_claim_early_retry(other, true).is_none());

        fallback.port_health.lock().get_mut(eligible).unwrap()[1].pause.as_mut().unwrap().until = now;
        assert!(!fallback.is_cooling(eligible, true));
        assert!(!fallback.early_retry_candidate(eligible, true, now));
    }

    #[test]
    fn primary_http_denial_survives_doh_timeout_and_blocks_early_retry() {
        let base = "denied.co.uk";
        fn rejection(status_code: i32) -> WsConnectError {
            WsConnectError {
                port: 443,
                stage: "WebSocket",
                cause: WsError::Handshake(crate::ws::WsHandshakeError {
                    status_code, status_line: String::new(), headers: HashMap::new(), location: String::new(),
                }),
            }
        }

        let fallback = CfPort80Fallback::new(true);
        fallback.cool_after(base, true, CfPauseReason::Timeout);
        fallback.port_health.lock().get_mut(base).unwrap()[1].pause.as_mut().unwrap().until = Instant::now() + Duration::from_secs(20);
        assert!(fallback.early_retry_candidate(base, true, Instant::now()));

        let retry = cf_dns_attempt_result(rejection(403), Err(WsConnectError {
            port: 443, stage: "TLS", cause: WsError::Timeout,
        }));
        assert!(!retry.only_timeouts);
        assert!(retry.result.is_err_and(|error| is_http_status_error(&error.cause, 403)));
        fallback.record_http_denial(base, true);
        fallback.cool_after(base, true, CfPauseReason::Timeout);
        assert!(!fallback.is_cooling(base, true));
        assert!(!fallback.early_retry_candidate(base, true, Instant::now()));
        fallback.cool_after(base, true, CfPauseReason::TransportError);
        assert!(fallback.is_cooling(base, true));
        assert!(!fallback.early_retry_candidate(base, true, Instant::now()));

        let rate_limit = cf_dns_attempt_result(rejection(403), Err(rejection(429)));
        assert!(rate_limit.result.is_err_and(|error| is_http_status_error(&error.cause, 429)));
    }

    #[test]
    fn successful_port80_preference_respects_opt_in_and_resets_on_restart_or_tls_success() {
        let disabled = CfPort80Fallback::new(false);
        disabled.remember_transport(false);
        assert!(disabled.use_tls());
        let fallback = CfPort80Fallback::new(true);
        assert!(fallback.use_tls());
        fallback.remember_transport(false);
        assert!(!fallback.use_tls());
        assert!(CfPort80Fallback::new(true).use_tls());
        fallback.remember_transport(true);
        assert!(fallback.use_tls());
    }
}
