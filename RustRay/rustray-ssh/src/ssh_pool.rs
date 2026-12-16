use std::borrow::Cow;
use std::io;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::pin::Pin;
use std::task::{Context, Poll};
use std::time::{Duration, Instant};

use russh::client::{self, Handle, Msg};
use russh::keys::PublicKeyOrCertificate;
use russh::{cipher, compression, Channel, Preferred};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, ReadBuf};
use tokio::sync::Mutex;
use tokio::time::timeout;

use crate::config::SshBridgeConfig;
use crate::transport::{begin_transport_diagnostics, diagnostic_eager_probe, diagnostic_pipe_probe, open_transport, transport_diagnostics, SocketProtector, LAST_HTTP_STATUS};

const SSH_HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(20);
const SSH_AUTH_TIMEOUT: Duration = Duration::from_secs(20);
const SSH_CHANNEL_OPEN_TIMEOUT: Duration = Duration::from_secs(15);


const WIRE_CAPTURE_LIMIT: usize = 600;

#[derive(Clone, Default)]
struct WireCapture {
    rx: Vec<u8>,
    tx: Vec<u8>,
    first_rx_ms: Option<u128>,
    first_tx_ms: Option<u128>,
    close: String,
}

struct TeeStream {
    inner: crate::transport::BoxedStream,
    capture: Arc<std::sync::Mutex<WireCapture>>,
    started: Instant,
}

impl TeeStream {
    fn new(inner: crate::transport::BoxedStream, capture: Arc<std::sync::Mutex<WireCapture>>, started: Instant) -> Self {
        Self { inner, capture, started }
    }
    fn record(&self, rx: bool, bytes: &[u8]) {
        if let Ok(mut c) = self.capture.lock() {
            let target = if rx { &mut c.rx } else { &mut c.tx };
            if target.len() < WIRE_CAPTURE_LIMIT {
                let n = (WIRE_CAPTURE_LIMIT - target.len()).min(bytes.len());
                target.extend_from_slice(&bytes[..n]);
                let stamp = if rx { &mut c.first_rx_ms } else { &mut c.first_tx_ms };
                if stamp.is_none() && n > 0 { *stamp = Some(self.started.elapsed().as_millis()); }
            }
        }
    }
    fn close(&self, reason: String) {
        if let Ok(mut c) = self.capture.lock() { c.close = reason; }
    }
}

impl AsyncRead for TeeStream {
    fn poll_read(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &mut ReadBuf<'_>) -> Poll<io::Result<()>> {
        let before = buf.filled().len();
        match Pin::new(&mut *self.inner).poll_read(cx, buf) {
            Poll::Ready(Ok(())) => {
                let after = buf.filled().len();
                if after > before {
                    let data = buf.filled()[before..after].to_vec();
                    self.record(true, &data);
                } else { self.close("eof".to_string()); }
                Poll::Ready(Ok(()))
            }
            Poll::Ready(Err(e)) => {
                self.close(format!("io-error({:?})", e.kind()));
                Poll::Ready(Err(e))
            }
            Poll::Pending => Poll::Pending,
        }
    }
}

impl AsyncWrite for TeeStream {
    fn poll_write(mut self: Pin<&mut Self>, cx: &mut Context<'_>, data: &[u8]) -> Poll<io::Result<usize>> {
        match Pin::new(&mut *self.inner).poll_write(cx, data) {
            Poll::Ready(Ok(n)) => {
                if n > 0 { self.record(false, &data[..n]); }
                Poll::Ready(Ok(n))
            }
            Poll::Ready(Err(e)) => {
                self.close(format!("io-error({:?})", e.kind()));
                Poll::Ready(Err(e))
            }
            Poll::Pending => Poll::Pending,
        }
    }
    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut *self.inner).poll_flush(cx)
    }
    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut *self.inner).poll_shutdown(cx)
    }
}

pub struct ClientHandler;

impl client::Handler for ClientHandler {
    type Error = russh::Error;

    async fn check_server_key(
        &mut self,
        _server_public_key: &PublicKeyOrCertificate,
    ) -> Result<bool, Self::Error> {
        Ok(true)
    }
}

