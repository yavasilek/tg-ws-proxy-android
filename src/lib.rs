pub mod balancer;
pub mod cfproxy;
pub mod config;
mod connection_check;
pub mod crypto;
mod dial;
pub mod faketls;
pub mod h2media;
pub mod proxy;
mod routes;
pub mod ws;

use config::*;
use connection_check::CheckTarget;
use once_cell::sync::OnceCell;
use parking_lot::Mutex;
use proxy::{parse_cidr_pool, run_proxy, ProxyNetwork, ProxyPools};
use std::collections::HashMap;
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_int};
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::runtime::Runtime;
use tokio::sync::{mpsc, oneshot};
use tokio_util::sync::CancellationToken;

// Глобальный рантайм — никогда не дропается
static RUNTIME: OnceCell<Runtime> = OnceCell::new();

struct ProxyState {
    network: Arc<Mutex<ProxyNetwork>>,
    refresh: mpsc::Sender<oneshot::Sender<()>>,
    handle: tokio::task::JoinHandle<()>,
    cancel_tasks: CancellationToken,
    accepting: Arc<AtomicBool>,
}

static STATE: OnceCell<Mutex<Option<ProxyState>>> = OnceCell::new();

struct ActiveConnectionCheck {
    id: i64,
    token: CancellationToken,
    accepting: Arc<AtomicBool>,
    result: Arc<Mutex<Option<serde_json::Value>>>,
}

static CONNECTION_CHECK: Mutex<Option<ActiveConnectionCheck>> = Mutex::new(None);
static CONNECTION_CHECK_ID: AtomicI64 = AtomicI64::new(1);

fn state_cell() -> &'static Mutex<Option<ProxyState>> {
    STATE.get_or_init(|| Mutex::new(None))
}

fn runtime() -> &'static Runtime {
    RUNTIME.get_or_init(|| {
        // Многопоточный рантайм, кол-во воркеров адекватно мобиле
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .thread_name("tgwsproxy-rt")
            .enable_all()
            .build()
            .expect("failed to build global tokio runtime")
    })
}

fn cstr_to_string(p: *const c_char) -> String {
    if p.is_null() {
        return String::new();
    }
    unsafe { CStr::from_ptr(p).to_string_lossy().into_owned() }
}

// ---------------------------------------------------------------------------
// Exports
// ---------------------------------------------------------------------------

/// Returns -4 for an occupied listen address or -3 for other bind failures.
///
/// # Safety
/// Указатели должны быть валидными C-строками (или null).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn StartProxy(
    c_host: *const c_char,
    port: c_int,
    c_dc_ips: *const c_char,
    c_secret: *const c_char,
    verbose: c_int,
) -> c_int {
    let cell = state_cell();
    let mut guard = cell.lock();

    if guard.is_some() {
        return -1;
    }

    let host = cstr_to_string(c_host);
    if !(1..=65535).contains(&port) {
        return -2;
    }
    let go_port = port as u16;
    let dc_ips_str = cstr_to_string(c_dc_ips);
    let secret_str = cstr_to_string(c_secret);
    let is_verbose = verbose != 0;

    init_logging(is_verbose);
    cfproxy::clear_cfproxy_429_cooldowns();

    if secret_str.len() != 32 || hex::decode(&secret_str).is_err() {
        return -2;
    }
    *PROXY_SECRET.write() = secret_str;

    STATS.reset();
    cfproxy::init_cfproxy_domains();

    let dc_opt_map: HashMap<i32, String> = parse_cidr_pool(&dc_ips_str);

    let rt = runtime();
    let cancel_tasks = CancellationToken::new();
    let network = Arc::new(Mutex::new(ProxyNetwork::new(&cancel_tasks)));
    let accepting = Arc::new(AtomicBool::new(false));
    let (refresh, refresh_tasks) = mpsc::channel(1);

    // Канал готовности: ждём успешного bind перед возвратом
    let (tx, rx) = std::sync::mpsc::channel::<Result<(), std::io::ErrorKind>>();

    let network_task = network.clone();
    let cancel_root = cancel_tasks.clone();
    let accepting_task = accepting.clone();

    let handle = rt.spawn(async move {
        // Предварительный bind для сигнала готовности
        let addr = format!("{host}:{go_port}");
        match tokio::net::TcpListener::bind(&addr).await {
            Ok(listener) => {
                // Android drains the startup journal as soon as StartProxy returns.
                linfo!("Открыт локальный порт {}", go_port);
                let _ = tx.send(Ok(()));
                if let Err(e) = run_proxy(
                    network_task,
                    dc_opt_map,
                    cancel_root,
                    listener,
                    accepting_task,
                    refresh_tasks,
                )
                .await
                {
                    lerror!("listen on {}: {}", addr, e);
                }
            }
            Err(e) => {
                lerror!("listen on {}: {}", addr, e);
                let _ = tx.send(Err(e.kind()));
            }
        }
    });

    // Ждём результат bind
    match rx.recv() {
        Ok(Ok(())) => {}
        failure => {
            handle.abort();
            return if matches!(failure, Ok(Err(std::io::ErrorKind::AddrInUse))) {
                -4
            } else {
                -3
            };
        }
    }

    *guard = Some(ProxyState {
        network,
        refresh,
        handle,
        cancel_tasks,
        accepting,
    });

    0
}

