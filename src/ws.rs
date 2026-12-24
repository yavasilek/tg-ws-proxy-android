use crate::config::*;
use crate::crypto::xor_mask_in_place;
use crate::ldebug;
use base64::Engine;
use byteorder::{BigEndian, ByteOrder};
use rand::RngCore;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::{ClientConfig, DigitallySignedStruct, SignatureScheme};
use rustls_pki_types::{CertificateDer, ServerName, UnixTime};
use std::collections::HashMap;
use std::net::IpAddr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncBufRead, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::TcpStream;
use tokio::time::{timeout_at, Instant};
use tokio_rustls::client::TlsStream;
use tokio_rustls::TlsConnector;

// ---------------------------------------------------------------------------
// WS opcodes — proxy/raw_websocket.py
// ---------------------------------------------------------------------------

pub const OP_CONT: u8 = 0x0;
pub const OP_TEXT: u8 = 0x1;
pub const OP_BINARY: u8 = 0x2;
pub const OP_CLOSE: u8 = 0x8;
pub const OP_PING: u8 = 0x9;
pub const OP_PONG: u8 = 0xA;

pub const MAX_MESSAGE_LEN: u64 = 16 * 1024 * 1024;
const MAX_FRAME_PAYLOAD: u64 = 16 * 1024 * 1024;

// TLS roots and signature validation match upstream's certifi SSL contexts.
#[derive(Debug)]
struct FrontingVerifier(
    Arc<rustls::client::WebPkiServerVerifier>,
    ServerName<'static>,
);
impl ServerCertVerifier for FrontingVerifier {
    fn verify_server_cert(
        &self,
        cert: &CertificateDer<'_>,
        chain: &[CertificateDer<'_>],
        _name: &ServerName<'_>,
        ocsp: &[u8],
        now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        // The routing SNI never replaces the actual WebSocket identity.
        self.0.verify_server_cert(cert, chain, &self.1, ocsp, now)
    }
    fn verify_tls12_signature(
        &self,
        msg: &[u8],
        cert: &CertificateDer<'_>,
        sig: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        self.0.verify_tls12_signature(msg, cert, sig)
    }
    fn verify_tls13_signature(
        &self,
        msg: &[u8],
        cert: &CertificateDer<'_>,
        sig: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        self.0.verify_tls13_signature(msg, cert, sig)
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.0.supported_verify_schemes()
    }
}

use once_cell::sync::Lazy;
pub fn tls_config(target: Option<ServerName<'static>>, h2: bool) -> ClientConfig {
    let roots = rustls::RootCertStore::from_iter(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    // ring has no hybrid PQ group; this also avoids the oversized ClientHello fixed in v1.11.3.
    let mut provider = rustls::crypto::ring::default_provider();
    provider.kx_groups = vec![rustls::crypto::ring::kx_group::X25519];
    let builder = ClientConfig::builder_with_provider(Arc::new(provider))
        .with_safe_default_protocol_versions()
        .expect("TLS versions");
    let mut cfg = if let Some(target) = target {
        builder
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(FrontingVerifier(
                rustls::client::WebPkiServerVerifier::builder(Arc::new(roots))
                    .build()
                    .expect("root store"),
                target,
            )))
            .with_no_client_auth()
    } else {
        builder.with_root_certificates(roots).with_no_client_auth()
    };
    cfg.resumption = rustls::client::Resumption::in_memory_sessions(100);
    if h2 {
        cfg.alpn_protocols = vec![b"h2".to_vec()];
    }
    cfg
}
static TLS_CONFIG: Lazy<Arc<ClientConfig>> = Lazy::new(|| Arc::new(tls_config(None, false)));

// ---------------------------------------------------------------------------
// WsHandshakeError
// ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
pub struct WsHandshakeError {
    pub status_code: i32,
    pub status_line: String,
    pub headers: HashMap<String, String>,
    pub location: String,
}

impl WsHandshakeError {
    pub fn is_redirect(&self) -> bool {
        matches!(self.status_code, 301 | 302 | 303 | 307 | 308)
    }
}

#[derive(Debug)]
pub enum WsError {
    Io(std::io::Error),
    Handshake(WsHandshakeError),
    PeerClosed(Option<u16>),
    Timeout,
    Canceled,
    Other(String),
}

impl WsError {
    pub fn is_timeout(&self) -> bool {
        match self {
            Self::Timeout => true,
            Self::Io(e) => matches!(
                e.kind(),
                std::io::ErrorKind::TimedOut | std::io::ErrorKind::WouldBlock
            ),
            _ => false,
        }
    }