pub struct SshPool {
    cfg: Arc<SshBridgeConfig>,
    protector: SocketProtector,
    tcp_slots: Vec<Mutex<Option<Arc<Handle<ClientHandler>>>>>,
    udpgw_slot: Mutex<Option<Arc<Handle<ClientHandler>>>>,
    rr: AtomicUsize,
}

impl SshPool {
    pub fn new(cfg: Arc<SshBridgeConfig>, protector: SocketProtector) -> Self {
        let count = cfg.effective_pool_size();
        let mut tcp_slots = Vec::with_capacity(count);
        for _ in 0..count {
            tcp_slots.push(Mutex::new(None));
        }
        Self {
            cfg,
            protector,
            tcp_slots,
            udpgw_slot: Mutex::new(None),
            rr: AtomicUsize::new(0),
        }
    }

    pub fn is_enhanced(&self) -> bool {
        self.cfg.enhanced
    }

    /// Connects the primary SSH slot eagerly so handshake/auth errors surface immediately on start.
    pub async fn warmup(&self) -> io::Result<()> {
        let _ = self.get_or_connect_slot(&self.tcp_slots[0]).await?;
        Ok(())
    }

    pub async fn open_tcp_channel(&self, dst_host: &str, dst_port: u16) -> io::Result<Channel<Msg>> {
        let idx = self.rr.fetch_add(1, Ordering::Relaxed) % self.tcp_slots.len();
        let slot = &self.tcp_slots[idx];

        for attempt in 0..2 {
            let handle = match self.get_or_connect_slot(slot).await {
                Ok(h) => h,
                Err(err) if idx != 0 => {
                    // Fallback to primary slot if secondary SSH session is rejected (e.g. single-login server)
                    log::warn!("SSH secondary slot {idx} failed ({err}), falling back to slot 0");
                    self.get_or_connect_slot(&self.tcp_slots[0]).await?
                }
                Err(err) => return Err(err),
            };
            let channel_result = match timeout(
                SSH_CHANNEL_OPEN_TIMEOUT,
                handle.channel_open_direct_tcpip(dst_host, dst_port as u32, "127.0.0.1", 0),
            )
            .await
            {
                Ok(Ok(channel)) => Ok(channel),
                Ok(Err(err)) => Err(io::Error::new(io::ErrorKind::BrokenPipe, err.to_string())),
                Err(_) => Err(io::Error::new(io::ErrorKind::TimedOut, "SSH TCP channel open timed out")),
            };
            match channel_result {
                Ok(ch) => return Ok(ch),
                Err(err) => {
                    log::warn!("SSH TCP channel open failed (attempt {}): {}", attempt + 1, err);
                    let mut guard = slot.lock().await;
                    if guard.as_ref().is_some_and(|h| Arc::ptr_eq(h, &handle)) {
                        *guard = None;
                    }
                    if attempt == 1 {
                        return Err(io::Error::new(io::ErrorKind::BrokenPipe, err.to_string()));
                    }
                }
            }
        }
        unreachable!()
    }

    pub async fn open_udpgw_channel(&self) -> io::Result<Channel<Msg>> {
        let port = self.cfg.udpgw_port;
        // When pool_size == 1, multiplex UDPGW directly on the already-connected primary SSH session
        // (zero extra handshake latency, works on strict 1-session SSH accounts/proxies).
        // When pool_size >= 2, prefer a dedicated SSH session for UDPGW to eliminate TCP HOL blocking,
        // with automatic fallback to primary slot if the server rejects a second login.
        let use_dedicated = self.tcp_slots.len() >= 2;
        let primary_slot = if use_dedicated {
            &self.udpgw_slot
        } else {
            &self.tcp_slots[0]
        };

        for attempt in 0..2 {
            let handle = match self.get_or_connect_slot(primary_slot).await {
                Ok(h) => h,
                Err(err) if use_dedicated => {
                    log::warn!("Dedicated UDPGW SSH session failed ({err}), falling back to primary session");
                    self.get_or_connect_slot(&self.tcp_slots[0]).await?
                }
                Err(err) => return Err(err),
            };
            let channel_result = match timeout(
                SSH_CHANNEL_OPEN_TIMEOUT,
                handle.channel_open_direct_tcpip("127.0.0.1", port as u32, "127.0.0.1", 0),
            )
            .await
            {
                Ok(Ok(channel)) => Ok(channel),
                Ok(Err(err)) => Err(io::Error::new(io::ErrorKind::BrokenPipe, err.to_string())),
                Err(_) => Err(io::Error::new(io::ErrorKind::TimedOut, "SSH UDPGW channel open timed out")),
            };
            match channel_result {
                Ok(ch) => {
                    log::info!("UDPGW channel opened to 127.0.0.1:{port}");
                    return Ok(ch);
                }
                Err(err) => {
                    log::warn!("SSH UDPGW channel open failed (attempt {}): {}", attempt + 1, err);
                    let mut guard = primary_slot.lock().await;
                    if guard.as_ref().is_some_and(|h| Arc::ptr_eq(h, &handle)) {
                        *guard = None;
                    }
                    if attempt == 1 {
                        return Err(io::Error::new(io::ErrorKind::BrokenPipe, err.to_string()));
                    }
                }
            }
        }
        unreachable!()
    }

