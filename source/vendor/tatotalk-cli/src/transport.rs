// MTProto 2.0 transport: Obfuscated2, Abridged, SOCKS5, state machine, and RPC calls

use std::fs;
use std::io::{Read, Write};
use std::net::{TcpStream, SocketAddr};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use crate::crypto;
use crate::tl::TLReader;

pub const DEFAULT_HOST: &str = "13.248.205.64";
pub const DEFAULT_PORT: u16 = 20334;
pub const DEFAULT_SALT: u64 = 0;
/// DC endpoint candidates (2026-11-20: the default IP was RST; the GUI's live peer 13.248.181.102 works).
/// Order: last successful endpoint > GUI-observed endpoint > static candidates. Error only after every handshake fails.
pub const ENDPOINT_CANDIDATES: &[&str] = &[
    "99.83.190.138:20334",
    "166.117.108.78:20334",
    "13.248.181.102:20334",
    "15.197.85.156:20335",
    "13.248.205.64:20334",
    "99.83.238.191:20335",
];

/// Scan netstat output for peers another process has ESTABLISHED to :20334/:20335, and use them as candidate endpoints.
/// DC IPs change; the peer the GUI is connected to right now is the one that currently works.
fn gui_endpoint_candidates(netstat_out: &str) -> Vec<String> {
    let mut out = vec![];
    for line in netstat_out.lines() {
        if !(line.contains("ESTABLISHED")) {
            continue;
        }
        let f: Vec<&str> = line.split_whitespace().collect();
        if f.len() < 3 {
            continue;
        }
        let remote = f[2];
        let (ip, port) = match remote.rsplit_once(':') {
            Some(v) => v,
            None => continue,
        };
        if port != "20334" && port != "20335" {
            continue;
        }
        if ip == DEFAULT_HOST || ip.starts_with("127.") || ip.starts_with("0.") {
            continue;
        }
        let ep = format!("{}:{}", ip, port);
        if !out.contains(&ep) {
            out.push(ep);
        }
    }
    out
}

/// Connection-path candidates: if a proxy is set explicitly or via the environment, **automatically fall back to direct** after the proxy fails;
/// with no proxy, use direct only (never guess a local port — "something is listening" is not a usable proxy, and ownership cannot be determined).
fn proxy_variants(explicit: Option<&str>) -> Vec<Option<String>> {
    let mut out: Vec<Option<String>> = Vec::new();
    if let Some(p) = explicit {
        let t = p.trim();
        if !t.is_empty() && !t.eq_ignore_ascii_case("none") && !t.eq_ignore_ascii_case("direct") {
            out.push(Some(t.to_string()));
        }
    }
    out.push(None); // Direct-connect fallback (always kept)
    out
}

/// Endpoint candidate order: last_good first (highest hit rate), then the GUI-observed peer, then the static list.
fn endpoint_candidates(last_good: Option<&str>, netstat_out: Option<&str>) -> Vec<String> {
    let mut eps: Vec<String> = vec![];
    if let Some(l) = last_good {
        if !l.trim().is_empty() {
            eps.push(l.trim().to_string());
        }
    }
    if let Some(o) = netstat_out {
        for ep in gui_endpoint_candidates(o) {
            if !eps.contains(&ep) {
                eps.push(ep);
            }
        }
    }
    for c in ENDPOINT_CANDIDATES {
        let ep = c.to_string();
        if !eps.contains(&ep) {
            eps.push(ep);
        }
    }
    eps
}

fn endpoint_state_path() -> Option<std::path::PathBuf> {
    crate::config::data_dir().map(|mut p| {
        let _ = std::fs::create_dir_all(&p);
        p.push("endpoint.json");
        p
    })
}

fn load_last_good_endpoint() -> Option<String> {
    let p = endpoint_state_path()?;
    let t = std::fs::read_to_string(p).ok()?;
    let pos = t.find("\"endpoint\":\"")?;
    let rest = &t[pos + 12..];
    let end = rest.find('"')?;
    let v = &rest[..end];
    if v.is_empty() {
        None
    } else {
        Some(v.to_string())
    }
}

fn save_last_good_endpoint(ep: &str) {
    let Some(p) = endpoint_state_path() else { return };
    let _ = std::fs::write(p, format!("{{\"endpoint\":\"{}\"}}\n", ep));
}

/// Probe the endpoint the GUI is using via netstat (hidden window).
#[allow(dead_code)]
fn probe_gui_endpoint() -> Option<String> {
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        let out = std::process::Command::new("netstat")
            .arg("-ano")
            .creation_flags(CREATE_NO_WINDOW)
            .output()
            .ok()?;
        let s = String::from_utf8_lossy(&out.stdout).to_string();
        gui_endpoint_candidates(&s).into_iter().next()
    }
    #[cfg(not(windows))]
    {
        None
    }
}
// auth_key_id is computed dynamically from authkey.bin via calc_key_id().

// Common MTProto constructors
pub const CTOR_PING: u32 = 0x7ABE77EC;
pub const CTOR_PONG: u32 = 0x347773C5;
pub const CTOR_NEW_SESSION_CREATED: u32 = 0x9EC20908;
pub const CTOR_BAD_SERVER_SALT: u32 = 0xEDAB447B;
pub const CTOR_MSGS_ACK: u32 = 0x62D6B459;
pub const CTOR_VECTOR: u32 = 0x1CB5C415;
pub const CTOR_BAD_MSG_NOTIFICATION: u32 = 0xA7EFF811;
pub const CTOR_MSG_CONTAINER: u32 = 0x73F1F8DC;

/// Build a valid `msgs_ack#62d6b459 msg_ids:Vector<long>` (must include Vector constructor 0x1CB5C415).
/// Older builds omitted the Vector constructor. Since 2026-11-28 the server strictly checks TL and replies to a malformed ack with an unencrypted -404, then drops the connection,
/// so the second RPC on the same connection (getUsers for status, getHistory for history, and so on) all fail.
fn build_msgs_ack(msg_id: i64) -> Vec<u8> {
    let mut ack = Vec::with_capacity(20);
    ack.extend_from_slice(&CTOR_MSGS_ACK.to_le_bytes());
    ack.extend_from_slice(&CTOR_VECTOR.to_le_bytes());
    ack.extend_from_slice(&1u32.to_le_bytes());
    ack.extend_from_slice(&msg_id.to_le_bytes());
    ack
}
pub const CTOR_RPC_RESULT: u32 = 0xF35C6D01;
pub const CTOR_RPC_ERROR: u32 = 0x2144CA19;
pub const CTOR_GZIP_PACKED: u32 = 0x3072C41E;
pub const CTOR_GZIP_PACKED_ALT: u32 = 0x3072CFA1;
/// A gzip-packed RPC response is bounded by the 16 MiB frame limit before
/// decompression, but can still expand by several orders of magnitude. Refuse
/// anything beyond 64 MiB so a malicious or broken server cannot exhaust memory.
const MAX_GZIP_DECOMPRESSED: u64 = 64 * 1024 * 1024;