    pub fn compact(&self) -> String {
        match self {
            WsError::Canceled => "canceled".to_string(),
            WsError::Timeout => "timeout".to_string(),
            WsError::Handshake(h) => format!("http {}", h.status_code),
            WsError::PeerClosed(Some(code)) => format!("ws_close code={code}"),
            WsError::PeerClosed(None) => "ws_close".to_string(),
            WsError::Io(e) => {
                if self.is_timeout() {
                    "timeout".to_string()
                } else {
                    e.to_string()
                }
            }
            WsError::Other(s) => s.clone(),
        }
    }
    pub fn handshake_status(&self) -> Option<i32> {
        if let WsError::Handshake(h) = self {
            Some(h.status_code)
        } else {
            None
        }
    }
    pub fn handshake(&self) -> Option<&WsHandshakeError> {
        if let WsError::Handshake(h) = self {
            Some(h)
        } else {
            None
        }
    }
}

pub fn is_http_status_error(err: &WsError, code: i32) -> bool {
    err.handshake_status() == Some(code)
}

impl From<std::io::Error> for WsError {
    fn from(e: std::io::Error) -> Self {
        WsError::Io(e)
    }
}

// ---------------------------------------------------------------------------
// RawWebSocket — порт proxy/raw_websocket.py
// Поддерживает TLS (443) и plain (80, disable_secure), SNI-fronting,
// фрагментацию (CONT/TEXT/BINARY reassembly), close reasons.
// ---------------------------------------------------------------------------

enum WsReader {
    Tls(BufReader<tokio::io::ReadHalf<TlsStream<TcpStream>>>),
    Plain(BufReader<tokio::io::ReadHalf<TcpStream>>),
}

enum WsWriter {
    Tls(tokio::io::WriteHalf<TlsStream<TcpStream>>),
    Plain(tokio::io::WriteHalf<TcpStream>),
}

pub struct RawWebSocket {
    transport: socket2::Socket,
    reader: tokio::sync::Mutex<WsReader>,
    writer: tokio::sync::Mutex<WsWriter>,
    frag: tokio::sync::Mutex<Vec<u8>>,
    pub closed: AtomicBool,
    pub secure: bool,
}

// Synchronous shutdown also runs if close() is cancelled while writing a frame.
struct ClosingTransport<'a>(&'a socket2::Socket);
impl Drop for ClosingTransport<'_> {
    fn drop(&mut self) {
        let _ = self.0.shutdown(std::net::Shutdown::Both);
    }
}