    pub async fn reset_all(&self) {
        for slot in &self.tcp_slots {
            *slot.lock().await = None;
        }
        *self.udpgw_slot.lock().await = None;
    }

    async fn get_or_connect_slot(
        &self,
        slot: &Mutex<Option<Arc<Handle<ClientHandler>>>>,
    ) -> io::Result<Arc<Handle<ClientHandler>>> {
        let mut guard = slot.lock().await;
        if let Some(existing) = guard.as_ref() {
            if !existing.is_closed() {
                return Ok(Arc::clone(existing));
            }
        }
        let fresh = Arc::new(self.connect_session().await?);
        *guard = Some(Arc::clone(&fresh));
        Ok(fresh)
    }

    async fn connect_session(&self) -> io::Result<Handle<ClientHandler>> {
        let connect_started = Instant::now();
        begin_transport_diagnostics(connect_started);
        let stream = open_transport(&self.cfg, &self.protector).await?;
        let transport_returned_at = Instant::now();
        let wire_capture = Arc::new(std::sync::Mutex::new(WireCapture::default()));
        let tee_stream = TeeStream::new(stream, wire_capture.clone(), connect_started);

        let mut preferred = Preferred::default();
        preferred.cipher = Cow::Borrowed(&[
            cipher::AES_128_GCM,
            cipher::AES_256_GCM,
            cipher::CHACHA20_POLY1305,
            cipher::AES_128_CTR,
            cipher::AES_256_CTR,
        ]);
        preferred.compression = Cow::Borrowed(&[compression::NONE]);

        let window_size = if self.cfg.enhanced { 4 * 1024 * 1024 } else { 2 * 1024 * 1024 };
        let keepalive_secs = if self.cfg.enhanced { 8 } else { 15 };
        let config = Arc::new(client::Config {
            window_size,
            maximum_packet_size: 32 * 1024,
            keepalive_interval: Some(Duration::from_secs(keepalive_secs)),
            keepalive_max: 2,
            nodelay: true,
            preferred,
            ..Default::default()
        });

        let offered = OfferedAlgorithms::from_preferred(&config.preferred);
        let russh_started_at = Instant::now();
        let mut session = match timeout(
            SSH_HANDSHAKE_TIMEOUT,
            client::connect_stream(config, tee_stream, ClientHandler),
        )
        .await
        {
            Err(_) => {
                return Err(io::Error::new(
                    io::ErrorKind::TimedOut,
                    "SSH handshake timed out",
                ));
            }
            Ok(Ok(session)) => session,
            Ok(Err(err)) => {
                let russh_error_at = Instant::now();
                let class = classify_handshake_error(&err);
                let main_diag = transport_diagnostics();
                let wire = wire_capture.lock().map(|c| c.clone()).unwrap_or_default();
                let main_http_status = LAST_HTTP_STATUS.lock().map(|s| s.clone()).unwrap_or_default();
                let probe = probe_handshake(&self.cfg, &self.protector, &offered).await;
                let eager = diagnostic_eager_probe(&self.cfg, &self.protector).await;
                let pipe = diagnostic_pipe_probe(&self.cfg, &self.protector).await;
                let http_status = main_http_status;
                let http_label = if http_status.is_empty() {
                    if self.cfg.transport_mode.trim().eq_ignore_ascii_case("direct") {
                        "direct=no-banner-5s".to_string()
                    } else {
                        "probe=no-http-response-5s".to_string()
                    }
                } else {
                    format!("http={}", escape_summary(&http_status))
                };
                let cfg_summary = diagnostic_config_summary(&self.cfg);
                let sent = if main_diag.sent.is_empty() { "none".to_string() } else { main_diag.sent.clone() };
                let resp = if main_diag.response_headers.is_empty() { "none".to_string() } else { main_diag.response_headers.join("|") };
                let path = match main_diag.path.as_str() {
                    "101" | "200+peek-timeout" | "200+eof" | "ssh-banner-direct" | "scan-ssh" | "scan-http" | "error" => main_diag.path.clone(),
                    _ => "error".to_string(),
                };
                let timeline = format!(
                    "tl=tcp_connected:{};payload_written:{};first_byte_read:{};transport_returned:{};russh_start:{};russh_error:{}",
                    main_diag.t_tcp.map(|v| v.to_string()).unwrap_or_else(|| "none".to_string()),
                    main_diag.payload_written_at.map(|v| v.duration_since(connect_started).as_millis().to_string()).unwrap_or_else(|| "none".to_string()),
                    main_diag.first_byte_at.map(|v| v.duration_since(connect_started).as_millis().to_string()).unwrap_or_else(|| "none".to_string()),
                    transport_returned_at.duration_since(connect_started).as_millis(),
                    russh_started_at.duration_since(connect_started).as_millis(),
                    russh_error_at.duration_since(connect_started).as_millis()
                );
                let timing = format!(
                    "t_tcp:{};t_payload_to_first_byte:{};t_first_byte_to_close_or_open:{};bytes_after_headers:{}",
                    main_diag.t_tcp.map(|v| v.to_string()).unwrap_or_else(|| "none".to_string()),
                    main_diag.t_payload_to_first_byte.map(|v| v.to_string()).unwrap_or_else(|| "none".to_string()),
                    main_diag.t_first_byte_to_close_or_open.unwrap_or_else(|| "none".to_string()),
                    main_diag.bytes_after_headers
                );
                let summary = format!(
                    "SSH handshake failed: {err} [class={class}; {http_label}; {probe}; cfg={cfg_summary}; sent={sent}; resp={resp}; path={path}; {timing}; {timeline}; eager={eager}; pipe={pipe}]"
                );
                return Err(io::Error::new(io::ErrorKind::ConnectionRefused, truncate_diagnostic(&summary, 1200)));
            }
        };

        let auth = timeout(
            SSH_AUTH_TIMEOUT,
            session.authenticate_password(&self.cfg.username, &self.cfg.password),
        )
        .await
        .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "SSH authentication timed out"))?
        .map_err(|e| io::Error::new(io::ErrorKind::PermissionDenied, format!("SSH auth error: {e}")))?;

        if !auth.success() {
            return Err(io::Error::new(
                io::ErrorKind::PermissionDenied,
                "SSH authentication rejected",
            ));
        }
        Ok(session)
    }
}