pub struct PotatoConnection {
    pub host: String,
    pub port: u16,
    pub proxy_str: Option<String>,
    pub auth_key: [u8; 256],
    pub key_id: u64,
    pub server_salt: u64,
    pub session_id: u64,
    pub msg_id: i64,
    pub seq_no: i32,
    pub time_offset: i64,
    stream: TcpStream,
    enc: crypto::Aes256Ctr,
    dec: crypto::Aes256Ctr,
    /// Server-pushed updates packets (collected during invoke/poll for the upper layer to parse typing/upload state)
    pub pending_updates: Vec<Vec<u8>>,
}

fn parse_bad_msg_notification(body: &[u8]) -> Option<(i64, i32, i32)> {
    if body.len() < 20 {
        return None;
    }
    let ctor = u32::from_le_bytes([body[0], body[1], body[2], body[3]]);
    if ctor != CTOR_BAD_MSG_NOTIFICATION {
        return None;
    }
    let bad_msg_id = i64::from_le_bytes([
        body[4], body[5], body[6], body[7], body[8], body[9], body[10], body[11],
    ]);
    let bad_msg_seqno = i32::from_le_bytes([body[12], body[13], body[14], body[15]]);
    let error_code = i32::from_le_bytes([body[16], body[17], body[18], body[19]]);
    Some((bad_msg_id, bad_msg_seqno, error_code))
}

fn calc_time_offset(server_msg_id: i64, local_now_sec: i64) -> i64 {
    (server_msg_id >> 32) - local_now_sec
}

fn compute_msg_id(local_now_sec: i64, time_offset: i64, prev_msg_id: i64) -> i64 {
    let adj = local_now_sec.saturating_add(time_offset).max(1);
    let mut mid = (adj << 32) & !3;
    if mid <= prev_msg_id {
        mid = prev_msg_id + 4;
    }
    mid
}

fn unpack_msg_container(body: &[u8]) -> Option<Vec<(i64, Vec<u8>)>> {
    if body.len() < 8 {
        return None;
    }
    let ctor = u32::from_le_bytes([body[0], body[1], body[2], body[3]]);
    if ctor != CTOR_MSG_CONTAINER {
        return None;
    }
    let count = u32::from_le_bytes([body[4], body[5], body[6], body[7]]) as usize;
    if count > 256 {
        return None;
    }
    let mut pos = 8usize;
    let mut out = Vec::with_capacity(count);
    for _ in 0..count {
        if pos + 16 > body.len() {
            return None;
        }
        let msg_id = i64::from_le_bytes([
            body[pos],
            body[pos + 1],
            body[pos + 2],
            body[pos + 3],
            body[pos + 4],
            body[pos + 5],
            body[pos + 6],
            body[pos + 7],
        ]);
        let _seqno = i32::from_le_bytes([body[pos + 8], body[pos + 9], body[pos + 10], body[pos + 11]]);
        let len = u32::from_le_bytes([body[pos + 12], body[pos + 13], body[pos + 14], body[pos + 15]]) as usize;
        pos += 16;
        if pos.checked_add(len).map_or(true, |end| end > body.len()) {
            return None;
        }
        out.push((msg_id, body[pos..pos + len].to_vec()));
        pos += len;
    }
    Some(out)
}

fn debug_enabled() -> bool {
    std::env::var("TATOTALK_DEBUG")
        .map(|v| v == "1" || v.eq_ignore_ascii_case("true"))
        .unwrap_or(false)
}

impl PotatoConnection {
    pub fn new(proxy: Option<&str>, timeout_secs: u64) -> Result<Self, String> {
        Self::new_at(proxy, timeout_secs, None)
    }

    /// Allows an explicit endpoint, `endpoint = Some("99.83.238.191:20335")`.
    /// Fetching a file from another DC requires connecting to **that DC**;
    /// otherwise the server silently does not reply to upload.getFile.
    pub fn new_at(
        proxy: Option<&str>,
        timeout_secs: u64,
        endpoint: Option<&str>,
    ) -> Result<Self, String> {
        // No failover when an endpoint is explicit (cross-DC file upload and similar cases must use the given endpoint)
        if let Some(ep) = endpoint {
            return Self::new_endpoint(proxy, timeout_secs, ep);
        }
        let dbg = debug_enabled();
        if dbg {
            eprintln!("[endpoint] new_at entered, probing endpoints");
        }
        // Explicit Option<String>: on non-Windows the branch is only `None`, so rustc
        // cannot infer T without a type annotation.
        let netstat_out: Option<String> = {
            #[cfg(windows)]
            {
                use std::os::windows::process::CommandExt;
                const CREATE_NO_WINDOW: u32 = 0x0800_0000;
                std::process::Command::new("netstat")
                    .arg("-ano")
                    .creation_flags(CREATE_NO_WINDOW)
                    .output()
                    .ok()
                    .map(|o| String::from_utf8_lossy(&o.stdout).to_string())
            }
            #[cfg(not(windows))]
            {
                None
            }
        };
        let eps = endpoint_candidates(load_last_good_endpoint().as_deref(), netstat_out.as_deref());
        let paths = proxy_variants(proxy);
        if dbg {
            eprintln!(
                "[endpoint] candidates: {} (paths: {})",
                eps.join(" -> "),
                paths
                    .iter()
                    .map(|p| p.clone().unwrap_or_else(|| "direct".to_string()))
                    .collect::<Vec<_>>()
                    .join(" -> ")
            );
        }
        let mut errors: Vec<String> = vec![];
        let sel_timeout = timeout_secs.min(12).max(5);
        for path in &paths {
            for ep in &eps {
                let label = path.clone().unwrap_or_else(|| "direct".to_string());
                if dbg {
                    eprintln!(
                        "[endpoint] trying {} via {} (handshake timeout {}s)",
                        ep, label, sel_timeout
                    );
                }
                match Self::new_endpoint(path.as_deref(), sel_timeout, ep) {
                    Ok(c) => {
                        save_last_good_endpoint(ep);
                        return Ok(c);
                    }
                    Err(e) => {
                        eprintln!("[endpoint] {} via {} failed: {}", ep, label, e);
                        errors.push(format!("{} via {}: {}", ep, label, e));
                    }
                }
            }
            // Entire proxy-path round failed -> log and switch to direct
            if path.is_some() {
                eprintln!("[endpoint] all proxy paths failed, falling back to direct and retrying");
            }
        }
        Err(format!(
            "handshake failed for every endpoint and path ({} endpoints x {} paths): {}",
            eps.len(),
            paths.len(),
            errors.join(" | ")
        ))
    }