impl RawWebSocket {
    /// Idle pool and diagnostic sockets must never wake the mobile radio.
    /// Retain dead-path detection on the live Telegram bridge only.
    pub(crate) fn enable_active_keepalive(&self) {
        let probes = socket2::TcpKeepalive::new().with_time(Duration::from_secs(120));
        let _ = self.transport.set_tcp_keepalive(&probes);
    }

    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Relaxed)
    }

    /// Совместимость: закрыт ли транспорт (аналог writer.transport.is_closing()).
    pub fn transport_closing(&self) -> bool {
        self.is_closed()
    }

    pub async fn transport_stale(&self) -> bool {
        if self.is_closed() {
            return true;
        }
        let Ok(mut reader) = self.reader.try_lock() else {
            return false;
        };
        // Poll once without consuming buffered bytes or waiting for traffic.
        let stale = std::future::poll_fn(|cx| {
            let result = match &mut *reader {
                WsReader::Tls(reader) => std::pin::Pin::new(reader).poll_fill_buf(cx),
                WsReader::Plain(reader) => std::pin::Pin::new(reader).poll_fill_buf(cx),
            };
            std::task::Poll::Ready(match result {
                std::task::Poll::Ready(Ok(bytes)) => bytes.is_empty(),
                std::task::Poll::Ready(Err(_)) => true,
                std::task::Poll::Pending => false,
            })
        })
        .await;
        if stale {
            self.closed.store(true, Ordering::Relaxed);
        }
        stale
    }

    pub async fn send(&self, data: &[u8]) -> Result<(), WsError> {
        if self.is_closed() {
            return Err(WsError::Other("WebSocket closed".to_string()));
        }
        let frame = build_frame(OP_BINARY, data, true);
        self.write_frame(&frame, WS_WRITE_TIMEOUT).await
    }

    pub async fn send_init(&self, data: &[u8]) -> Result<(), WsError> {
        let result = self.send(data).await;
        if result.is_err() {
            self.closed.store(true, Ordering::Relaxed);
            let _ = self.transport.shutdown(std::net::Shutdown::Both);
        }
        result
    }

    pub async fn send_batch(&self, parts: &[Vec<u8>]) -> Result<(), WsError> {
        if self.is_closed() {
            return Err(WsError::Other("WebSocket closed".to_string()));
        }
        let mut writer = self.writer.lock().await;
        for part in parts {
            let frame = build_frame(OP_BINARY, part, true);
            let res =
                tokio::time::timeout(WS_WRITE_TIMEOUT, write_all_match(&mut writer, &frame)).await;
            match res {
                Ok(Ok(())) => {}
                Ok(Err(e)) => {
                    self.closed.store(true, Ordering::Relaxed);
                    return Err(WsError::Io(e));
                }
                Err(_) => {
                    self.closed.store(true, Ordering::Relaxed);
                    return Err(WsError::Timeout);
                }
            }
        }
        Ok(())
    }

    pub async fn send_ping(&self) -> Result<(), WsError> {
        if self.is_closed() {
            return Err(WsError::Other("WebSocket closed".to_string()));
        }
        let frame = build_frame(OP_PING, &[], true);
        self.write_frame(&frame, WS_CONTROL_TIMEOUT).await
    }

    async fn write_frame(&self, frame: &[u8], timeout: Duration) -> Result<(), WsError> {
        let res = tokio::time::timeout(timeout, async {
            let mut writer = self.writer.lock().await;
            write_all_match(&mut writer, frame).await
        })
        .await;
        match res {
            Ok(Ok(())) => Ok(()),
            Ok(Err(e)) => {
                self.closed.store(true, Ordering::Relaxed);
                Err(WsError::Io(e))
            }
            Err(_) => {
                self.closed.store(true, Ordering::Relaxed);
                Err(WsError::Timeout)
            }
        }
    }

    // Recv с реассемблированием фрагментов (как Go/Python Recv).
    pub async fn recv(&self) -> Result<Vec<u8>, WsError> {
        loop {
            if self.is_closed() {
                return Err(WsError::Io(std::io::Error::new(
                    std::io::ErrorKind::UnexpectedEof,
                    "EOF",
                )));
            }
            let (opcode, payload, fin) = match self.read_frame().await {
                Ok(v) => v,
                Err(e) => {
                    self.closed.store(true, Ordering::Relaxed);
                    return Err(e);
                }
            };
            match opcode {
                OP_CLOSE => {
                    self.closed.store(true, Ordering::Relaxed);
                    return Err(self.acknowledge_peer_close(payload).await);
                }
                OP_PING => {
                    let pong = build_frame(OP_PONG, &payload, true);
                    let _ = self.write_frame(&pong, WS_CONTROL_TIMEOUT).await;
                    continue;
                }
                OP_PONG => continue,
                OP_CONT | OP_TEXT | OP_BINARY => {
                    let mut frag = self.frag.lock().await;
                    if fin && frag.is_empty() {
                        return Ok(payload);
                    }
                    if frag.len() + payload.len() > MAX_MESSAGE_LEN as usize {
                        frag.clear();
                        return Err(WsError::Other(format!(
                            "WS message too large: {} bytes",
                            frag.len() + payload.len()
                        )));
                    }
                    frag.extend_from_slice(&payload);
                    if !fin {
                        continue;
                    }
                    let msg = std::mem::take(&mut *frag);
                    return Ok(msg);
                }
                _ => continue,
            }
        }
    }

    pub async fn close(&self) {
        let _closing = ClosingTransport(&self.transport);
        let was_closed = self.closed.swap(true, Ordering::Relaxed);
        let _ = tokio::time::timeout(WS_CONTROL_TIMEOUT, async {
            let mut writer = self.writer.lock().await;
            if !was_closed {
                let frame = build_frame(OP_CLOSE, &[], true);
                let _ = write_all_match(&mut writer, &frame).await;
            }
            let _ = shutdown_match(&mut writer).await;
        })
        .await;
    }

    // recv с дедлайном чтения (для bridge).
    // ВАЖНО: таймаут оборачивает только чтение ОДНОГО фрейма целиком под
    // удержанием lock, чтобы НЕ дропать future посреди read_exact (иначе
    // теряются уже прочитанные байты BufReader → рассинхрон потока).
    pub async fn recv_with_timeout(&self, dur: Duration) -> Result<Vec<u8>, WsError> {
        loop {
            if self.is_closed() {
                return Err(WsError::Io(std::io::Error::new(
                    std::io::ErrorKind::UnexpectedEof,
                    "EOF",
                )));
            }
            let frame = {
                let mut reader = self.reader.lock().await;
                match tokio::time::timeout(dur, read_frame_match(&mut reader)).await {
                    Ok(Ok(v)) => v,
                    Ok(Err(e)) => {
                        self.closed.store(true, Ordering::Relaxed);
                        return Err(e);
                    }
                    Err(_) => return Err(WsError::Timeout),
                }
            };
            let (opcode, payload, fin) = frame;
            match opcode {
                OP_CLOSE => {
                    self.closed.store(true, Ordering::Relaxed);
                    return Err(self.acknowledge_peer_close(payload).await);
                }
                OP_PING => {
                    let pong = build_frame(OP_PONG, &payload, true);
                    let _ = self.write_frame(&pong, WS_CONTROL_TIMEOUT).await;
                    continue;
                }
                OP_PONG => continue,
                OP_CONT | OP_TEXT | OP_BINARY => {
                    let mut frag = self.frag.lock().await;
                    if fin && frag.is_empty() {
                        return Ok(payload);
                    }
                    if frag.len() + payload.len() > MAX_MESSAGE_LEN as usize {
                        frag.clear();
                        return Err(WsError::Other("WS message too large".to_string()));
                    }
                    frag.extend_from_slice(&payload);
                    if !fin {
                        continue;
                    }
                    let msg = std::mem::take(&mut *frag);
                    return Ok(msg);
                }
                _ => continue,
            }
        }
    }

    async fn read_frame(&self) -> Result<(u8, Vec<u8>, bool), WsError> {
        let mut reader = self.reader.lock().await;
        read_frame_match(&mut reader).await
    }

    async fn acknowledge_peer_close(&self, mut payload: Vec<u8>) -> WsError {
        let code = payload.get(..2).map(BigEndian::read_u16);
        // Keep the status only; the remaining text is supplied by the peer.
        payload.truncate(2);
        let reply = build_frame(OP_CLOSE, &payload, true);
        let _ = self.write_frame(&reply, WS_CONTROL_TIMEOUT).await;
        WsError::PeerClosed(code)
    }
}

async fn write_all_match(writer: &mut WsWriter, frame: &[u8]) -> std::io::Result<()> {
    match writer {
        WsWriter::Tls(w) => w.write_all(frame).await,
        WsWriter::Plain(w) => w.write_all(frame).await,
    }
}