#[derive(Default)]
struct OfferedAlgorithms {
    kex: Vec<String>,
    hostkey: Vec<String>,
    cipher: Vec<String>,
    mac: Vec<String>,
}

impl OfferedAlgorithms {
    fn from_preferred(preferred: &Preferred) -> Self {
        Self {
            kex: preferred.kex.iter().map(|name| name.as_ref().to_owned()).collect(),
            hostkey: preferred.key.iter().map(|algorithm| algorithm.as_str().to_string()).collect(),
            cipher: preferred.cipher.iter().map(|name| name.as_ref().to_owned()).collect(),
            mac: preferred.mac.iter().map(|name| name.as_ref().to_owned()).collect(),
        }
    }
}

#[derive(Default)]
struct ServerAlgorithms {
    lists: [Vec<String>; 10],
}

enum ProbePacket {
    KexInit(ServerAlgorithms),
    Disconnect { reason: u32, description: String },
}

#[derive(Default)]
struct ProbeDetails {
    http_status: String,
    server_ident: String,
    algorithms: Option<ServerAlgorithms>,
    disconnect: Option<String>,
    error: Option<String>,
}

fn classify_handshake_error(error: &russh::Error) -> String {
    match error {
        russh::Error::Disconnect => "Disconnect".to_string(),
        russh::Error::HUP => "HUP".to_string(),
        russh::Error::NoCommonAlgo { kind, .. } => format!("NoCommonAlgo:{kind:?}"),
        russh::Error::ConnectionTimeout => "ConnectionTimeout".to_string(),
        other => format!("Other:{other:?}"),
    }
}