    /// Connect to a single endpoint (the original new_at body).
    fn new_endpoint(
        proxy: Option<&str>,
        timeout_secs: u64,
        endpoint: &str,
    ) -> Result<Self, String> {
        let auth_key = load_or_extract_auth_key()?;
        let key_id = calc_key_id(&auth_key);
        if key_id == 0 {
            return Err("invalid AuthKey: computed key_id is 0".to_string());
        }
        if debug_enabled() {
            eprintln!(
                "[auth] AuthKey loaded, key_id=0x{:016X}",
                key_id
            );
        }
        if let Ok(expect_hex) = std::env::var("TATOTALK_EXPECT_KEY_ID") {
            let trimmed = expect_hex.trim().trim_start_matches("0x").trim_start_matches("0X");
            if !trimmed.is_empty() {
                let expect = u64::from_str_radix(trimmed, 16)
                    .map_err(|_| format!("invalid TATOTALK_EXPECT_KEY_ID format: {}", expect_hex))?;
                if key_id != expect {
                    return Err(format!("AuthKey ID 0x{:016X} does not match expected 0x{:016X}", key_id, expect));
                }
            }
        }

        let (h, p) = endpoint
            .rsplit_once(':')
            .ok_or_else(|| format!("endpoint must be host:port, got '{}'", endpoint))?;
        let port_num: u16 = p
            .parse()
            .map_err(|_| format!("invalid port: {}", p))?;
        let (host_owned, port_v) = (h.to_string(), port_num);
        let host: &str = &host_owned;
        let port = port_v;
        let timeout = Duration::from_secs(timeout_secs);

        // Open TCP (direct or SOCKS5)
        let (mut stream, effective_proxy) = connect_stream(host, port, proxy, timeout)?;
        stream.set_read_timeout(Some(timeout)).ok();
        stream.set_write_timeout(Some(timeout)).ok();

        // Build the 64-byte Obfuscated2 header
        let mut hdr = [0u8; 64];
        loop {
            fill_random(&mut hdr);
            if hdr[0] != 0xEF && &hdr[0..4] != b"GET " && &hdr[0..4] != b"POST" && &hdr[0..4] != b"PVrG" {
                break;
            }
        }

        let mut enc_key = [0u8; 32];
        let mut enc_iv = [0u8; 16];
        enc_key.copy_from_slice(&hdr[8..40]);
        enc_iv.copy_from_slice(&hdr[40..56]);

        // Authoritative decrypt-key derivation: reverse the 48 bytes of hdr[8..56] as a whole
        let mut rev48 = [0u8; 48];
        rev48.copy_from_slice(&hdr[8..56]);
        rev48.reverse();
        let mut dec_key = [0u8; 32];
        let mut dec_iv = [0u8; 16];
        dec_key.copy_from_slice(&rev48[0..32]);
        dec_iv.copy_from_slice(&rev48[32..48]);

        let mut enc = crypto::Aes256Ctr::new(&enc_key, &enc_iv);
        let dec = crypto::Aes256Ctr::new(&dec_key, &dec_iv);

        // Encrypt the last 8 bytes and replace them; never write a 0xEF overwrite marker
        let mut keystream_hdr = hdr;
        enc.apply(&mut keystream_hdr);
        hdr[56..64].copy_from_slice(&keystream_hdr[56..64]);

        stream.write_all(&hdr).map_err(|e| format!("failed to send Obfuscated2 header: {}", e))?;

        if debug_enabled() {
            eprintln!(
                "[obfuscated2] 64-byte header sent to {}:{} | key_id=0x{:016X}",
                host, port, key_id
            );
        }

        let mut sess_bytes = [0u8; 8];
        fill_random(&mut sess_bytes);
        let session_id = u64::from_le_bytes(sess_bytes);

        let mut conn = PotatoConnection {
            host: host.to_string(),
            port,
            proxy_str: effective_proxy,
            auth_key,
            key_id,
            server_salt: DEFAULT_SALT,
            session_id,
            msg_id: 0,
            seq_no: 0,
            time_offset: 0,
            stream,
            enc,
            dec,
            pending_updates: Vec::new(),
        };

        // Handshake state machine
        conn.handshake()?;

        Ok(conn)
    }

    /// Reuse the existing auth_key and re-establish TCP + obfuscated2 (new session_id).
    /// Full endpoint rediscovery: unlike `reconnect` (retries only the current host), this walks
    /// last_good -> GUI-observed peer -> static candidates (used when daemon snapshots fail repeatedly).
    /// It follows a DC IP change or the GUI coming back online. Connections opened with an explicit --endpoint do not use this method.
    pub fn reconnect_full(&mut self, timeout_secs: u64) -> Result<(), String> {
        let nc = Self::new_at(self.proxy_str.as_deref(), timeout_secs, None)?;
        *self = nc;
        Ok(())
    }

    /// upload.getFile silent timeouts leave this connection's socket unusable,
    /// so probing several location variants in a row requires one new connection per request.
    pub fn reconnect(&mut self, timeout_secs: u64) -> Result<(), String> {
        let timeout = Duration::from_secs(timeout_secs);
        let (mut stream, effective_proxy) =
            connect_stream(&self.host, self.port, self.proxy_str.as_deref(), timeout)?;
        stream.set_read_timeout(Some(timeout)).ok();
        stream.set_write_timeout(Some(timeout)).ok();

        let mut hdr = [0u8; 64];
        loop {
            fill_random(&mut hdr);
            if hdr[0] != 0xEF && &hdr[0..4] != b"GET " && &hdr[0..4] != b"POST" && &hdr[0..4] != b"PVrG" {
                break;
            }
        }
        let mut enc_key = [0u8; 32];
        let mut enc_iv = [0u8; 16];
        enc_key.copy_from_slice(&hdr[8..40]);
        enc_iv.copy_from_slice(&hdr[40..56]);
        let mut rev48 = [0u8; 48];
        rev48.copy_from_slice(&hdr[8..56]);
        rev48.reverse();
        let mut dec_key = [0u8; 32];
        let mut dec_iv = [0u8; 16];
        dec_key.copy_from_slice(&rev48[0..32]);
        dec_iv.copy_from_slice(&rev48[32..48]);
        let mut enc = crypto::Aes256Ctr::new(&enc_key, &enc_iv);
        let dec = crypto::Aes256Ctr::new(&dec_key, &dec_iv);
        let mut keystream_hdr = hdr;
        enc.apply(&mut keystream_hdr);
        hdr[56..64].copy_from_slice(&keystream_hdr[56..64]);
        stream
            .write_all(&hdr)
            .map_err(|e| format!("reconnect failed to send Obfuscated2 header: {}", e))?;

        if debug_enabled() {
            eprintln!(
                "[reconnect] Obfuscated2 header sent to {}:{}",
                self.host, self.port
            );
        }

        let mut sess_bytes = [0u8; 8];
        fill_random(&mut sess_bytes);
        self.session_id = u64::from_le_bytes(sess_bytes);
        let now_sec = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_secs();
        self.msg_id = (((now_sec as i64).saturating_add(self.time_offset).max(1) << 32) & !3) + 262144;
        self.seq_no = 0;
        self.server_salt = DEFAULT_SALT;
        self.stream = stream;
        self.enc = enc;
        self.dec = dec;
        self.proxy_str = effective_proxy;
        self.handshake()
    }