async fn shutdown_match(writer: &mut WsWriter) -> std::io::Result<()> {
    match writer {
        WsWriter::Tls(w) => w.shutdown().await,
        WsWriter::Plain(w) => w.shutdown().await,
    }
}

async fn read_frame_match(reader: &mut WsReader) -> Result<(u8, Vec<u8>, bool), WsError> {
    match reader {
        WsReader::Tls(r) => read_frame_generic(r).await,
        WsReader::Plain(r) => read_frame_generic(r).await,
    }
}

// Чтение одного фрейма (generic над TLS/plain reader).
async fn read_frame_generic<R>(reader: &mut BufReader<R>) -> Result<(u8, Vec<u8>, bool), WsError>
where
    R: AsyncReadExt + Unpin,
{
    let mut hdr = [0u8; 2];
    reader.read_exact(&mut hdr).await?;

    let fin = (hdr[0] & 0x80) != 0;
    let opcode = hdr[0] & 0x0F;
    let mut length = (hdr[1] & 0x7F) as u64;

    if length == 126 {
        let mut buf = [0u8; 2];
        reader.read_exact(&mut buf).await?;
        length = BigEndian::read_u16(&buf) as u64;
    } else if length == 127 {
        let mut buf = [0u8; 8];
        reader.read_exact(&mut buf).await?;
        length = BigEndian::read_u64(&buf);
    }

    let has_mask = (hdr[1] & 0x80) != 0;
    let mut mask_key = [0u8; 4];
    if has_mask {
        reader.read_exact(&mut mask_key).await?;
    }

    if length > MAX_FRAME_PAYLOAD {
        return Err(WsError::Other(format!("frame too large: {} bytes", length)));
    }
    let mut payload = vec![0u8; length as usize];
    if length > 0 {
        reader.read_exact(&mut payload).await?;
    }
    if has_mask {
        xor_mask_in_place(&mut payload, &mask_key);
    }
    Ok((opcode, payload, fin))
}

// ---------------------------------------------------------------------------
// Frame builder (mask=true всегда для клиента)
// ---------------------------------------------------------------------------

pub fn build_frame(opcode: u8, data: &[u8], mask: bool) -> Vec<u8> {
    let length = data.len();
    let fb = 0x80 | opcode;

    let mut header_size = 2;
    if mask {
        header_size += 4;
    }
    if length >= 126 && length < 65536 {
        header_size += 2;
    } else if length >= 65536 {
        header_size += 8;
    }

    let total_size = header_size + length;
    let mut result = vec![0u8; total_size];

    let mut pos = 0;
    result[pos] = fb;
    pos += 1;

    let mut mask_key = [0u8; 4];
    if mask {
        rand::thread_rng().fill_bytes(&mut mask_key);
    }

    if length < 126 {
        let mut lb = length as u8;
        if mask {
            lb |= 0x80;
        }
        result[pos] = lb;
        pos += 1;
    } else if length < 65536 {
        let mut lb = 126u8;
        if mask {
            lb |= 0x80;
        }
        result[pos] = lb;
        pos += 1;
        BigEndian::write_u16(&mut result[pos..], length as u16);
        pos += 2;
    } else {
        let mut lb = 127u8;
        if mask {
            lb |= 0x80;
        }
        result[pos] = lb;
        pos += 1;
        BigEndian::write_u64(&mut result[pos..], length as u64);
        pos += 8;
    }

    if mask {
        result[pos..pos + 4].copy_from_slice(&mask_key);
        pos += 4;
        result[pos..pos + length].copy_from_slice(data);
        xor_mask_in_place(&mut result[pos..pos + length], &mask_key);
    } else {
        result[pos..pos + length].copy_from_slice(data);
    }
    result
}

// ---------------------------------------------------------------------------
// Connection helpers — порт RawWebSocket.connect(host, domain, timeout,
// path, sni, secure) из proxy/raw_websocket.py
// ---------------------------------------------------------------------------

fn set_sock_opts(stream: &TcpStream) {
    if TCP_NODELAY {
        let _ = stream.set_nodelay(true);
    }
    let sock = socket2::SockRef::from(stream);
    // proxy/raw_websocket.py::set_sock_opts — buffer_size из конфига.
    let buf = BUFFER_SIZE.load(std::sync::atomic::Ordering::Relaxed);
    if buf > 0 {
        let b = buf as usize;
        let _ = sock.set_recv_buffer_size(b);
        let _ = sock.set_send_buffer_size(b);
    }
}

pub fn ws_connect_timeout(timeout: f64) -> Duration {
    if timeout <= 0.0 {
        Duration::from_secs(5)
    } else {
        Duration::from_secs_f64(timeout)
    }
}

pub fn ws_handshake_timeout(total: Duration) -> Duration {
    if total <= Duration::ZERO {
        Duration::from_secs(3)
    } else if total > Duration::from_secs(3) {
        Duration::from_secs(3)
    } else {
        total
    }
}

// Типизированный handshake: возвращает готовый RawWebSocket без type-erasure.
async fn handshake_tls(
    read_half: tokio::io::ReadHalf<TlsStream<TcpStream>>,
    mut write_half: tokio::io::WriteHalf<TlsStream<TcpStream>>,
    domain: &str,
    path: &str,
    deadline: Instant,
    transport: socket2::Socket,
) -> Result<RawWebSocket, WsError> {
    let mut bufreader = BufReader::with_capacity(4096, read_half);
    upgrade_websocket(&mut bufreader, &mut write_half, domain, path, deadline).await?;
    Ok(RawWebSocket {
        transport,
        reader: tokio::sync::Mutex::new(WsReader::Tls(bufreader)),
        writer: tokio::sync::Mutex::new(WsWriter::Tls(write_half)),
        frag: tokio::sync::Mutex::new(Vec::new()),
        closed: AtomicBool::new(false),
        secure: true,
    })
}