async fn probe_handshake(
    cfg: &SshBridgeConfig,
    protector: &SocketProtector,
    offered: &OfferedAlgorithms,
) -> String {
    let probe = timeout(Duration::from_secs(5), async {
        let transport = open_transport(cfg, protector).await;
        let http_status = LAST_HTTP_STATUS
            .lock()
            .map(|status| status.clone())
            .unwrap_or_default();
        let mut details = ProbeDetails {
            http_status,
            ..ProbeDetails::default()
        };

        let mut stream = match transport {
            Ok(stream) => stream,
            Err(error) => {
                details.error = Some(format!("transport:{error}"));
                return details;
            }
        };

        match read_server_identification(&mut stream).await {
            Ok(ident) => details.server_ident = ident,
            Err(error) => {
                details.error = Some(format!("ident:{error}"));
                return details;
            }
        }

        if let Err(error) = stream.write_all(b"SSH-2.0-RustRayProbe\r\n").await {
            details.error = Some(format!("client-ident:{error}"));
            return details;
        }
        if let Err(error) = stream.flush().await {
            details.error = Some(format!("client-ident-flush:{error}"));
            return details;
        }

        match read_probe_packet(&mut stream).await {
            Ok(ProbePacket::KexInit(algorithms)) => {
                details.algorithms = Some(algorithms);
            }
            Ok(ProbePacket::Disconnect { reason, description }) => {
                details.disconnect = Some(format!("{reason}:{}", sanitize_diagnostic(&description)));
            }
            Err(error) => details.error = Some(format!("packet:{error}")),
        }
        details
    })
    .await;

    match probe {
        Err(_) => {
            if cfg.transport_mode.trim().eq_ignore_ascii_case("direct") {
                "direct=no-banner-5s".to_string()
            } else {
                let status = LAST_HTTP_STATUS.lock().map(|s| s.clone()).unwrap_or_default();
                if status.is_empty() { "probe=no-http-response-5s".to_string() } else { format!("http={}", escape_summary(&status)) }
            }
        },
        Ok(details) => format_probe_summary(details, offered),
    }
}

async fn read_server_identification(stream: &mut crate::transport::BoxedStream) -> io::Result<String> {
    let mut total = 0usize;
    loop {
        let mut line = Vec::with_capacity(128);
        loop {
            let mut byte = [0u8; 1];
            stream.read_exact(&mut byte).await?;
            total += 1;
            if total > 4096 {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "identification preamble exceeded 4KB"));
            }
            if byte[0] == b'\n' {
                break;
            }
            if line.len() >= 255 {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "SSH identification line exceeded 255 bytes"));
            }
            line.push(byte[0]);
        }
        if line.last() == Some(&b'\r') {
            line.pop();
        }
        let text = String::from_utf8_lossy(&line).trim().to_string();
        if text.starts_with("SSH-") {
            return Ok(text);
        }
    }
}

async fn read_probe_packet(stream: &mut crate::transport::BoxedStream) -> io::Result<ProbePacket> {
    let mut length_bytes = [0u8; 4];
    stream.read_exact(&mut length_bytes).await?;
    let packet_length = u32::from_be_bytes(length_bytes) as usize;
    if !(6..=35_000).contains(&packet_length) {
        return Err(io::Error::new(io::ErrorKind::InvalidData, format!("SSH packet length out of range: {packet_length}")));
    }
    let mut packet = vec![0u8; packet_length];
    stream.read_exact(&mut packet).await?;
    parse_probe_packet(&length_bytes, &packet)
}