    pub fn set_io_timeout(&self, timeout: Duration) -> std::io::Result<()> {
        self.stream.set_read_timeout(Some(timeout))?;
        self.stream.set_write_timeout(Some(timeout))
    }

    fn handshake(&mut self) -> Result<(), String> {
        if debug_enabled() {
            eprintln!(
                "[handshake] start | salt=0x{:016X} session=0x{:016X} time_offset={}s key_id=0x{:016X}",
                self.server_salt, self.session_id, self.time_offset, self.key_id
            );
        }

        let mut ping_payload = Vec::with_capacity(12);
        ping_payload.extend_from_slice(&CTOR_PING.to_le_bytes());
        ping_payload.extend_from_slice(&0x12345678u64.to_le_bytes());

        let mut last_ctor: Option<u32> = None;
        let mut last_err: Option<String> = None;

        for attempt in 0..10 {
            if debug_enabled() {
                eprintln!("[handshake] attempt {}/10, sending ping", attempt + 1);
            }
            let _mid = self.send_raw(&ping_payload)?;
            let (rmid, body) = match self.recv_raw() {
                Ok(res) => res,
                Err(e) => {
                    if debug_enabled() {
                        eprintln!("[handshake] recv_raw failed on attempt {}: {}", attempt + 1, e);
                    }
                    last_err = Some(e);
                    break;
                }
            };
            let items = unpack_msg_container(&body).unwrap_or_else(|| vec![(rmid, body)]);
            for (item_mid, item_body) in items {
                if item_body.len() < 4 {
                    continue;
                }
                let ctor = u32::from_le_bytes([item_body[0], item_body[1], item_body[2], item_body[3]]);
                last_ctor = Some(ctor);
                if debug_enabled() {
                    eprintln!(
                        "[handshake] received ctor=0x{:08X} len={} mid={}",
                        ctor, item_body.len(), item_mid
                    );
                }
                if ctor == CTOR_PONG {
                    if debug_enabled() {
                        eprintln!("[handshake] PONG received, handshake OK");
                    }
                    return Ok(());
                }
                if ctor == CTOR_NEW_SESSION_CREATED && item_body.len() >= 28 {
                    let salt = u64::from_le_bytes([
                        item_body[20], item_body[21], item_body[22], item_body[23],
                        item_body[24], item_body[25], item_body[26], item_body[27],
                    ]);
                    self.server_salt = salt;
                    if debug_enabled() {
                        eprintln!("[handshake] NEW_SESSION_CREATED, new salt=0x{:016X}", salt);
                    }
                    let ack = build_msgs_ack(item_mid);
                    self.send_raw_seq(&ack, Some(0)).ok();
                    continue;
                }
                if ctor == CTOR_BAD_SERVER_SALT && item_body.len() >= 28 {
                    let salt = u64::from_le_bytes([
                        item_body[20], item_body[21], item_body[22], item_body[23],
                        item_body[24], item_body[25], item_body[26], item_body[27],
                    ]);
                    self.server_salt = salt;
                    if debug_enabled() {
                        eprintln!("[handshake] BAD_SERVER_SALT, new salt=0x{:016X}", salt);
                    }
                    continue;
                }
                if let Some((_bad_id, _bad_seq, err_code)) = parse_bad_msg_notification(&item_body) {
                    if debug_enabled() {
                        eprintln!("[handshake] BAD_MSG_NOTIFICATION error_code={}", err_code);
                    }
                    if err_code == 16 || err_code == 17 {
                        let local_now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_secs() as i64;
                        self.time_offset = calc_time_offset(item_mid, local_now);
                        self.msg_id = 0;
                        self.seq_no = 0;
                        let mut sess_bytes = [0u8; 8];
                        fill_random(&mut sess_bytes);
                        self.session_id = u64::from_le_bytes(sess_bytes);
                    } else if err_code == 32 || err_code == 33 {
                        self.seq_no = 0;
                        let mut sess_bytes = [0u8; 8];
                        fill_random(&mut sess_bytes);
                        self.session_id = u64::from_le_bytes(sess_bytes);
                    }
                }
            }
        }

        Err(format!(
            "handshake did not finish within the attempt limit, salt=0x{:016X}, time_offset={}s, last_ctor={}, last_err={}",
            self.server_salt,
            self.time_offset,
            last_ctor.map(|c| format!("0x{:08X}", c)).unwrap_or_else(|| "none".to_string()),
            last_err.as_deref().unwrap_or("none")
        ))
    }

    pub fn send_raw(&mut self, payload: &[u8]) -> Result<i64, String> {
        self.send_raw_seq(payload, None)
    }

