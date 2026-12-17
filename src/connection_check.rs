use crate::config::{
    is_reserved_start, UpstreamRoute, DC_IDX_POS, HANDSHAKE_LEN, PROTO_TAG_INTERMEDIATE,
    PROTO_TAG_POS, RESERVED_FIRST_BYTE,
};
use crate::crypto::{new_aes_ctr, TrackedStream};
use crate::ws::{ws_connect_detailed, RawWebSocket, WsError};
use rand::RngCore;
use serde::Serialize;
use std::future::Future;
use std::io;
use std::net::{IpAddr, SocketAddr};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{lookup_host, TcpStream};
use tokio::task::JoinSet;
use tokio::time::{timeout_at, Instant};

pub(crate) const DIAGNOSTIC_DC: i16 = 2;
const CHECK_TIMEOUT: Duration = Duration::from_secs(5);
const MAX_CONCURRENT: usize = 4;
pub(crate) const MAX_CLOUDFLARE_DOMAINS: usize = 3;
const MAX_CLOUDFLARE_ADDRESSES: usize = 3;
const CONCURRENT_CLOUDFLARE_ADDRESSES: usize = 2;
const MAX_MESSAGE: usize = 4096;
const REQ_PQ_MULTI: u32 = 0xbe7e8ef1;
const RES_PQ: u32 = 0x05162463;
const VECTOR: u32 = 0x1cb5c415;

pub(crate) enum CheckTarget {
    Ws {
        route: UpstreamRoute,
        dial_addr: String,
        domain: String,
        path: String,
        secure: bool,
    },
    Cloudflare {
        domains: Vec<String>,
        path: String,
        secure: bool,
    },
    Tcp {
        addr: String,
        port: u16,
    },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Serialize)]