fn parse_probe_packet(length_bytes: &[u8; 4], packet: &[u8]) -> io::Result<ProbePacket> {
    let packet_length = u32::from_be_bytes(*length_bytes) as usize;
    if packet_length != packet.len() || !(6..=35_000).contains(&packet_length) {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid SSH packet length"));
    }
    let padding_length = packet[0] as usize;
    if padding_length < 4 || padding_length + 1 >= packet.len() {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid SSH packet padding"));
    }
    let payload_end = packet.len() - padding_length;
    let message = packet[1];
    match message {
        20 => {
            if payload_end < 18 {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "truncated SSH_MSG_KEXINIT"));
            }
            let mut offset = 18usize;
            let mut lists: [Vec<String>; 10] = std::array::from_fn(|_| Vec::new());
            for list in &mut lists {
                let value = read_probe_string(packet, &mut offset, payload_end)?;
                let text = std::str::from_utf8(value)
                    .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "non-UTF8 SSH name-list"))?;
                if !text.is_empty() {
                    *list = text.split(',').map(str::to_string).collect();
                }
            }
            if offset + 5 > payload_end {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "truncated SSH_MSG_KEXINIT trailer"));
            }
            Ok(ProbePacket::KexInit(ServerAlgorithms { lists }))
        }
        1 => {
            let mut offset = 2usize;
            if offset + 4 > payload_end {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "truncated SSH_MSG_DISCONNECT reason"));
            }
            let reason = u32::from_be_bytes(packet[offset..offset + 4].try_into().unwrap());
            offset += 4;
            let description = String::from_utf8_lossy(read_probe_string(packet, &mut offset, payload_end)?).to_string();
            let _language = read_probe_string(packet, &mut offset, payload_end)?;
            Ok(ProbePacket::Disconnect { reason, description })
        }
        other => Err(io::Error::new(io::ErrorKind::InvalidData, format!("unexpected SSH message type {other}"))),
    }
}

fn read_probe_string<'a>(packet: &'a [u8], offset: &mut usize, end: usize) -> io::Result<&'a [u8]> {
    if *offset + 4 > end {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "truncated SSH string length"));
    }
    let length = u32::from_be_bytes(packet[*offset..*offset + 4].try_into().unwrap()) as usize;
    *offset += 4;
    let string_end = (*offset).checked_add(length)
        .filter(|value| *value <= end)
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "SSH string exceeds packet boundary"))?;
    let value = &packet[*offset..string_end];
    *offset = string_end;
    Ok(value)
}


fn escape_summary(value: &str) -> String {
    value.chars().map(|c| if c.is_control() || c == ';' { ' ' } else { c }).collect()
}

fn diagnostic_config_summary(cfg: &SshBridgeConfig) -> String {
    let payload = mask_payload(&cfg.payload);
    let proxy = cfg.parsed_proxy().map(|p| {
        if p.auth.is_some() { format!("{}:{}@***", p.host, p.port) } else { format!("{}:{}", p.host, p.port) }
    }).unwrap_or_else(|| "none".to_string());
    format!(
        "transportMode={},payload={},proxy={},sni={},wsHost={},wsPath={},port={},poolSize={},enhanced={}",
        escape_summary(&cfg.transport_mode),
        truncate_diagnostic(&payload.replace("\r", "\\r").replace("\n", "\\n"), 220),
        proxy,
        escape_summary(&cfg.sni),
        escape_summary(&cfg.ws_host),
        escape_summary(&cfg.ws_path),
        cfg.port,
        cfg.pool_size,
        cfg.enhanced
    )
}

fn mask_payload(payload: &str) -> String {
    let mut out = payload.replace("[auth]", "***");
    let mut start = 0usize;
    loop {
        let lower = out.to_ascii_lowercase();
        let Some(pos) = lower[start..].find("proxy-authorization:") else { break; };
        let value_start = start + pos + "proxy-authorization:".len();
        let end = out[value_start..].find('\n').map(|n| value_start+n).unwrap_or(out.len());
        out.replace_range(value_start..end, " ***");
        start = value_start + 4;
        if start >= out.len() { break; }
    }
    out
}