    /// `seq_override = Some(0)` is for **non-content messages** (msgs_ack and similar):
    /// MTProto requires seq_no = 0 for non-content messages; acks used to use an incrementing odd seq_no, which is a protocol violation.
    pub fn send_raw_seq(&mut self, payload: &[u8], seq_override: Option<u32>) -> Result<i64, String> {
        let now_sec = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_secs() as i64;
        let mid = compute_msg_id(now_sec, self.time_offset, self.msg_id);
        self.msg_id = mid;

        let seq = match seq_override {
            Some(s) => s,
            None => {
                let s = (self.seq_no * 2 + 1) as u32;
                self.seq_no += 1;
                s
            }
        };

        let mut inner = Vec::with_capacity(32 + payload.len() + 32);
        inner.extend_from_slice(&self.server_salt.to_le_bytes());
        inner.extend_from_slice(&self.session_id.to_le_bytes());
        inner.extend_from_slice(&mid.to_le_bytes());
        inner.extend_from_slice(&seq.to_le_bytes());
        inner.extend_from_slice(&(payload.len() as u32).to_le_bytes());
        inner.extend_from_slice(payload);

        // Pad to a multiple of 16 bytes and at least 12 bytes (true random padding, matching Python os.urandom)
        let mut pad = 16 - (inner.len() % 16);
        if pad < 12 { pad += 16; }
        let mut pad_bytes = vec![0u8; pad];
        fill_random(&mut pad_bytes);
        inner.extend_from_slice(&pad_bytes);

        // Compute msg_key = sha256(auth_key[88..120] + inner)[0..16]
        let mut to_hash = Vec::with_capacity(32 + inner.len());
        to_hash.extend_from_slice(&self.auth_key[88..120]);
        to_hash.extend_from_slice(&inner);
        let full_hash = crypto::sha256(&to_hash);
        let mut msg_key = [0u8; 16];
        msg_key.copy_from_slice(&full_hash[0..16]);

        let (ak, aiv) = crypto::prepare_aes(&self.auth_key, &msg_key, false);
        let encrypted = crypto::aes_ige_encrypt(&inner, &ak, &aiv);

        let mut enc_body = Vec::with_capacity(8 + 16 + encrypted.len());
        enc_body.extend_from_slice(&self.key_id.to_le_bytes());
        enc_body.extend_from_slice(&msg_key);
        enc_body.extend_from_slice(&encrypted);

        let n = enc_body.len() / 4;
        let mut frame = Vec::with_capacity(4 + enc_body.len());
        if n < 0x7F {
            frame.push(n as u8);
        } else {
            frame.push(0x7F);
            frame.push((n & 0xFF) as u8);
            frame.push(((n >> 8) & 0xFF) as u8);
            frame.push(((n >> 16) & 0xFF) as u8);
        }
        frame.extend_from_slice(&enc_body);

        self.enc.apply(&mut frame);
        self.stream.write_all(&frame).map_err(|e| format!("failed to send data: {}", e))?;

        if debug_enabled() {
            eprintln!(
                "[send_raw] mid={} seq={} payload_len={} frame_len={}",
                mid, seq, payload.len(), frame.len()
            );
        }

        Ok(mid)
    }

    pub fn recv_raw(&mut self) -> Result<(i64, Vec<u8>), String> {
        if debug_enabled() {
            eprintln!("[recv_raw] waiting for first frame byte...");
        }
        let mut first = [0u8; 1];
        self.stream.read_exact(&mut first).map_err(|e| {
            if debug_enabled() {
                eprintln!(
                    "[recv_raw] ERROR reading first byte: {} (kind={:?})",
                    e,
                    e.kind()
                );
            }
            format!("failed to read frame-length first byte: {}", e)
        })?;
        let first_raw = first[0];
        self.dec.apply(&mut first);

        if debug_enabled() {
            eprintln!(
                "[recv_raw] first byte ok: raw=0x{:02X} -> len_code=0x{:02X}",
                first_raw, first[0]
            );
        }

        let n = if first[0] < 0x7F {
            (first[0] as usize) * 4
        } else {
            let mut ext = [0u8; 3];
            self.stream.read_exact(&mut ext).map_err(|e| format!("failed to read extended frame length: {}", e))?;
            if [first_raw, ext[0], ext[1], ext[2]] == [0x6C, 0xFE, 0xFF, 0xFF] {
                return Err("server returned unencrypted transport error -404 (request TL format or session rejected)".to_string());
            }
            self.dec.apply(&mut ext);
            let b0 = ext[0] as usize;
            let b1 = ext[1] as usize;
            let b2 = ext[2] as usize;
            ((b2 << 16) | (b1 << 8) | b0) * 4
        };

        if n > 16 * 1024 * 1024 {
            return Err(format!("frame length abnormally large ({} bytes); may be an unencrypted error or a desynchronized connection", n));
        }

        if debug_enabled() {
            eprintln!("[recv_raw] frame length = {} bytes", n);
        }

        let mut buf = vec![0u8; n];
        self.stream.read_exact(&mut buf).map_err(|e| format!("failed to read message body: {}", e))?;
        self.dec.apply(&mut buf);

        if buf.len() < 24 {
            return Err("message too short".to_string());
        }
        if (buf.len() - 24) % 16 != 0 {
            return Err(format!("ciphertext length is not 16-byte aligned ({} bytes); may be an unencrypted transport error", buf.len() - 24));
        }

        let mut msg_key = [0u8; 16];
        msg_key.copy_from_slice(&buf[8..24]);

        let (dk, div) = crypto::prepare_aes(&self.auth_key, &msg_key, true);
        let plain = crypto::aes_ige_decrypt(&buf[24..], &dk, &div);

        if plain.len() < 32 {
            return Err("decrypted plaintext too short".to_string());
        }

        let mid = i64::from_le_bytes([plain[16], plain[17], plain[18], plain[19], plain[20], plain[21], plain[22], plain[23]]);
        let mlen = u32::from_le_bytes([plain[28], plain[29], plain[30], plain[31]]) as usize;

        if plain.len() < 32 + mlen {
            return Err("plaintext length too short".to_string());
        }

        if debug_enabled() {
            eprintln!(
                "[recv_raw] OK mid={} body_len={} (total_plain={})",
                mid, mlen, plain.len()
            );
        }

        Ok((mid, plain[32..32 + mlen].to_vec()))
    }

    /// Idle receive: wait up to timeout_ms and collect server-pushed updates into `pending_updates`.
    /// Returns Ok(true) if a packet arrived, Ok(false) on timeout (normal idle); Err on a connection error.
    /// 2026-11-19: used for live status (peer is typing / uploading a file); see types::parse_activities.
    pub fn poll_updates(&mut self, timeout_ms: u64) -> Result<bool, String> {
        self.stream
            .set_read_timeout(Some(Duration::from_millis(timeout_ms)))
            .ok();
        let res = self.recv_raw();
        self.stream.set_read_timeout(Some(Duration::from_secs(25))).ok();
        let (rmid, body) = match res {
            Ok(v) => v,
            Err(e) => {
                let low = e.to_lowercase();
                if low.contains("timed out") || low.contains("10060") || low.contains("would block") {
                    return Ok(false);
                }
                return Err(e);
            }
        };
        if body.len() < 4 {
            return Ok(true);
        }
        let ctor = u32::from_le_bytes([body[0], body[1], body[2], body[3]]);
        if ctor == CTOR_PONG || ctor == CTOR_MSGS_ACK {
            return Ok(true);
        }
        if ctor == CTOR_NEW_SESSION_CREATED && body.len() >= 28 {
            self.server_salt =
                u64::from_le_bytes([body[20], body[21], body[22], body[23], body[24], body[25], body[26], body[27]]);
        }
        if ctor != CTOR_RPC_RESULT && ctor != CTOR_RPC_ERROR {
            let ack = build_msgs_ack(rmid);
            self.send_raw_seq(&ack, Some(0)).ok();
            self.pending_updates.push(body);
        }
        Ok(true)
    }

