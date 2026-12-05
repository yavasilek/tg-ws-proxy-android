use crate::config::*;
use crate::ws::{is_http_status_error, ws_connect_detailed, RawWebSocket, WsConnectError, WsError};
use crate::{ldebug, lerror, linfo, lwarn};
use serde::Deserialize;
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};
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
    CFPROXY_429.write().remove(&d);
}

pub fn retry_after_delay(err: &WsError) -> Duration {
    let h = match err.handshake() {
        Some(h) => h,
        None => return Duration::ZERO,
    };
    let retry_after = h.headers.get("retry-after").map(|s| s.trim()).unwrap_or("");
    if retry_after.is_empty() {
        return Duration::ZERO;
    }
    if let Ok(seconds) = retry_after.parse::<i64>() {
        if seconds > 0 {
            return Duration::from_secs(seconds as u64);
        }
    }
    // http date parse (best-effort): пропускаем, как маловероятный кейс
    Duration::ZERO
}

pub fn next_cfproxy_429_cooldown_delay(prev: &Cfproxy429State, retry_after: Duration) -> Duration {
    if retry_after > Duration::ZERO {
        if retry_after > CFPROXY_429_MAX_COOLDOWN {
            return CFPROXY_429_MAX_COOLDOWN;
        }
        return retry_after;
    }
    let mut strikes = prev.strikes;
    let expired = match prev.until {
        None => true,
        Some(u) => u.elapsed() > CFPROXY_429_MAX_COOLDOWN,
    };
    if expired {
        strikes = 0;
    }
    let mut delay = CFPROXY_429_COOLDOWN;
    for _ in 0..strikes {
        delay *= 2;
        if delay >= CFPROXY_429_MAX_COOLDOWN {
            return CFPROXY_429_MAX_COOLDOWN;
        }
    }
    if delay > CFPROXY_429_MAX_COOLDOWN {
        return CFPROXY_429_MAX_COOLDOWN;
    }
    delay
}

pub fn mark_cfproxy_429_cooldown(domain: &str, err: &WsError) {
    let d = normalize_cf_domain(domain);
    if d.is_empty() {
        return;
    }
    let retry_after = retry_after_delay(err);
    let mut map = CFPROXY_429.write();
    let prev = map.get(&d).cloned().unwrap_or_default();
    let delay = next_cfproxy_429_cooldown_delay(&prev, retry_after);
    let mut strikes = prev.strikes + 1;
    let expired = match prev.until {
        None => true,
        Some(u) => u.elapsed() > CFPROXY_429_MAX_COOLDOWN,
    };
    if expired {
        strikes = 1;
    }
    map.insert(
        d.clone(),
        Cfproxy429State {
            until: Some(Instant::now() + delay),
            strikes,
        },
    );
    drop(map);
    ldebug!(
        " CF cooldown {}: {:.0}s after 429",
        d,
        delay.as_secs_f64().ceil()
    );
}

pub fn cfproxy_429_cooldown_remaining(domain: &str) -> Duration {
    let d = normalize_cf_domain(domain);
    if d.is_empty() {
        return Duration::ZERO;
    }
    let map = CFPROXY_429.read();
    let state = match map.get(&d) {
        Some(s) => s.clone(),
        None => return Duration::ZERO,
    };
    drop(map);
    let until = match state.until {
        Some(u) => u,
        None => return Duration::ZERO,
    };
    let now = Instant::now();
    if until <= now {
        CFPROXY_429.write().remove(&d);
        return Duration::ZERO;
    }
    until - now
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
    if !cfg.user_domain.is_empty() {
        let ud = cfg.user_domain.clone();
        cfg.domains = vec![ud.clone()];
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
        }
        crate::balancer::BALANCER
            .write()
            .update_domains_list(&merged);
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

// Kept in ProxyPools so Android's network recovery starts a fresh TLS preference.
pub(crate) struct CfPort80Fallback {
    enabled: bool,
    prefer_port80: AtomicBool,
    probe: tokio::sync::Mutex<()>,
    timeouts: parking_lot::Mutex<HashMap<String, [Option<Instant>; 2]>>,
}

impl CfPort80Fallback {
    pub(crate) fn new(enabled: bool) -> Self {
        Self {
            enabled,
            prefer_port80: AtomicBool::new(false),
            probe: tokio::sync::Mutex::new(()),
            timeouts: parking_lot::Mutex::new(HashMap::new()),
        }
    }

    pub(crate) fn use_tls(&self) -> bool {
        !DISABLE_SECURE.load(Ordering::Relaxed) && !self.prefer_port80.load(Ordering::Relaxed)
    }

    pub(crate) fn is_cooling(&self, base: &str, secure: bool) -> bool {
        self.timeouts
            .lock()
            .get(base)
            .and_then(|deadlines| deadlines[usize::from(secure)])
            .is_some_and(|deadline| Instant::now() < deadline)
    }

    fn cool_after_timeout(&self, base: &str, secure: bool) {
        let now = Instant::now();
        let mut timeouts = self.timeouts.lock();
        timeouts.retain(|_, deadlines| deadlines.iter().flatten().any(|&deadline| now < deadline));
        let deadline = &mut timeouts.entry(base.to_owned()).or_default()[usize::from(secure)];
        if deadline.is_none_or(|deadline| now >= deadline) {
            *deadline = Some(now + CF_TIMEOUT_COOLDOWN);
            ldebug!(" CF {} port={} timeout cooldown 30s", base, if secure { 443 } else { 80 });
        }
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
        if fallback.is_cooling(base_domain, secure) {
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
            return Some(dial);
        }
        fallback.cool_after_timeout(base_domain, secure);
        failed = Some(dial);
    }
    failed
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
    let only_timeouts = host_timed_out && result.as_ref().is_err_and(|error| error.cause.is_timeout());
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
    fn timeout_cooldown_is_shared_by_base_domain_but_separate_for_each_port() {
        let fallback = CfPort80Fallback::new(true);
        fallback.cool_after_timeout("relay.example", true);
        assert!(fallback.is_cooling("relay.example", true));
        assert!(!fallback.is_cooling("relay.example", false));
        assert!(!fallback.is_cooling("other.example", true));
        assert!(!CfPort80Fallback::new(true).is_cooling("relay.example", true));
        fallback.timeouts.lock().get_mut("relay.example").unwrap()[1] = Some(Instant::now());
        assert!(!fallback.is_cooling("relay.example", true));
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