async fn handshake_plain(
    read_half: tokio::io::ReadHalf<TcpStream>,
    mut write_half: tokio::io::WriteHalf<TcpStream>,
    domain: &str,
    path: &str,
    deadline: Instant,
    transport: socket2::Socket,
) -> Result<RawWebSocket, WsError> {
    let mut bufreader = BufReader::with_capacity(4096, read_half);
    upgrade_websocket(&mut bufreader, &mut write_half, domain, path, deadline).await?;
    Ok(RawWebSocket {
        transport,
        reader: tokio::sync::Mutex::new(WsReader::Plain(bufreader)),
        writer: tokio::sync::Mutex::new(WsWriter::Plain(write_half)),
        frag: tokio::sync::Mutex::new(Vec::new()),
        closed: AtomicBool::new(false),
        secure: false,
    })
}

async fn upgrade_websocket<R: AsyncReadExt + Unpin, W: AsyncWriteExt + Unpin>(
    reader: &mut BufReader<R>,
    writer: &mut W,
    domain: &str,
    path: &str,
    deadline: Instant,
) -> Result<(), WsError> {
    let mut ws_key_bytes = [0u8; 16];
    rand::thread_rng().fill_bytes(&mut ws_key_bytes);
    let ws_key = base64::engine::general_purpose::STANDARD.encode(ws_key_bytes);
    let req = format!(
        "GET {} HTTP/1.1\r\nHost: {}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: {}\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Protocol: binary\r\n\r\n",
        path, domain, ws_key
    );
    let (status_code, first_line, headers) = timeout_at(deadline, async {
        writer.write_all(req.as_bytes()).await?;
        read_http_response(reader).await
    })
    .await
    .map_err(|_| WsError::Timeout)??;
    if status_code == 101 {
        return Ok(());
    }
    let location = headers.get("location").cloned().unwrap_or_default();
    Err(WsError::Handshake(WsHandshakeError {
        status_code,
        status_line: first_line,
        headers,
        location,
    }))
}

async fn read_http_response<R: AsyncReadExt + Unpin>(
    bufreader: &mut BufReader<R>,
) -> Result<(i32, String, HashMap<String, String>), WsError> {
    let mut response_lines: Vec<String> = Vec::new();
    loop {
        let line = read_line(bufreader).await?;
        let line = line.trim_end_matches(['\r', '\n']).to_string();
        if line.is_empty() {
            break;
        }
        response_lines.push(line);
        if response_lines.len() > 100 {
            return Err(WsError::Other("too many HTTP headers".to_string()));
        }
    }
    if response_lines.is_empty() {
        return Err(WsError::Handshake(WsHandshakeError {
            status_code: 0,
            status_line: "empty response".to_string(),
            headers: HashMap::new(),
            location: String::new(),
        }));
    }
    let first_line = response_lines[0].clone();
    let parts: Vec<&str> = first_line.splitn(3, ' ').collect();
    let mut status_code = 0;
    if parts.len() >= 2 {
        status_code = parts[1].parse::<i32>().unwrap_or(0);
    }
    let mut headers = HashMap::new();
    for hl in &response_lines[1..] {
        if let Some(idx) = hl.find(':') {
            headers.insert(
                hl[..idx].trim().to_lowercase(),
                hl[idx + 1..].trim().to_string(),
            );
        }
    }
    Ok((status_code, first_line, headers))
}

async fn read_line<R: AsyncReadExt + Unpin>(reader: &mut R) -> Result<String, WsError> {
    let mut buf = Vec::with_capacity(128);
    let mut byte = [0u8; 1];
    loop {
        let n = reader.read(&mut byte).await?;
        if n == 0 {
            return Err(WsError::Io(std::io::Error::new(
                std::io::ErrorKind::UnexpectedEof,
                "EOF",
            )));
        }
        buf.push(byte[0]);
        if byte[0] == b'\n' {
            break;
        }
        if buf.len() > 16384 {
            return Err(WsError::Other("header line too long".to_string()));
        }
    }
    Ok(String::from_utf8_lossy(&buf).to_string())
}

pub(crate) struct WsConnectError {
    pub port: u16,
    pub stage: &'static str,
    pub cause: WsError,
}

pub async fn ws_connect_once_full(
    dial_addr: &str,
    domain: &str,
    path: &str,
    timeout: Duration,
    sni: Option<&str>,
    secure: bool,
) -> Result<RawWebSocket, WsError> {
    ws_connect_detailed(dial_addr, domain, path, timeout, sni, secure)
        .await
        .map_err(|error| {
            if !matches!(&error.cause, WsError::Io(e) if e.kind() == std::io::ErrorKind::ConnectionReset) {
                ldebug!(" WS {} via {} port={} stage={}: {}",
                    domain, dial_addr, error.port, error.stage, error.cause.compact());
            }
            error.cause
        })
}