fn diagnostic_targets(pools: &ProxyPools, test_dc: bool) -> Vec<CheckTarget> {
    const DC: i32 = connection_check::DIAGNOSTIC_DC as i32;
    let path = proxy::ws_path_for(test_dc);
    let mut targets = Vec::new();
    if let (Some(dial_addr), Some(domain)) = (
        proxy::resolve_configured_target(DC, false),
        proxy::ws_domains(DC, false).into_iter().next(),
    ) {
        targets.push(CheckTarget::Ws {
            route: UpstreamRoute::DirectWebSocket,
            dial_addr,
            domain,
            path: path.to_owned(),
            secure: true,
        });
    }

    if CFPROXY_ENABLED.load(Ordering::Relaxed) && !test_dc {
        let mut domains = Vec::new();
        for candidate in balancer::BALANCER.read().get_domains_for_dc(DC) {
            let base = cfproxy::normalize_cf_domain(&candidate);
            if base.is_empty() {
                continue;
            }
            let domain = format!("kws{DC}.{base}");
            if !domains.contains(&domain) {
                domains.push(domain);
            }
            if domains.len() == connection_check::MAX_CLOUDFLARE_DOMAINS {
                break;
            }
        }
        if !domains.is_empty() {
            targets.push(CheckTarget::Cloudflare {
                domains,
                path: path.to_owned(),
                secure: pools.cf_probe_uses_tls(),
            });
        }
    }

    let addr = proxy::resolve_fallback_target(DC, false, test_dc);
    if !addr.is_empty() {
        if let Some(domain) = CF_WORKER_DOMAINS.read().first().cloned() {
            let secure = pools.worker_probe_uses_tls();
            let route = if secure {
                UpstreamRoute::WorkerTls
            } else {
                UpstreamRoute::WorkerHttp
            };
            targets.push(CheckTarget::Ws {
                route,
                dial_addr: domain.clone(),
                domain,
                path: format!("/apiws?dst={addr}&dc={DC}"),
                secure,
            });
        }
        targets.push(CheckTarget::Tcp { addr, port: 443 });
    }
    targets
}

/// Positive values identify a pending check. Zero means stopped, -1 means starting or stopping,
/// and -2 means another check is still running.
#[unsafe(no_mangle)]
pub extern "C" fn BeginConnectionCheck(probe_network: c_int) -> i64 {
    let Some(state) = state_cell().try_lock() else {
        return -1;
    };
    let Some(state) = state.as_ref() else {
        return 0;
    };
    if state.handle.is_finished() || state.cancel_tasks.is_cancelled() {
        return 0;
    }
    if !state.accepting.load(Ordering::Acquire) {
        return -1;
    }

    let network = state.network.lock().clone();
    if network.cancel.is_cancelled() {
        return -1;
    }
    let mut slot = CONNECTION_CHECK.lock();
    if slot
        .as_ref()
        .is_some_and(|check| !check.token.is_cancelled() && check.result.lock().is_none())
    {
        return -2;
    }
    let id = CONNECTION_CHECK_ID.fetch_add(1, Ordering::Relaxed);
    let token = network.cancel.child_token();
    let test_dc = FORCE_TEST_DC.load(Ordering::Relaxed);
    let targets = if probe_network != 0 {
        diagnostic_targets(&network.pools, test_dc)
    } else {
        Vec::new()
    };
    let result = Arc::new(Mutex::new(None));
    let task_result = result.clone();
    let task_token = token.clone();
    runtime().spawn(async move {
        let routes = tokio::select! {
            biased;
            _ = task_token.cancelled() => return,
            routes = tokio::time::timeout(Duration::from_secs(6), connection_check::run(targets)) => routes,
        };
        *task_result.lock() = Some(match routes {
            Ok(routes) => serde_json::json!({ "local": "ready", "routes": routes, "testDc": test_dc }),
            Err(_) => serde_json::json!({ "local": "unavailable" }),
        });
    });
    *slot = Some(ActiveConnectionCheck {
        id,
        token,
        accepting: state.accepting.clone(),
        result,
    });
    id
}