fn format_probe_summary(details: ProbeDetails, offered: &OfferedAlgorithms) -> String {
    let http_status = if details.http_status.is_empty() {
        "none"
    } else {
        details.http_status.as_str()
    };
    let server_ident = if details.server_ident.is_empty() {
        "none"
    } else {
        details.server_ident.as_str()
    };
    let mut fields = vec![
        format!("http={http_status}"),
        format!("server={server_ident}"),
    ];
    if let Some(disconnect) = details.disconnect {
        fields.push(format!("disconnect={disconnect}"));
    }
    if let Some(error) = details.error {
        fields.push(format!("probe_error={}", sanitize_diagnostic(&error)));
    }
    if let Some(server) = details.algorithms {
        let kex = &server.lists[0];
        let hostkey = &server.lists[1];
        let ciphers = merge_names(&server.lists[2], &server.lists[3]);
        let macs = merge_names(&server.lists[4], &server.lists[5]);
        fields.push(format!("kex_common={}", intersection(kex, &offered.kex)));
        fields.push(format!("hostkey_common={}", intersection(hostkey, &offered.hostkey)));
        fields.push(format!("cipher_common={}", intersection(&ciphers, &offered.cipher)));
        fields.push(format!("mac_common={}", intersection(&macs, &offered.mac)));
        fields.push(format!("server_kex={}", compact_names(kex)));
        fields.push(format!("server_mac={}", compact_names(&macs)));
    }
    truncate_diagnostic(&fields.join("; "), 680)
}

fn merge_names(first: &[String], second: &[String]) -> Vec<String> {
    let mut merged = first.to_vec();
    for name in second {
        if !merged.contains(name) {
            merged.push(name.clone());
        }
    }
    merged
}

fn intersection(server: &[String], offered: &[String]) -> String {
    let common: Vec<&str> = server.iter()
        .filter(|name| offered.iter().any(|candidate| candidate == *name))
        .map(String::as_str)
        .collect();
    if common.is_empty() { "none".to_string() } else { common.join(",") }
}

fn compact_names(names: &[String]) -> String {
    let joined = names.iter().take(8).cloned().collect::<Vec<_>>().join(",");
    if names.len() > 8 { format!("{joined},...") } else { joined }
}

fn sanitize_diagnostic(value: &str) -> String {
    value.chars()
        .map(|ch| if ch.is_control() || ch == ';' { ' ' } else { ch })
        .collect::<String>()
}

fn truncate_diagnostic(value: &str, max_chars: usize) -> String {
    let mut output = value.to_string();
    if output.chars().count() > max_chars {
        let mut end = 0usize;
        for (index, ch) in output.char_indices().take_while(|(_, _)| true).take(max_chars - 3) {
            end = index + ch.len_utf8();
        }
        output.truncate(end);
        output.push_str("...");
    }
    output
}

#[cfg(test)]
mod probe_parser_tests {
    use super::*;

    fn push_string(output: &mut Vec<u8>, value: &[u8]) {
        output.extend_from_slice(&(value.len() as u32).to_be_bytes());
        output.extend_from_slice(value);
    }

    #[test]
    fn parses_synthetic_kexinit_packet() {
        let names = [
            b"curve25519-sha256,diffie-hellman-group14-sha1".as_slice(),
            b"ssh-ed25519,ssh-rsa".as_slice(),
            b"aes128-ctr".as_slice(),
            b"aes256-ctr".as_slice(),
            b"hmac-sha2-256".as_slice(),
            b"hmac-sha1".as_slice(),
            b"none".as_slice(),
            b"none".as_slice(),
            b"".as_slice(),
            b"".as_slice(),
        ];
        let mut packet = vec![4u8, 20u8];
        packet.extend_from_slice(&[0xA5; 16]);
        for name_list in names {
            push_string(&mut packet, name_list);
        }
        packet.push(0); // first_kex_packet_follows
        packet.extend_from_slice(&[0, 0, 0, 0]); // reserved
        packet.extend_from_slice(&[0xEE; 4]); // padding
        let length = (packet.len() as u32).to_be_bytes();
        let parsed = parse_probe_packet(&length, &packet).expect("synthetic KEXINIT should parse");
        match parsed {
            ProbePacket::KexInit(parsed) => {
                assert_eq!(parsed.lists[0].join(","), "curve25519-sha256,diffie-hellman-group14-sha1");
                assert_eq!(parsed.lists[1].join(","), "ssh-ed25519,ssh-rsa");
                assert_eq!(parsed.lists[4].join(","), "hmac-sha2-256");
                assert_eq!(parsed.lists[5].join(","), "hmac-sha1");
            }
            ProbePacket::Disconnect { .. } => panic!("expected KEXINIT"),
        }
    }
}