    /// Take the collected updates packets.
    pub fn drain_updates(&mut self) -> Vec<Vec<u8>> {
        std::mem::take(&mut self.pending_updates)
    }

    pub fn invoke(&mut self, payload: &[u8]) -> Result<Vec<u8>, String> {
        let mut sent_mid = self.send_raw(payload)?;
        let start = SystemTime::now();

        let mut seen_ctors: Vec<u32> = Vec::new();
        let mut recv_errors = 0usize;
        let mut last_err: String = String::new();
        while SystemTime::now().duration_since(start).unwrap().as_secs() < 25 {
            let (rmid, body) = match self.recv_raw() {
                Ok(b) => b,
                Err(e) => {
                    recv_errors += 1;
                    if last_err.is_empty() {
                        last_err = e;
                    }
                    // 2026-11-19 fix: when the server closes the connection, read fails immediately.
                    // The old continue spun with a 0 interval and burned CPU for the full 25 seconds.
                    // Now 8 rapid failures in a row mean the connection is dead, so exit early.
                    if recv_errors >= 8 {
                        break;
                    }
                    std::thread::sleep(std::time::Duration::from_millis(50));
                    continue;
                }
            };
            let items = unpack_msg_container(&body).unwrap_or_else(|| vec![(rmid, body)]);
            for (item_mid, item_body) in items {
                if item_body.len() < 4 { continue; }
                let ctor = u32::from_le_bytes([item_body[0], item_body[1], item_body[2], item_body[3]]);
                // 2026-11-18 fix: previously only new_session_created was acked; anything other than an ordinary update or pong
                // got no reply, so the server assumed it was not received and kept resending (seen as "received N packets" and unexplained delay).
                // The spec requires an ack for everything except msgs_ack / pong.
                // Ack only messages the **server initiated** (updates and similar).
                // rpc_result is the direct response to a local request and, per MTProto, does not need an ack;
                // if the server also sent an ack, the two sides would ack each other forever (ack storm).
                if ctor != CTOR_MSGS_ACK
                    && ctor != CTOR_PONG
                    && ctor != CTOR_RPC_RESULT
                    && ctor != CTOR_RPC_ERROR
                    && ctor != CTOR_BAD_MSG_NOTIFICATION
                    && ctor != CTOR_BAD_SERVER_SALT
                {
                    let ack = build_msgs_ack(item_mid);
                    self.send_raw_seq(&ack, Some(0)).ok();
                    // 2026-11-19: server-pushed updates used to be dropped; they are now collected
                    // so the upper layer can parse live status such as "typing" / "uploading a file" (see poll_updates).
                    self.pending_updates.push(item_body.clone());
                }
                if seen_ctors.len() < 20 && !seen_ctors.contains(&ctor) {
                    seen_ctors.push(ctor);
                }
                if ctor == CTOR_RPC_RESULT && item_body.len() >= 12 {
                    let req_mid = i64::from_le_bytes([
                        item_body[4], item_body[5], item_body[6], item_body[7],
                        item_body[8], item_body[9], item_body[10], item_body[11],
                    ]);
                    if req_mid == sent_mid {
                        let inner = &item_body[12..];

                        // 1. Unwrap gzip packing first
                        let payload: Vec<u8> = if inner.len() >= 4 {
                            let ic = u32::from_le_bytes([inner[0], inner[1], inner[2], inner[3]]);
                            if ic == CTOR_GZIP_PACKED || ic == CTOR_GZIP_PACKED_ALT {
                                let mut r = TLReader::new(&inner[4..]);
                                let gz_bytes = r.bytes().map_err(|e| e.to_string())?;
                                use flate2::read::GzDecoder;
                                let decoder = GzDecoder::new(&gz_bytes[..]);
                                let mut decompressed = Vec::new();
                                decoder
                                    .take(MAX_GZIP_DECOMPRESSED + 1)
                                    .read_to_end(&mut decompressed)
                                    .map_err(|e| format!("gzip decompress failed: {}", e))?;
                                if decompressed.len() as u64 > MAX_GZIP_DECOMPRESSED {
                                    return Err(
                                        "gzip response exceeds the 64 MiB decompression budget"
                                            .to_string(),
                                    );
                                }
                                decompressed
                            } else {
                                inner.to_vec()
                            }
                        } else {
                            inner.to_vec()
                        };

                        // 2. Critical: the rpc_result payload itself may be rpc_error#2144CA19.
                        //    This used to return Ok(...) immediately, so delete and similar reported a server rejection
                        //    to the user as a successful operation (observed on 2026-11-13).
                        if payload.len() >= 8 {
                            let pc = u32::from_le_bytes([payload[0], payload[1], payload[2], payload[3]]);
                            if pc == CTOR_RPC_ERROR {
                                let code = i32::from_le_bytes([payload[4], payload[5], payload[6], payload[7]]);
                                // 2026-11-19 fix: message is a TL string (length-prefixed).
                                // The old code lossy-decoded the whole slice, so the length byte showed up at the start.
                                let msg = crate::types::rpc_error_message(&payload);
                                return Err(format!("RPC error {}: {}", code, msg));
                            }
                        }

                        return Ok(payload);
                    }
                } else if ctor == CTOR_RPC_ERROR {
                    let code = i32::from_le_bytes([item_body[4], item_body[5], item_body[6], item_body[7]]);
                    let msg = crate::types::rpc_error_message(&item_body);
                    return Err(format!("RPC error {}: {}", code, msg));
                } else if ctor == CTOR_NEW_SESSION_CREATED && item_body.len() >= 28 {
                    let salt = u64::from_le_bytes([
                        item_body[20], item_body[21], item_body[22], item_body[23],
                        item_body[24], item_body[25], item_body[26], item_body[27],
                    ]);
                    self.server_salt = salt;
                } else if ctor == CTOR_BAD_SERVER_SALT && item_body.len() >= 28 {
                    let salt = u64::from_le_bytes([
                        item_body[20], item_body[21], item_body[22], item_body[23],
                        item_body[24], item_body[25], item_body[26], item_body[27],
                    ]);
                    self.server_salt = salt;
                    // 2026-11-19 fix: after a resend the server replies with an rpc_result for the **new msg_id**.
                    // sent_mid used to stay unchanged, so it never matched, and a real response still waited out the full 25s timeout.
                    if let Ok(nm) = self.send_raw(payload) {
                        sent_mid = nm;
                    }
                } else if let Some((_bad_id, _bad_seq, err_code)) = parse_bad_msg_notification(&item_body) {
                    if err_code == 16 || err_code == 17 {
                        let local_now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_secs() as i64;
                        self.time_offset = calc_time_offset(item_mid, local_now);
                        self.msg_id = 0;
                        self.seq_no = self.seq_no.saturating_sub(1);
                        if let Ok(nm) = self.send_raw(payload) {
                            sent_mid = nm;
                        }
                    }
                }
            }
        }

        // On timeout, include what was actually received so a generic "timeout" does not hide the cause.
        let ctors: Vec<String> = seen_ctors.iter().map(|c| format!("0x{:08X}", c)).collect();
        Err(format!(
            "RPC response timed out (25s): received {} packets [{}]; recv_raw failed {} times, first error: {}",
            seen_ctors.len(),
            if ctors.is_empty() { "none".to_string() } else { ctors.join(", ") },
            recv_errors,
            if last_err.is_empty() { "none".to_string() } else { last_err }
        ))
    }
}