/// Returns null while pending. The caller releases a completed result using FreeString.
#[unsafe(no_mangle)]
pub extern "C" fn ReadConnectionCheck(id: i64) -> *mut c_char {
    let mut slot = CONNECTION_CHECK.lock();
    let result = match slot.as_ref() {
        Some(check) if check.id == id => {
            let result = if check.token.is_cancelled() || !check.accepting.load(Ordering::Acquire) {
                check.token.cancel();
                serde_json::json!({ "local": "changed" })
            } else {
                let Some(result) = check.result.lock().take() else {
                    return std::ptr::null_mut();
                };
                result
            };
            *slot = None;
            result
        }
        _ => serde_json::json!({ "local": "changed" }),
    };
    CString::new(result.to_string())
        .unwrap_or_default()
        .into_raw()
}

#[unsafe(no_mangle)]
pub extern "C" fn CancelConnectionCheck(id: i64) {
    let mut slot = CONNECTION_CHECK.lock();
    if slot.as_ref().is_some_and(|check| check.id == id) {
        if let Some(check) = slot.take() {
            check.token.cancel();
        }
    }
}

/// Refreshes the active listener's network generation. Returns -1 if the run
/// ended, -2 if another native operation is busy, and -3 on an acknowledgement timeout.
#[unsafe(no_mangle)]
pub extern "C" fn RefreshProxyNetwork() -> c_int {
    let (refresh, cancel) = {
        let Some(state) = state_cell().try_lock() else {
            return -2;
        };
        let Some(state) = state.as_ref() else {
            return -1;
        };
        if state.handle.is_finished() || state.cancel_tasks.is_cancelled() {
            return -1;
        }
        (state.refresh.clone(), state.cancel_tasks.clone())
    };

    let (complete, result) = oneshot::channel();
    match refresh.try_send(complete) {
        Ok(()) => {}
        Err(mpsc::error::TrySendError::Full(_)) => return -2,
        Err(mpsc::error::TrySendError::Closed(_)) => return -1,
    }
    runtime().block_on(async {
        tokio::select! {
            biased;
            _ = cancel.cancelled() => -1,
            result = tokio::time::timeout(Duration::from_secs(6), result) => match result {
                Ok(Ok(())) => 0,
                Ok(Err(_)) => -1,
                Err(_) => -3,
            }
        }
    })
}

#[unsafe(no_mangle)]
pub extern "C" fn StopProxy() -> c_int {
    let cell = state_cell();
    let mut guard = cell.lock();

    let state = match guard.take() {
        Some(s) => s,
        None => return -1,
    };

    // graceful shutdown — НЕ дропаем рантайм
    linfo!("StopProxy: cancelling all tasks");
    state.cancel_tasks.cancel();

    let rt = runtime();
    let network = state.network;
    let mut handle = state.handle;
    let last_network = network.clone();
    rt.block_on(async move {
        linfo!("StopProxy: waiting for proxy tasks to finish (max 2s)");
        match tokio::time::timeout(Duration::from_secs(2), &mut handle).await {
            Ok(Ok(())) => {}
            result => {
                if result.is_err() {
                    handle.abort();
                    let _ = handle.await;
                }
                let pools = network.lock().pools.clone();
                pools.close_for_network_change().await;
            }
        }
        linfo!("StopProxy: done");
    });

    last_network.lock().pools.flush_routes(true);
    STATS.reset();
    cfproxy::clear_doh_cache();
    cfproxy::clear_cfproxy_429_cooldowns();
    proxy::set_ws_pool_fronting_first(false);

    linfo!("StopProxy: exit");
    0
}

#[unsafe(no_mangle)]
pub extern "C" fn SetPoolSize(size: c_int) {
    // Оригинал: pool_size = max(0, N); 0 отключает преконнект пула.
    POOL_SIZE.store(size.clamp(0, 16), Ordering::Relaxed);
}

#[unsafe(no_mangle)]
pub extern "C" fn SetBufferSizeKb(kb: c_int) {
    // proxy --buf-kb: размер SO_RCVBUF/SO_SNDBUF, минимум 4KB.
    BUFFER_SIZE.store(kb.clamp(4, 4096) * 1024, Ordering::Relaxed);
}

/// Retained for older JNA bindings. Relay lists no longer use a writable cache.
#[unsafe(no_mangle)]
pub extern "C" fn SetCfProxyCacheDir(_c_cache_dir: *const c_char) {}