pub(crate) async fn ws_connect_detailed(
    dial_addr: &str,
    domain: &str,
    path: &str,
    timeout: Duration,
    sni: Option<&str>,
    secure: bool,
) -> Result<RawWebSocket, WsConnectError> {
    let port = if secure { 443 } else { 80 };
    let at_stage = |stage, cause| WsConnectError { port, stage, cause };
    if dial_addr.is_empty() {
        return Err(at_stage(
            "TCP",
            WsError::Other("empty dial address".to_string()),
        ));
    }
    let path = if path.is_empty() { WS_PATH } else { path };
    let deadline = Instant::now() + timeout;
    let raw_conn = timeout_at(deadline, TcpStream::connect((dial_addr, port)))
        .await
        .map_err(|_| at_stage("TCP", WsError::Timeout))?
        .map_err(|e| at_stage("TCP", e.into()))?;
    set_sock_opts(&raw_conn);
    // A duplicate socket handle allows cancellation-safe shutdown of both halves.
    let transport = socket2::SockRef::from(&raw_conn)
        .try_clone()
        .map_err(|e| at_stage("TCP", e.into()))?;

    if !secure {
        let (read_half, write_half) = tokio::io::split(raw_conn);
        return handshake_plain(read_half, write_half, domain, path, deadline, transport)
            .await
            .map_err(|e| at_stage("WebSocket", e));
    }

    let parse_name = |host: &str| {
        ServerName::try_from(host.to_owned())
            .map_err(|_| at_stage("TLS", WsError::Other("invalid TLS host".into())))
    };
    let sni_server = parse_name(sni.unwrap_or(domain))?;
    let cfg = if sni.is_some() {
        // Never share sessions between different targets using the same SNI.
        Arc::new(tls_config(Some(parse_name(domain)?), false))
    } else {
        TLS_CONFIG.clone()
    };
    let connector = TlsConnector::from(cfg);

    let tls_deadline = deadline.min(Instant::now() + ws_handshake_timeout(timeout));
    let tls_conn = timeout_at(tls_deadline, connector.connect(sni_server, raw_conn))
        .await
        .map_err(|_| at_stage("TLS", WsError::Timeout))?
        .map_err(|e| at_stage("TLS", e.into()))?;

    let (read_half, write_half) = tokio::io::split(tls_conn);
    handshake_tls(read_half, write_half, domain, path, deadline, transport)
        .await
        .map_err(|e| at_stage("WebSocket", e))
}

// wsConnect: пытается ip, при необходимости резолвит DoH
pub async fn ws_connect(
    ip: &str,
    domain: &str,
    path: &str,
    timeout: f64,
) -> Result<RawWebSocket, WsError> {
    ws_connect_full_opts(ip, domain, path, timeout, None, None).await
}

pub async fn ws_connect_full_opts(
    ip: &str,
    domain: &str,
    path: &str,
    timeout: f64,
    sni: Option<&str>,
    secure_opt: Option<bool>,
) -> Result<RawWebSocket, WsError> {
    let path = if path.is_empty() { WS_PATH } else { path };
    let attempt_timeout = ws_connect_timeout(timeout);
    let secure = secure_opt.unwrap_or(!DISABLE_SECURE.load(Ordering::Relaxed));

    let primary_addr = if ip.trim().is_empty() {
        domain.to_string()
    } else {
        ip.trim().to_string()
    };

    match ws_connect_once_full(&primary_addr, domain, path, attempt_timeout, sni, secure).await {
        Ok(ws) => return Ok(ws),
        Err(e) => {
            if primary_addr == domain && primary_addr.parse::<IpAddr>().is_err() {
                if let Some(resolved) = crate::cfproxy::resolve_doh(domain).await {
                    if !resolved.is_empty() && resolved != primary_addr {
                        return ws_connect_once_full(
                            &resolved,
                            domain,
                            path,
                            attempt_timeout,
                            sni,
                            secure,
                        )
                        .await;
                    }
                }
            }
            Err(e)
        }
    }
}

// connectOneWS: перебор доменов (pool refill path, fronting-first как в оригинале)
pub async fn connect_one_ws(ip: &str, domains: &[String]) -> Option<RawWebSocket> {
    connect_one_ws_full(ip, domains, WS_PATH, WS_POOL_CONNECT_TIMEOUT).await
}

pub async fn connect_one_ws_full(
    ip: &str,
    domains: &[String],
    path: &str,
    timeout: f64,
) -> Option<RawWebSocket> {
    let fronting_first = crate::proxy::ws_pool_fronting_first();
    for domain in domains {
        for fronted in if fronting_first {
            [true, false]
        } else {
            [false, true]
        } {
            let result = ws_connect_full_opts(
                ip,
                domain,
                path,
                if fronted {
                    WS_POOL_FRONTING_TIMEOUT
                } else {
                    timeout
                },
                if fronted { Some(FRONTING_SNI) } else { None },
                Some(true),
            )
            .await;
            match result {
                Ok(ws) => {
                    crate::proxy::set_ws_pool_fronting_first(fronted);
                    if fronted {
                        STATS.connections_fronting.fetch_add(1, Ordering::Relaxed);
                    }
                    return Some(ws);
                }
                Err(_) => {
                    STATS.ws_errors.fetch_add(1, Ordering::Relaxed);
                }
            }
        }
    }
    None
}