#[serde(rename_all = "lowercase")]
enum Stage {
    Dns,
    Tcp,
    Tls,
    Websocket,
    Telegram,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
enum Outcome {
    Passed,
    Failed,
    Timeout,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct RouteResult {
    route: &'static str,
    outcome: Outcome,
    stage: Stage,
    elapsed_millis: u64,
}

pub(crate) async fn run(targets: Vec<CheckTarget>) -> Vec<RouteResult> {
    let mut targets = targets.into_iter().enumerate();
    let mut tasks = JoinSet::new();
    let mut results = Vec::with_capacity(targets.len());
    loop {
        while tasks.len() < MAX_CONCURRENT {
            let Some((index, target)) = targets.next() else {
                break;
            };
            tasks.spawn(async move { (index, check(target).await) });
        }
        let Some(result) = tasks.join_next().await else {
            break;
        };
        if let Ok(result) = result {
            results.push(result);
        }
    }
    results.sort_unstable_by_key(|(index, _)| *index);
    results.into_iter().map(|(_, result)| result).collect()
}

async fn check(target: CheckTarget) -> RouteResult {
    let start = Instant::now();
    let deadline = start + CHECK_TIMEOUT;
    let route = match &target {
        CheckTarget::Ws { route, .. } => route.key(),
        CheckTarget::Cloudflare { secure: true, .. } => UpstreamRoute::CloudflareTls.key(),
        CheckTarget::Cloudflare { secure: false, .. } => UpstreamRoute::CloudflareHttp.key(),
        CheckTarget::Tcp { .. } => UpstreamRoute::TelegramTcp.key(),
    };
    let result = match target {
        CheckTarget::Ws {
            dial_addr,
            domain,
            path,
            secure,
            ..
        } => check_ws(&dial_addr, &domain, &path, secure, deadline).await,
        CheckTarget::Cloudflare {
            domains,
            path,
            secure,
        } => check_cloudflare(domains, path, secure, deadline).await,
        CheckTarget::Tcp { addr, port } => check_tcp(&addr, port, deadline).await,
    };
    let (stage, outcome) = result.err().unwrap_or((Stage::Telegram, Outcome::Passed));
    RouteResult {
        route,
        outcome,
        stage,
        elapsed_millis: start.elapsed().as_millis() as u64,
    }
}

type Failure = (Stage, Outcome);

async fn resolve(addr: &str, port: u16, deadline: Instant) -> Result<Vec<SocketAddr>, Failure> {
    if let Ok(ip) = addr.parse::<IpAddr>() {
        return Ok(vec![SocketAddr::new(ip, port)]);
    }
    let addresses: Vec<_> = timeout_at(deadline, lookup_host((addr, port)))
        .await
        .map_err(|_| (Stage::Dns, Outcome::Timeout))?
        .map_err(|_| (Stage::Dns, Outcome::Failed))?
        .collect();
    if addresses.is_empty() {
        return Err((Stage::Dns, Outcome::Failed));
    }
    Ok(addresses)
}

async fn check_tcp(addr: &str, port: u16, deadline: Instant) -> Result<(), Failure> {
    let addresses = resolve(addr, port, deadline).await?;
    let mut connection = timeout_at(deadline, TcpStream::connect(addresses.as_slice()))
        .await
        .map_err(|_| (Stage::Tcp, Outcome::Timeout))?
        .map_err(|error| (Stage::Tcp, io_outcome(&error)))?;
    timeout_at(deadline, exchange_tcp(&mut connection))
        .await
        .map_err(|_| (Stage::Telegram, Outcome::Timeout))?
        .map_err(|error| (Stage::Telegram, io_outcome(&error)))
}

async fn check_ws(
    dial_addr: &str,
    domain: &str,
    path: &str,
    secure: bool,
    deadline: Instant,
) -> Result<(), Failure> {
    let addresses = resolve(dial_addr, if secure { 443 } else { 80 }, deadline).await?;
    let mut last_failure = (Stage::Tcp, Outcome::Failed);
    for address in addresses {
        match check_ws_address(address, domain, path, secure, deadline).await {
            Err(failure @ (Stage::Tcp, _)) => last_failure = failure,
            result => return result,
        }
    }
    Err(last_failure)
}

async fn check_ws_address(
    address: SocketAddr,
    domain: &str,
    path: &str,
    secure: bool,
    deadline: Instant,
) -> Result<(), Failure> {
    let remaining = deadline.saturating_duration_since(Instant::now());
    if remaining.is_zero() {
        return Err((Stage::Tcp, Outcome::Timeout));
    }
    let ws = ws_connect_detailed(
        &address.ip().to_string(),
        domain,
        path,
        remaining,
        None,
        secure,
    )
    .await
    .map_err(|error| {
        let stage = match error.stage {
            "TLS" => Stage::Tls,
            "WebSocket" => Stage::Websocket,
            _ => Stage::Tcp,
        };
        (stage, ws_outcome(&error.cause))
    })?;
    timeout_at(deadline, exchange_ws(&ws))
        .await
        .map_err(|_| (Stage::Telegram, Outcome::Timeout))?
        .map_err(|error| (Stage::Telegram, ws_outcome(&error)))
}

async fn check_cloudflare(
    domains: Vec<String>,
    path: String,
    secure: bool,
    deadline: Instant,
) -> Result<(), Failure> {
    let mut seen = std::collections::HashSet::new();
    let domains = domains
        .into_iter()
        .filter(|domain| seen.insert(domain.clone()));
    first_passed(
        domains.take(MAX_CLOUDFLARE_DOMAINS).map(|domain| {
            let path = path.clone();
            async move {
                let resolved = resolve(&domain, if secure { 443 } else { 80 }, deadline).await?;
                first_passed(
                    cloudflare_addresses(resolved).into_iter().map(|address| {
                        let domain = domain.clone();
                        let path = path.clone();
                        async move { check_ws_address(address, &domain, &path, secure, deadline).await }
                    }),
                    CONCURRENT_CLOUDFLARE_ADDRESSES,
                ).await
            }
        }),
        MAX_CLOUDFLARE_DOMAINS,
    )
    .await
}

fn cloudflare_addresses(addresses: Vec<SocketAddr>) -> Vec<SocketAddr> {
    let mut iter = addresses.into_iter();
    let Some(first) = iter.next() else {
        return Vec::new();
    };
    let mut preferred = vec![first];
    let mut alternate = Vec::new();
    for address in iter {
        let family = if address.is_ipv4() == first.is_ipv4() {
            &mut preferred
        } else {
            &mut alternate
        };
        if family.len() < MAX_CLOUDFLARE_ADDRESSES
            && !family.iter().any(|seen| seen.ip() == address.ip())
        {
            family.push(address);
        }
    }
    std::iter::once(first)
        .chain(alternate.first().copied())
        .chain(preferred.into_iter().skip(1))
        .chain(alternate.into_iter().skip(1))
        .take(MAX_CLOUDFLARE_ADDRESSES)
        .collect()
}

async fn first_passed<F>(
    checks: impl IntoIterator<Item = F>,
    concurrent: usize,
) -> Result<(), Failure>
where
    F: Future<Output = Result<(), Failure>> + Send + 'static,
{
    let mut checks = checks.into_iter();
    let mut tasks = JoinSet::new();
    let mut best = None;
    let rank = |(stage, outcome)| (stage, outcome == Outcome::Failed);
    loop {
        while tasks.len() < concurrent {
            let Some(check) = checks.next() else { break };
            tasks.spawn(check);
        }
        let Some(result) = tasks.join_next().await else {
            break;
        };
        match result {
            Ok(Ok(())) => return Ok(()),
            Ok(Err(failure)) if best.is_none_or(|old| rank(failure) > rank(old)) => {
                best = Some(failure)
            }
            _ => {}
        }
    }
    Err(best.unwrap_or((Stage::Dns, Outcome::Failed)))
}

fn io_outcome(error: &io::Error) -> Outcome {
    match error.kind() {
        io::ErrorKind::TimedOut => Outcome::Timeout,
        _ => Outcome::Failed,
    }
}

fn ws_outcome(error: &WsError) -> Outcome {
    if error.is_timeout() {
        Outcome::Timeout
    } else {
        Outcome::Failed
    }
}

// Send only the first, anonymous MTProto availability query, without completing authorization.
struct Exchange {
    init: [u8; HANDSHAKE_LEN],
    request: Vec<u8>,
    decrypt: TrackedStream,
    nonce: [u8; 16],
}

impl Exchange {
    fn new() -> Self {
        let mut rng = rand::thread_rng();
        let mut init = [0; HANDSHAKE_LEN];
        loop {
            rng.fill_bytes(&mut init);
            if init[0] != RESERVED_FIRST_BYTE
                && !is_reserved_start(&init[..4])
                && init[4..8] != [0; 4]
            {
                break;
            }
        }

        let mut reverse = [0; 48];
        for (dest, src) in reverse.iter_mut().zip(init[8..56].iter().rev()) {
            *dest = *src;
        }
        let mut encrypt = new_aes_ctr(&init[8..40], &init[40..56]);
        let decrypt = new_aes_ctr(&reverse[..32], &reverse[32..]);
        let mut encoded = init;
        encoded[PROTO_TAG_POS..DC_IDX_POS].copy_from_slice(&PROTO_TAG_INTERMEDIATE.to_le_bytes());
        encoded[DC_IDX_POS..DC_IDX_POS + 2].copy_from_slice(&DIAGNOSTIC_DC.to_le_bytes());
        encrypt.xor(&mut encoded);
        init[PROTO_TAG_POS..].copy_from_slice(&encoded[PROTO_TAG_POS..]);

        let mut nonce = [0; 16];
        rng.fill_bytes(&mut nonce);
        let mut request = availability_request(nonce);
        encrypt.xor(&mut request);
        Self {
            init,
            request,
            decrypt,
            nonce,
        }
    }
}

fn availability_request(nonce: [u8; 16]) -> Vec<u8> {
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default();
    let message_id =
        ((now.as_secs() << 32) | ((u64::from(now.subsec_nanos()) << 32) / 1_000_000_000)) & !3;
    let mut request = Vec::with_capacity(44);
    request.extend_from_slice(&40u32.to_le_bytes());
    request.extend_from_slice(&[0; 8]);
    request.extend_from_slice(&message_id.to_le_bytes());
    request.extend_from_slice(&20u32.to_le_bytes());
    request.extend_from_slice(&REQ_PQ_MULTI.to_le_bytes());
    request.extend_from_slice(&nonce);
    request
}

async fn exchange_tcp(connection: &mut TcpStream) -> io::Result<()> {
    let Exchange {
        init,
        request,
        mut decrypt,
        nonce,
    } = Exchange::new();
    connection.write_all(&init).await?;
    connection.write_all(&request).await?;
    let mut prefix = [0; 4];
    connection.read_exact(&mut prefix).await?;
    decrypt.xor(&mut prefix);
    let size = message_size(&prefix).ok_or_else(invalid_response)?;
    let mut message = vec![0; size];
    connection.read_exact(&mut message).await?;
    decrypt.xor(&mut message);
    verify_response(&message, &nonce).ok_or_else(invalid_response)
}

async fn exchange_ws(ws: &RawWebSocket) -> Result<(), WsError> {
    let Exchange {
        init,
        request,
        mut decrypt,
        nonce,
    } = Exchange::new();
    ws.send_init(&init).await?;
    ws.send(&request).await?;
    let mut buffer = Vec::new();
    loop {
        let mut chunk = ws.recv().await?;
        if chunk.len() > MAX_MESSAGE + 4 - buffer.len() {
            return Err(invalid_response().into());
        }
        decrypt.xor(&mut chunk);
        buffer.extend_from_slice(&chunk);
        if buffer.len() < 4 {
            continue;
        }
        let size = message_size(&buffer[..4]).ok_or_else(invalid_response)?;
        if let Some(message) = buffer.get(4..4 + size) {
            return verify_response(message, &nonce).ok_or_else(|| invalid_response().into());
        }
    }
}

fn invalid_response() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidData,
        "unexpected Telegram availability response",
    )
}