#[cfg(windows)]
#[link(name = "advapi32")]
extern "system" {
    fn SystemFunction036(pbBuffer: *mut u8, dwLen: u32) -> u8;
}

#[cfg(windows)]
fn fill_random(buf: &mut [u8]) {
    unsafe {
        SystemFunction036(buf.as_mut_ptr(), buf.len() as u32);
    }
}

#[cfg(not(windows))]
fn fill_random(buf: &mut [u8]) {
    if let Ok(mut f) = fs::File::open("/dev/urandom") {
        let _ = f.read_exact(buf);
    }
}

fn calc_key_id(key: &[u8; 256]) -> u64 {
    let hash = crypto::sha1(key);
    let mut b = [0u8; 8];
    b.copy_from_slice(&hash[12..20]);
    u64::from_le_bytes(b)
}

fn authkey_candidate_paths() -> Vec<std::path::PathBuf> {
    let mut paths = Vec::new();
    if let Some(dir) = crate::config::data_dir() {
        paths.push(dir.join("authkey.bin"));
    }
    // Older debug runs of extract-authkey.py wrote here. Accept that file when
    // the primary cache is missing so a key saved during diagnosis still loads.
    #[cfg(windows)]
    if let Some(local) = std::env::var_os("LOCALAPPDATA") {
        let lab = std::path::PathBuf::from(local)
            .join("tatotalk-lab")
            .join("authkey.bin");
        if !paths.iter().any(|p| p == &lab) {
            paths.push(lab);
        }
    }
    paths
}

fn load_or_extract_auth_key() -> Result<[u8; 256], String> {
    let paths = authkey_candidate_paths();
    if paths.is_empty() {
        return Err(
            "cannot locate the data directory; set TATOTALK_HOME to a folder that contains authkey.bin \
             (Linux/macOS default: ~/.local/share/tatotalk-cli)."
                .to_string(),
        );
    }
    for path in &paths {
        if let Ok(bytes) = fs::read(path) {
            if bytes.len() == 256 {
                let mut key = [0u8; 256];
                key.copy_from_slice(&bytes);
                return Ok(key);
            }
        }
    }
    let listed = paths
        .iter()
        .map(|p| p.display().to_string())
        .collect::<Vec<_>>()
        .join("; ");
    Err(format!(
        "cached AuthKey not found (checked: {}; each file must be exactly 256 bytes). \
         On Windows: sign in to Tato Talk / Potato Desktop, then run \
         `python scripts/extract-authkey.py --save`. \
         On Linux/macOS: copy that authkey.bin into the data directory above \
         (mkdir -p ~/.local/share/tatotalk-cli && cp authkey.bin there). \
         The Windows machine does not need to stay on after the file is copied.",
        listed
    ))
}