pub async fn connect_fronted(ip: &str, domain: &str, path: &str) -> Option<RawWebSocket> {
    let path = if path.is_empty() { WS_PATH } else { path };
    match ws_connect_full_opts(
        ip,
        domain,
        path,
        WS_POOL_FRONTING_TIMEOUT,
        Some(FRONTING_SNI),
        Some(true),
    )
    .await
    {
        Ok(ws) => {
            STATS.connections_fronting.fetch_add(1, Ordering::Relaxed);
            crate::proxy::set_ws_pool_fronting_first(true);
            Some(ws)
        }
        Err(_) => None,
    }
}

#[cfg(test)]
pub(crate) async fn test_socket() -> (RawWebSocket, TcpStream) {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let peer = TcpStream::connect(listener.local_addr().unwrap())
        .await
        .unwrap();
    let (socket, _) = listener.accept().await.unwrap();
    let transport = socket2::SockRef::from(&socket).try_clone().unwrap();
    let (reader, writer) = tokio::io::split(socket);
    (
        RawWebSocket {
            transport,
            reader: tokio::sync::Mutex::new(WsReader::Plain(BufReader::new(reader))),
            writer: tokio::sync::Mutex::new(WsWriter::Plain(writer)),
            frag: tokio::sync::Mutex::new(Vec::new()),
            closed: AtomicBool::new(false),
            secure: false,
        },
        peer,
    )
}

// Disposable localhost certificate shared with connection checks. Test builds only.
#[cfg(test)]
pub(crate) const LOCALHOST_CERT: &str = concat!(
            "MIIBLjCB1aADAgECAgEqMAoGCCqGSM49BAMCMBQxEjAQBgNVBAMMCWxvY2FsaG9zdDAeFw0yMDAxMDEwMDAwMDBaFw00OTAxMDEwMDAwMDBa",
            "MBQxEjAQBgNVBAMMCWxvY2FsaG9zdDBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABGsX0fLhLEJH+Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT+NC4v",
            "4af5uO5+tKfA+eFivOM1drMV7Oy7ZAaDe/UfWjGDAWMBQGA1UdEQQNMAuCCWxvY2FsaG9zdDAKBggqhkjOPQQDAgNIADBFAiEAy0oqz468L43mphfMKeaYG6",
            "dog7PS9Uwj19VMuBLt9+QCIGYckJtnRVjzFeszaLpqLl/d3z4xJlGn2xkqwCYuKNvh",
        );

#[cfg(test)]
mod tls_regression_tests {
    use super::*;

    #[tokio::test]
    async fn keepalive_is_enabled_only_for_the_live_bridge() {
        let (socket, _peer) = test_socket().await;
        assert!(!socket.transport.keepalive().unwrap());
        socket.enable_active_keepalive();
        assert!(socket.transport.keepalive().unwrap());
    }

    #[tokio::test]
    async fn websocket_upgrade_times_out_when_the_peer_never_finishes_headers() {
        let (client, mut peer) = tokio::io::duplex(1024);
        let (read, mut write) = tokio::io::split(client);
        let mut reader = BufReader::new(read);
        peer.write_all(b"HTTP/1.1 101 Switching Protocols\r\n")
            .await
            .unwrap();
        let result = upgrade_websocket(
            &mut reader,
            &mut write,
            "relay.example",
            "/apiws",
            Instant::now() + Duration::from_millis(50),
        )
        .await;
        assert!(matches!(result, Err(WsError::Timeout)));
    }

    #[tokio::test]
    async fn completed_websocket_rejections_are_not_timeouts() {
        for (status, reason) in [
            (403, "Forbidden"),
            (429, "Too Many Requests"),
            (503, "Unavailable"),
        ] {
            let (client, mut peer) = tokio::io::duplex(1024);
            let (read, mut write) = tokio::io::split(client);
            let mut reader = BufReader::new(read);
            let response = format!("HTTP/1.1 {status} {reason}\r\nContent-Length: 0\r\n\r\n");
            peer.write_all(response.as_bytes()).await.unwrap();

            let failure = upgrade_websocket(
                &mut reader,
                &mut write,
                "relay.example",
                "/apiws",
                Instant::now() + Duration::from_secs(1),
            )
            .await
            .unwrap_err();

            assert_eq!(failure.handshake_status(), Some(status));
            assert!(!failure.is_timeout());
        }
    }

    #[tokio::test]
    async fn tls_handshake_rejection_is_not_a_timeout() {
        let (client, mut peer) = tokio::io::duplex(4096);
        // A normal fatal handshake_failure alert from a peer rejecting the negotiation.
        peer.write_all(&[21, 3, 3, 0, 2, 2, 40]).await.unwrap();
        let connector = TlsConnector::from(TLS_CONFIG.clone());
        let failure = tokio::time::timeout(
            Duration::from_secs(1),
            connector.connect(ServerName::try_from("relay.example").unwrap(), client),
        )
        .await
        .expect("TLS rejection should arrive before the deadline")
        .unwrap_err();

        assert_eq!(failure.kind(), std::io::ErrorKind::InvalidData);
        assert!(!WsError::from(failure).is_timeout());
    }