fn le_u32(bytes: &[u8]) -> Option<u32> {
    Some(u32::from_le_bytes(bytes.get(..4)?.try_into().ok()?))
}

fn message_size(prefix: &[u8]) -> Option<usize> {
    let size = le_u32(prefix)? as usize;
    (size % 4 == 0 && (20..=MAX_MESSAGE).contains(&size)).then_some(size)
}

fn verify_response(message: &[u8], nonce: &[u8; 16]) -> Option<()> {
    let auth_key_id = message.get(..8)?;
    let body_size = le_u32(message.get(16..)?)? as usize;
    let body = message.get(20..)?;
    if auth_key_id != [0; 8]
        || body.len() != body_size
        || le_u32(body)? != RES_PQ
        || body.get(4..20)? != nonce
    {
        return None;
    }
    let pq = body.get(36..)?; // The preceding 16 bytes are the server nonce.
    let (length_bytes, length) = match *pq.first()? {
        n @ 1..=253 => (1, usize::from(n)),
        254 => (4, (le_u32(pq)? >> 8) as usize),
        _ => return None,
    };
    let vector_start = (length_bytes + length + 3) & !3;
    let vector = pq.get(vector_start..)?;
    let count = le_u32(vector.get(4..)?)? as usize;
    let fingerprints = vector.get(8..)?;
    (le_u32(vector)? == VECTOR && fingerprints.len() % 8 == 0 && count == fingerprints.len() / 8)
        .then_some(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ws::{build_frame, test_socket, OP_BINARY};
    use std::sync::Arc;
    use tokio::net::TcpListener;

    fn decode_request(
        mut init: [u8; HANDSHAKE_LEN],
        mut request: [u8; 44],
    ) -> ([u8; 16], TrackedStream) {
        let mut reverse = init[8..56].to_vec();
        reverse.reverse();
        let mut decrypt = new_aes_ctr(&init[8..40], &init[40..56]);
        decrypt.xor(&mut init);
        assert_eq!(le_u32(&init[PROTO_TAG_POS..]), Some(PROTO_TAG_INTERMEDIATE));
        assert_eq!(
            &init[DC_IDX_POS..DC_IDX_POS + 2],
            &DIAGNOSTIC_DC.to_le_bytes()
        );

        decrypt.xor(&mut request);
        assert_eq!(le_u32(&request), Some(40));
        assert_eq!(&request[4..12], &[0; 8]);
        let id = u64::from_le_bytes(request[12..20].try_into().unwrap());
        assert_ne!(id, 0);
        assert_eq!(id % 4, 0);
        assert_eq!(le_u32(&request[20..]), Some(20));
        assert_eq!(le_u32(&request[24..]), Some(REQ_PQ_MULTI));
        (
            request[28..44].try_into().unwrap(),
            new_aes_ctr(&reverse[..32], &reverse[32..]),
        )
    }

    fn response(nonce: [u8; 16]) -> Vec<u8> {
        let mut body = Vec::new();
        body.extend_from_slice(&RES_PQ.to_le_bytes());
        body.extend_from_slice(&nonce);
        body.extend_from_slice(&[5; 16]);
        body.extend_from_slice(&[1, 15, 0, 0]);
        body.extend_from_slice(&VECTOR.to_le_bytes());
        body.extend_from_slice(&1u32.to_le_bytes());
        body.extend_from_slice(&23u64.to_le_bytes());
        let mut reply = Vec::new();
        reply.extend_from_slice(&((20 + body.len()) as u32).to_le_bytes());
        reply.extend_from_slice(&[0; 8]);
        reply.extend_from_slice(&1u64.to_le_bytes());
        reply.extend_from_slice(&(body.len() as u32).to_le_bytes());
        reply.extend_from_slice(&body);
        reply
    }

    #[test]
    fn response_requires_the_nonce_and_bounded_complete_envelope() {
        let nonce = [8; 16];
        let reply = response(nonce);
        assert_eq!(message_size(&reply), Some(reply.len() - 4));
        assert!(verify_response(&reply[4..], &nonce).is_some());
        assert!(verify_response(&reply[4..], &[9; 16]).is_none());
        assert!(verify_response(&reply[4..reply.len() - 1], &nonce).is_none());
        assert!(message_size(&u32::MAX.to_le_bytes()).is_none());
    }

    #[tokio::test]
    async fn tcp_checks_report_matching_and_mismatched_nonce_in_input_order() {
        let mut targets = Vec::new();
        let mut servers = JoinSet::new();
        for valid in [true, false] {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let port = listener.local_addr().unwrap().port();
            targets.push(CheckTarget::Tcp {
                addr: "127.0.0.1".into(),
                port,
            });
            servers.spawn(async move {
                let (mut peer, _) = listener.accept().await.unwrap();
                let mut init = [0; HANDSHAKE_LEN];
                let mut request = [0; 44];
                peer.read_exact(&mut init).await.unwrap();
                peer.read_exact(&mut request).await.unwrap();
                let (mut nonce, mut cipher) = decode_request(init, request);
                if !valid {
                    nonce[0] ^= 1;
                }
                let mut reply = response(nonce);
                cipher.xor(&mut reply);
                peer.write_all(&reply).await.unwrap();
            });
        }

        let results = run(targets).await;
        assert_eq!(results.len(), 2);
        assert_eq!(
            (results[0].stage, results[0].outcome),
            (Stage::Telegram, Outcome::Passed)
        );
        assert_eq!(
            (results[1].stage, results[1].outcome),
            (Stage::Telegram, Outcome::Failed)
        );
        let json = serde_json::to_value(&results[0]).unwrap();
        assert_eq!(json["route"], "telegram_tcp");
        assert_eq!(json["stage"], "telegram");
        assert_eq!(json["outcome"], "passed");
        assert!(json["elapsedMillis"].is_u64());
        while let Some(server) = servers.join_next().await {
            server.unwrap();
        }
    }

    #[tokio::test]
    async fn cancelling_the_check_closes_the_waiting_socket() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let check = tokio::spawn(run(vec![CheckTarget::Tcp {
            addr: "127.0.0.1".into(),
            port,
        }]));
        timeout_at(Instant::now() + Duration::from_secs(2), async {
            let (mut peer, _) = listener.accept().await.unwrap();
            let mut request = [0; HANDSHAKE_LEN + 44];
            peer.read_exact(&mut request).await.unwrap();
            check.abort();
            assert!(check.await.unwrap_err().is_cancelled());
            assert_eq!(peer.read(&mut [0]).await.unwrap(), 0);
        })
        .await
        .expect("cancellation should drop the waiting diagnostic socket");
    }

    async fn read_binary<const SIZE: usize>(peer: &mut TcpStream) -> [u8; SIZE] {
        let mut header = [0; 6];
        peer.read_exact(&mut header).await.unwrap();
        assert_eq!(&header[..2], &[0x82, 0x80 | SIZE as u8]);
        let mut bytes = [0; SIZE];
        peer.read_exact(&mut bytes).await.unwrap();
        for (index, byte) in bytes.iter_mut().enumerate() {
            *byte ^= header[2 + index % 4];
        }
        bytes
    }

    async fn serve_ws_response(mut peer: TcpStream) {
        let init = read_binary(&mut peer).await;
        let request = read_binary(&mut peer).await;
        let (nonce, mut cipher) = decode_request(init, request);
        let mut reply = response(nonce);
        cipher.xor(&mut reply);
        for part in [&reply[..2], &reply[2..9], &reply[9..]] {
            peer.write_all(&build_frame(OP_BINARY, part, false))
                .await
                .unwrap();
        }
    }

    #[tokio::test]
    async fn websocket_exchange_reassembles_the_reply_across_messages() {
        let (ws, peer) = test_socket().await;
        let (result, ()) = timeout_at(Instant::now() + CHECK_TIMEOUT, async {
            tokio::join!(exchange_ws(&ws), serve_ws_response(peer))
        })
        .await
        .unwrap();
        result.unwrap();
    }

    #[test]
    fn cloudflare_selects_distinct_addresses_and_covers_both_families() {
        let v4 = "192.0.2.1:443".parse().unwrap();
        let other_v4 = "192.0.2.2:443".parse().unwrap();
        let v6 = "[2001:db8::1]:443".parse().unwrap();
        assert_eq!(
            cloudflare_addresses(vec![v4, v4, other_v4, v6]),
            vec![v4, v6, other_v4]
        );
        assert_eq!(
            cloudflare_addresses(vec![v4, v4, other_v4]),
            vec![v4, other_v4]
        );
        assert_eq!(cloudflare_addresses(vec![v6, v6, v4]), vec![v6, v4]);
    }

    #[tokio::test]
    async fn cloudflare_tls_timeout_does_not_hide_a_valid_second_reply() {
        let (ws, peer) = test_socket().await;
        let ws = Arc::new(ws);
        let first_timed_out = Arc::new(tokio::sync::Notify::new());
        let attempts = (0..2).map(|index| {
            let ws = ws.clone();
            let first_timed_out = first_timed_out.clone();
            async move {
                if index == 0 {
                    let (client, _silent_peer) = tokio::io::duplex(4096);
                    let connector = tokio_rustls::TlsConnector::from(Arc::new(
                        crate::ws::tls_config(false, false),
                    ));
                    let name = rustls_pki_types::ServerName::try_from("localhost").unwrap();
                    assert!(timeout_at(
                        Instant::now() + Duration::from_millis(20),
                        connector.connect(name, client)
                    )
                    .await
                    .is_err());
                    first_timed_out.notify_one();
                    Err((Stage::Tls, Outcome::Timeout))
                } else {
                    first_timed_out.notified().await;
                    exchange_ws(&ws)
                        .await
                        .map_err(|error| (Stage::Telegram, ws_outcome(&error)))
                }
            }
        });
        let (result, ()) = timeout_at(Instant::now() + Duration::from_secs(1), async {
            tokio::join!(
                first_passed(attempts, CONCURRENT_CLOUDFLARE_ADDRESSES),
                serve_ws_response(peer)
            )
        })
        .await
        .unwrap();
        assert_eq!(result, Ok(()));
    }

    #[tokio::test]
    async fn cloudflare_quick_family_failure_unblocks_the_third_address() {
        let (ws, peer) = test_socket().await;
        let ws = Arc::new(ws);
        let first_started = Arc::new(tokio::sync::Notify::new());
        let attempts = (0..3).map(|index| {
            let ws = ws.clone();
            let first_started = first_started.clone();
            async move {
                match index {
                    0 => {
                        first_started.notify_one();
                        std::future::pending().await
                    }
                    1 => {
                        first_started.notified().await;
                        Err((Stage::Tcp, Outcome::Failed))
                    }
                    _ => exchange_ws(&ws)
                        .await
                        .map_err(|error| (Stage::Telegram, ws_outcome(&error))),
                }
            }
        });
        let (result, ()) = timeout_at(Instant::now() + Duration::from_secs(1), async {
            tokio::join!(
                first_passed(attempts, CONCURRENT_CLOUDFLARE_ADDRESSES),
                serve_ws_response(peer)
            )
        })
        .await
        .unwrap();
        assert_eq!(result, Ok(()));
    }

    #[tokio::test]
    async fn cloudflare_does_not_accept_a_self_signed_certificate() {
        use base64::{engine::general_purpose::STANDARD, Engine};
        use rustls_pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName};

        // Disposable localhost fixture, signed by the public test scalar 1.
        let cert = STANDARD.decode(concat!(
            "MIIBLjCB1aADAgECAgEqMAoGCCqGSM49BAMCMBQxEjAQBgNVBAMMCWxvY2FsaG9zdDAeFw0yMDAxMDEwMDAwMDBaFw00OTAxMDEwMDAwMDBa",
            "MBQxEjAQBgNVBAMMCWxvY2FsaG9zdDBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABGsX0fLhLEJH+Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT+NC4v",
            "4af5uO5+tKfA+eFivOM1drMV7Oy7ZAaDe/UfWjGDAWMBQGA1UdEQQNMAuCCWxvY2FsaG9zdDAKBggqhkjOPQQDAgNIADBFAiEAy0oqz468L43mphfMKeaYG6",
            "dog7PS9Uwj19VMuBLt9+QCIGYckJtnRVjzFeszaLpqLl/d3z4xJlGn2xkqwCYuKNvh",
        )).unwrap();
        let key = STANDARD.decode(concat!(
            "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAGhRANCAARrF9Hy4SxCR",
            "/i85uVjpEDydwN9gS3rM6D0oTlF2JjClk/jQuL+Gn+bjufrSnwPnhYrzjNXazFezsu2QGg3v1H1",
        )).unwrap();
        let server_config = rustls::ServerConfig::builder_with_provider(Arc::new(
            rustls::crypto::ring::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(
            vec![CertificateDer::from(cert)],
            PrivateKeyDer::from(PrivatePkcs8KeyDer::from(key)),
        )
        .unwrap();
        let (client, server) = tokio::io::duplex(4096);
        let acceptor = tokio_rustls::TlsAcceptor::from(Arc::new(server_config));
        let peer = tokio::spawn(async move { acceptor.accept(server).await });
        let connector =
            tokio_rustls::TlsConnector::from(Arc::new(crate::ws::tls_config(false, false)));
        let error = timeout_at(
            Instant::now() + Duration::from_secs(1),
            connector.connect(ServerName::try_from("localhost").unwrap(), client),
        )
        .await
        .unwrap()
        .unwrap_err();
        peer.abort();
        assert!(matches!(
            error
                .get_ref()
                .and_then(|cause| cause.downcast_ref::<rustls::Error>()),
            Some(rustls::Error::InvalidCertificate(
                rustls::CertificateError::UnknownIssuer
            ))
        ));
        let rejection = (Stage::Tls, ws_outcome(&WsError::from(error)));
        let result = first_passed(
            [(Stage::Tcp, Outcome::Timeout), rejection]
                .map(|failure| std::future::ready(Err(failure))),
            CONCURRENT_CLOUDFLARE_ADDRESSES,
        )
        .await;
        assert_eq!(result, Err((Stage::Tls, Outcome::Failed)));
    }
}