/// # Safety
/// `c_user_domain` — валидная C-строка или null (можно списком через , ; пробел).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn SetCfProxyConfig(
    enabled: c_int,
    _priority: c_int,
    c_user_domain: *const c_char,
) {
    CFPROXY_ENABLED.store(enabled != 0, Ordering::Relaxed);
    let user_domain = cstr_to_string(c_user_domain);
    // Поддержка нескольких доменов как --cfproxy-domain (repeatable).
    let list = coerce_domain_list_str(&user_domain);
    let mut cfg = CFPROXY.write();
    cfg.user_domain = list.join(",");
    if !list.is_empty() {
        cfg.domains = list.clone();
        cfg.active = list[0].clone();
        crate::balancer::BALANCER
            .write()
            .update_domains_list(&cfg.domains);
    }
}

/// # Safety
/// `c_domains` — валидная C-строка или null (--cfproxy-worker-domain, repeatable).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn SetCfWorkerDomains(c_domains: *const c_char) {
    let raw = cstr_to_string(c_domains);
    *CF_WORKER_DOMAINS.write() = coerce_domain_list_str(&raw);
}

/// # Safety
/// `c_domain` — валидная C-строка или null (--fake-tls-domain, ee-secret).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn SetFakeTlsDomain(c_domain: *const c_char) {
    let d = cstr_to_string(c_domain);
    *FAKE_TLS_DOMAIN.write() = d.trim().to_string();
}

#[unsafe(no_mangle)]
pub extern "C" fn SetDisableSecure(v: c_int) {
    // --no-secure: порт 80 для CF proxy/worker.
    DISABLE_SECURE.store(v != 0, Ordering::Relaxed);
}

#[unsafe(no_mangle)]
pub extern "C" fn SetCfPort80Fallback(v: c_int) {
    CF_PORT80_FALLBACK.store(v != 0, Ordering::Relaxed);
}

#[unsafe(no_mangle)]
pub extern "C" fn SetH2Enabled(v: c_int) {
    H2_MEDIA_ENABLED.store(v != 0, Ordering::Relaxed);
}

#[unsafe(no_mangle)]
pub extern "C" fn SetForceTestDc(v: c_int) {
    // --force-test-dc: весь трафик на тестовые DC.
    FORCE_TEST_DC.store(v != 0, Ordering::Relaxed);
}

#[unsafe(no_mangle)]
pub extern "C" fn SetProxyProtocol(v: c_int) {
    // --proxy-protocol: принимать PROXY protocol v1.
    PROXY_PROTOCOL.store(v != 0, Ordering::Relaxed);
}

/// # Safety
/// `c_secret` — валидная C-строка или null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn SetSecret(c_secret: *const c_char) {
    let s = cstr_to_string(c_secret);
    if s.len() != 32 {
        return;
    }
    if hex::decode(&s).is_err() {
        return;
    }
    *PROXY_SECRET.write() = s;
}

/// # Safety
/// The application supplies its own private file path as a valid C string.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn SetNetworkProfile(path: *const c_char) {
    routes::select_file(cstr_to_string(path));
}

#[unsafe(no_mangle)]
pub extern "C" fn GetStats() -> *mut c_char {
    let pools = state_cell()
        .try_lock()
        .and_then(|s| s.as_ref().map(|s| s.network.lock().pools.clone()));
    if let Some(pools) = pools {
        pools.flush_routes(false);
    }
    let s = STATS.summary();
    CString::new(s).unwrap_or_default().into_raw()
}

#[unsafe(no_mangle)]
pub extern "C" fn DrainLogs() -> *mut c_char {
    CString::new(config::drain_logs())
        .unwrap_or_default()
        .into_raw()
}

#[unsafe(no_mangle)]
pub extern "C" fn GetSecretWithPrefix() -> *mut c_char {
    // ee-secret при включённом FakeTLS: ee{secret}{domain_hex} — как в оригинале.
    let sec = PROXY_SECRET.read().clone();
    let ftls = FAKE_TLS_DOMAIN.read().clone();
    let full = if ftls.is_empty() {
        format!("dd{}", sec)
    } else {
        format!(
            "ee{}{}",
            sec,
            ftls.as_bytes()
                .iter()
                .map(|b| format!("{:02x}", b))
                .collect::<String>()
        )
    };
    CString::new(full).unwrap_or_default().into_raw()
}

/// # Safety
/// `p` должен быть указателем, ранее возвращённым из этой библиотеки.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn FreeString(p: *mut c_char) {
    if p.is_null() {
        return;
    }
    unsafe {
        let _ = CString::from_raw(p);
    }
}