fn connect_stream(host: &str, port: u16, explicit_proxy: Option<&str>, timeout: Duration) -> Result<(TcpStream, Option<String>), String> {
    // A proxy is used only when `--proxy` is set or `TATOTALK_PROXY` / `POTATO_PROXY` is set;
    // if an explicit proxy handshake fails, fall back to direct. Direct to the DC is the default path.
    let proxy = if let Some(p) = explicit_proxy {
        if p.eq_ignore_ascii_case("none") || p.eq_ignore_ascii_case("direct") {
            None
        } else {
            Some(p.to_string())
        }
    } else {
        std::env::var("TATOTALK_PROXY")
            .ok()
            .filter(|v| !v.trim().is_empty())
            .or_else(|| std::env::var("POTATO_PROXY").ok().filter(|v| !v.trim().is_empty()))
    };

    if let Some(ref p_str) = proxy {
        // 2026-11-19: previously only IP:port was accepted; `--proxy myproxy.local:1080` immediately reported
        // "invalid proxy address". Parse failures now fall back to DNS resolution.
        let proxy_addr: SocketAddr = match p_str.parse::<SocketAddr>() {
            Ok(a) => a,
            Err(_) => {
                use std::net::ToSocketAddrs;
                p_str
                    .to_socket_addrs()
                    .map_err(|e| format!("failed to resolve proxy address: {} ({})", p_str, e))?
                    .next()
                    .ok_or_else(|| format!("proxy address resolved to no IP: {}", p_str))?
            }
        };
        let mut s = TcpStream::connect_timeout(&proxy_addr, timeout).map_err(|e| format!("failed to connect to proxy: {}", e))?;
        s.set_read_timeout(Some(timeout)).ok();
        s.set_write_timeout(Some(timeout)).ok();

        // SOCKS5 handshake (no auth)
        s.write_all(b"\x05\x01\x00").map_err(|e| format!("SOCKS5 greeting failed: {}", e))?;
        let mut resp = [0u8; 2];
        s.read_exact(&mut resp).map_err(|e| format!("failed to read SOCKS5 greeting: {}", e))?;
        if resp != [0x05, 0x00] {
            return Err("SOCKS5 handshake rejected".to_string());
        }

        // SOCKS5 CONNECT
        let host_bytes = host.as_bytes();
        let mut req = Vec::with_capacity(7 + host_bytes.len());
        req.extend_from_slice(b"\x05\x01\x00\x03");
        req.push(host_bytes.len() as u8);
        req.extend_from_slice(host_bytes);
        req.extend_from_slice(&port.to_be_bytes());
        s.write_all(&req).map_err(|e| format!("SOCKS5 connect failed: {}", e))?;

        let mut rep = [0u8; 4];
        s.read_exact(&mut rep).map_err(|e| format!("failed to read SOCKS5 connect response: {}", e))?;
        if rep[1] != 0 {
            return Err(format!("SOCKS5 CONNECT failed, error code {}", rep[1]));
        }

        // Consume the bound address
        match rep[3] {
            1 => { let mut buf = [0u8; 6]; s.read_exact(&mut buf).ok(); }
            4 => { let mut buf = [0u8; 18]; s.read_exact(&mut buf).ok(); }
            3 => {
                let mut len = [0u8; 1];
                s.read_exact(&mut len).ok();
                let mut buf = vec![0u8; len[0] as usize + 2];
                s.read_exact(&mut buf).ok();
            }
            _ => {}
        }

        if debug_enabled() {
            eprintln!(
                "[connect] TCP OK via proxy {} -> {}:{}",
                p_str, host, port
            );
        }

        Ok((s, proxy))
    } else {
        let target = format!("{}:{}", host, port);
        let s = TcpStream::connect_timeout(&target.parse().map_err(|e| format!("failed to resolve address: {}", e))?, timeout)
            .map_err(|e| format!("direct connect failed: {}", e))?;

        if debug_enabled() {
            eprintln!(
                "[connect] TCP OK -> {}:{} (direct)",
                host, port
            );
        }

        Ok((s, None))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gui_endpoint_candidates_parses_netstat() {
        let out = concat!(
            "  TCP    10.20.0.1:61094        13.248.181.102:20334   ESTABLISHED     14828\n",
            "  TCP    10.20.0.1:60001        13.248.205.64:20334    ESTABLISHED     99\n",
            "  TCP    10.20.0.1:60002        198.20.0.31:443        ESTABLISHED     14828\n",
            "  TCP    10.20.0.1:60003        127.0.0.1:20334        ESTABLISHED     5\n"
        );
        let v = gui_endpoint_candidates(out);
        assert_eq!(v, vec!["13.248.181.102:20334".to_string()]);
    }

    #[test]
    fn proxy_variants_falls_back_to_direct() {
        assert_eq!(proxy_variants(Some("127.0.0.1:1080")), vec![
            Some("127.0.0.1:1080".to_string()),
            None
        ]);
        assert_eq!(proxy_variants(Some("none")), vec![None]);
        assert_eq!(proxy_variants(Some("  ")), vec![None]);
        assert_eq!(proxy_variants(None), vec![None]);
    }

    #[test]
    fn endpoint_candidates_order_and_dedupe() {
        let v = endpoint_candidates(
            Some("13.248.181.102:20334"),
            Some("  TCP    1.2.3.4:1  13.248.181.102:20334  ESTABLISHED  1\n"),
        );
        assert_eq!(v.first().unwrap(), "13.248.181.102:20334");
        assert_eq!(v.iter().filter(|e| *e == "13.248.181.102:20334").count(), 1);
        assert!(v.contains(&"13.248.205.64:20334".to_string()));
    }

    #[test]
    fn parse_bad_msg_notification_decodes_error_16() {
        let raw: [u8; 20] = [
            0x11, 0xf8, 0xef, 0xa7, // ctor 0xA7EFF811
            0x00, 0x00, 0x00, 0x00, 0x5f, 0x5b, 0x1f, 0x6b, // bad_msg_id
            0x01, 0x00, 0x00, 0x00, // bad_msg_seqno = 1
            0x10, 0x00, 0x00, 0x00, // error_code = 16
        ];
        let parsed = parse_bad_msg_notification(&raw).expect("should parse");
        assert_eq!(parsed.1, 1);
        assert_eq!(parsed.2, 16);
        assert_eq!(parsed.0 >> 32, 0x6b1f5b5f);
        assert!(parse_bad_msg_notification(&raw[..19]).is_none());
    }

    #[test]
    fn calc_time_offset_and_compute_msg_id_handle_skew() {
        let local_now: i64 = 1_797_217_119;
        let server_mid: i64 = 1_797_217_192i64 << 32;
        let off = calc_time_offset(server_mid, local_now);
        assert_eq!(off, 73);
        let m1 = compute_msg_id(local_now, off, 0);
        assert_eq!(m1 >> 32, 1_797_217_192);
        assert_eq!(m1 & 3, 0);
        let m2 = compute_msg_id(local_now, off, m1);
        assert_eq!(m2, m1 + 4);

        let neg_off = calc_time_offset(1_797_217_000i64 << 32, local_now);
        assert_eq!(neg_off, -119);
        let m3 = compute_msg_id(local_now, neg_off, 0);
        assert_eq!(m3 >> 32, 1_797_217_000);
    }

    #[test]
    fn unpack_msg_container_extracts_nested_messages() {
        let mut pkt = Vec::new();
        pkt.extend_from_slice(&CTOR_MSG_CONTAINER.to_le_bytes());
        pkt.extend_from_slice(&2u32.to_le_bytes());
        // item 1: pong (12 bytes)
        pkt.extend_from_slice(&(100i64 << 32).to_le_bytes());
        pkt.extend_from_slice(&1i32.to_le_bytes());
        pkt.extend_from_slice(&12u32.to_le_bytes());
        pkt.extend_from_slice(&CTOR_PONG.to_le_bytes());
        pkt.extend_from_slice(&0x12345678u64.to_le_bytes());
        // item 2: bad_msg_notification (20 bytes)
        pkt.extend_from_slice(&(200i64 << 32).to_le_bytes());
        pkt.extend_from_slice(&3i32.to_le_bytes());
        pkt.extend_from_slice(&20u32.to_le_bytes());
        pkt.extend_from_slice(&CTOR_BAD_MSG_NOTIFICATION.to_le_bytes());
        pkt.extend_from_slice(&0i64.to_le_bytes());
        pkt.extend_from_slice(&1i32.to_le_bytes());
        pkt.extend_from_slice(&16i32.to_le_bytes());

        let items = unpack_msg_container(&pkt).expect("container should unpack");
        assert_eq!(items.len(), 2);
        assert_eq!(items[0].0, 100i64 << 32);
        assert_eq!(items[0].1.len(), 12);
        assert_eq!(items[1].0, 200i64 << 32);
        assert_eq!(items[1].1.len(), 20);
        assert!(unpack_msg_container(&items[0].1).is_none());
    }
}