    #[tokio::test]
    async fn fragmented_binary_message_preserves_control_frames_and_message_boundaries() {
        let (ws, mut peer) = test_socket().await;
        let mut opening = build_frame(OP_BINARY, b"first-", false);
        opening[0] &= 0x7f;
        let mut frames = opening;
        frames.extend(build_frame(OP_PING, b"ping", false));
        frames.extend(build_frame(OP_PONG, b"unsolicited", false));
        frames.extend(build_frame(OP_CONT, b"second", false));
        frames.extend(build_frame(OP_BINARY, b"next", false));
        peer.write_all(&frames).await.unwrap();

        let (joined, next, pong) = tokio::time::timeout(Duration::from_secs(1), async {
            let joined = ws.recv().await.unwrap();
            let next = ws.recv().await.unwrap();
            let mut reader = BufReader::new(peer);
            let pong = read_frame_generic(&mut reader).await.unwrap();
            (joined, next, pong)
        })
        .await
        .unwrap();

        assert_eq!(joined, b"first-second");
        assert_eq!(next, b"next");
        assert_eq!(pong, (OP_PONG, b"ping".to_vec(), true));
    }

    #[tokio::test]
    async fn close_releases_the_socket_even_when_a_writer_holds_the_lock() {
        let (ws, mut peer) = test_socket().await;
        let _held = ws.writer.lock().await;
        tokio::time::timeout(Duration::from_secs(3), ws.close())
            .await
            .unwrap();
        let mut byte = [0];
        assert_eq!(peer.read(&mut byte).await.unwrap(), 0);
    }

    #[tokio::test]
    async fn peer_close_and_repeated_close_release_transport_without_extra_frames() {
        let (ws, mut peer) = test_socket().await;
        let payload = [b"\x03\xe8".as_slice(), b"private peer message"].concat();
        peer.write_all(&build_frame(OP_CLOSE, &payload, false))
            .await
            .unwrap();
        let closed = ws.recv().await.unwrap_err();
        assert!(matches!(closed, WsError::PeerClosed(Some(1000))));
        assert_eq!(closed.compact(), "ws_close code=1000");
        ws.close().await;
        ws.close().await;
        let mut response = Vec::new();
        tokio::time::timeout(Duration::from_secs(1), peer.read_to_end(&mut response))
            .await
            .unwrap()
            .unwrap();
        assert_eq!(response.len(), 8); // One masked CLOSE with its two-byte status.
        assert_eq!(response[0], 0x88);
    }

    #[tokio::test]
    async fn cancelled_close_releases_socket_while_waiting_for_the_writer() {
        let (ws, mut peer) = test_socket().await;
        let _held = ws.writer.lock().await;
        let mut closing = Box::pin(ws.close());
        tokio::select! {
            biased;
            _ = &mut closing => panic!("close completed while the writer was still locked"),
            _ = std::future::ready(()) => {}
        }
        assert!(ws.is_closed());
        drop(closing);

        let mut byte = [0];
        let bytes = tokio::time::timeout(Duration::from_secs(1), peer.read(&mut byte))
            .await
            .unwrap()
            .unwrap();
        assert_eq!(bytes, 0);
    }

    #[tokio::test]
    async fn stale_probe_detects_eof_and_preserves_buffered_frames() {
        let (ws, mut peer) = test_socket().await;
        peer.write_all(&build_frame(OP_BINARY, b"kept", false))
            .await
            .unwrap();
        assert!(!ws.transport_stale().await);
        assert_eq!(ws.recv().await.unwrap(), b"kept");
        drop(peer);
        tokio::time::timeout(Duration::from_secs(1), async {
            while !ws.transport_stale().await {
                tokio::task::yield_now().await;
            }
        })
        .await
        .unwrap();
        ws.close().await;
    }
    #[test]
    fn fronting_validates_the_target_even_when_the_certificate_matches_the_sni() {
        let cert = CertificateDer::from(
            base64::engine::general_purpose::STANDARD
                .decode(LOCALHOST_CERT)
                .unwrap(),
        );
        let mut roots = rustls::RootCertStore::empty();
        roots.add(cert.clone()).unwrap();
        let verifier = rustls::client::WebPkiServerVerifier::builder(Arc::new(roots))
            .build()
            .unwrap();
        let localhost = ServerName::try_from("localhost").unwrap();
        let relay = ServerName::try_from("relay.example").unwrap();
        let now = UnixTime::since_unix_epoch(Duration::from_secs(1_800_000_000));
        FrontingVerifier(verifier.clone(), localhost.clone())
            .verify_server_cert(&cert, &[], &relay, &[], now)
            .unwrap();
        let result =
            FrontingVerifier(verifier, relay).verify_server_cert(&cert, &[], &localhost, &[], now);
        assert!(matches!(
            result,
            Err(rustls::Error::InvalidCertificate(
                rustls::CertificateError::NotValidForNameContext { .. }
                    | rustls::CertificateError::NotValidForName
            ))
        ));
    }

    #[test]
    fn fronting_still_rejects_invalid_certificate_chains() {
        let roots =
            rustls::RootCertStore::from_iter(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
        let verifier = FrontingVerifier(
            rustls::client::WebPkiServerVerifier::builder(Arc::new(roots))
                .build()
                .unwrap(),
            ServerName::try_from("relay.example").unwrap(),
        );
        let invalid = CertificateDer::from(vec![0u8; 16]);
        let name = ServerName::try_from("example.com").unwrap();
        assert!(verifier
            .verify_server_cert(&invalid, &[], &name, &[], UnixTime::now())
            .is_err());
        assert!(!verifier.supported_verify_schemes().is_empty());
    }
}
