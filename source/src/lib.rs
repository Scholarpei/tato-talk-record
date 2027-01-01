mod authentication;
mod identity;
mod routes;

use identity::{account_scope, require_scope};

use std::collections::{HashMap, HashSet};
use std::fs;
use std::io::{Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::{Path, PathBuf};
use std::sync::{Condvar, Mutex};
use std::time::{Duration, Instant, SystemTime};

use grammers_crypto::DequeBuffer;
use grammers_mtproto::mtp::{Deserialization, Mtp, Plain};
use grammers_mtproto::transport::{Abridged, Obfuscated, Transport};
use grammers_tl_types::{Deserializable, Serializable};
use jni::objects::{JObject, JString};
use jni::sys::{jbyteArray, jboolean, jstring, JNI_FALSE};
use jni::JNIEnv;
use once_cell::sync::Lazy;
use serde::{Deserialize, Serialize};
use tatotalk_cli::schema;
use tatotalk_cli::tl::{TLReader, TLWriter};
use tatotalk_cli::transport::PotatoConnection;
use tatotalk_cli::{commands, types};

const AUTH_SEND_EMAIL_CODE: u32 = 0x2057_5BAD;
const AUTH_SIGN_IN_EMAIL: u32 = 0x405C_0445;
const AUTH_SENT_CODE: u32 = 0x5E00_2502;
const AUTH_SENT_CODE_CAPTCHA: u32 = 0xB594_A934;
const AUTH_AUTHORIZATION: u32 = 0xCD05_0916;
const INIT_CONNECTION: u32 = 0xC1CD_5EA9;
const INVOKE_WITH_LAYER: u32 = 0xDA9B_0D0D;

const AUTH_CODE_TYPE_FLASH_CALL: u32 = 0xAB03_C6D9;
const AUTH_CODE_TYPE_PUSH: u32 = 0x5353_E5A6;
const AUTH_CODE_TYPE_LENGTH: [u32; 5] = [
    0xC000_BBA2,
    0x143D_BBF1,
    0x1B06_F1DD,
    0x3DDB_5986,
    0x5353_E5A7,
];

// These identifiers are public protocol values embedded in the official apps.
const TATO_API_ID: i32 = 30915;
const TATO_API_HASH: &str = "fb9f0bb7fdd0760c354cc3d80cecb1d9";
const TATO_CLIENT_LAYER: i32 = 123;
const TATO_APP_VERSION: &str = "3.03.200105 (30033)";
const DEFAULT_TIMEOUT: Duration = Duration::from_secs(18);

static SERIAL: Lazy<Mutex<()>> = Lazy::new(|| Mutex::new(()));
static HOME_INIT: std::sync::Once = std::sync::Once::new();
static PENDING: Lazy<Mutex<Option<PendingLogin>>> = Lazy::new(|| Mutex::new(None));
static CLIENT: Lazy<Mutex<ClientProfile>> = Lazy::new(|| Mutex::new(ClientProfile::default()));
static DIALOGS: Lazy<Mutex<HashMap<String, CachedDialog>>> =
    Lazy::new(|| Mutex::new(HashMap::new()));

// RangeCache rotates worker threads even at low concurrency. Lend an idle
// socket to a single reader at a time, without holding a lock during RPCs.
#[derive(Default)]
struct MediaPool {
    idle: Vec<(Instant, PotatoConnection)>,
    session: Option<(PathBuf, SystemTime, String)>,
    registry: Option<HashMap<String, StoredMedia>>,
    registry_dirty: bool,
    registry_flushed: Option<Instant>,
}

const REGISTRY_FLUSH_EVERY: Duration = Duration::from_secs(2);

static MEDIA_POOL: Lazy<Mutex<MediaPool>> = Lazy::new(Mutex::default);

// History pages arrive back to back, so lending one warm MTProto session to
// the scan avoids paying TCP + ping + salt for every page. A link older than
// the idle window is dropped instead of risking a silently closed socket.
type HistorySession = (PathBuf, String, SystemTime);
type ParkedLink = (HistorySession, Instant, PotatoConnection);
static HISTORY_LINK: Lazy<Mutex<Option<ParkedLink>>> = Lazy::new(|| Mutex::new(None));
const HISTORY_IDLE: Duration = Duration::from_secs(20);
const HISTORY_LIMIT: i32 = 200;
// The server hands out 200 records per raw page; ask for the same width and
// let it clamp if the filtered request has a lower ceiling.
const SEARCH_LIMIT: i32 = 200;

#[derive(Clone, Copy, PartialEq)]
enum SearchLayout {
    Unknown,
    Layout { layout: u8, filter: u32 },
    Disabled,
}

static SEARCH_LAYOUT: Lazy<Mutex<SearchLayout>> =
    Lazy::new(|| Mutex::new(SearchLayout::Unknown));

// Filter constructors in probe order. The reverse-engineered schema lists
// inputMessagesFilterDocument as 0x9EDDF188, which the real server answers but
// without returning the requested documents, so the official Telegram value is
// tried first and every candidate is checked against an unfiltered page.
const SEARCH_FILTERS: [(char, u32); 3] = [
    ('v', 0x9FC0_0E65),   // inputMessagesFilterVideo (verified on device)
    ('d', 0x9BCD_20E),    // inputMessagesFilterDocument (official)
    ('x', 0x9EDD_F188),   // schema entry named inputMessagesFilterDocument
];
const SEARCH_LAYOUTS: [u8; 3] = [b'B', b'C', b'A'];

// Photo downloads are tiny (a few KiB), so opening a fresh MTProto session per thumbnail spends
// more time on the handshake than on the photo itself. Keep a dedicated warm pool separate from
// the video MEDIA_POOL so thumbnails reuse established connections without touching video lanes.
#[derive(Default)]
struct PhotoPool {
    idle: Vec<(Instant, PotatoConnection)>,
    session: Option<(PathBuf, String, SystemTime, String)>,
}

static PHOTO_POOL: Lazy<Mutex<PhotoPool>> = Lazy::new(Mutex::default);
const PHOTO_POOL_MAX_IDLE: usize = 16;

const PHOTO_LIMIT: usize = 6;
static PHOTO_SLOTS: Lazy<(Mutex<usize>, Condvar)> =
    Lazy::new(|| (Mutex::new(PHOTO_LIMIT), Condvar::new()));

#[must_use]
struct PhotoSlot;

impl PhotoSlot {
    fn acquire() -> Result<Self, String> {
        let (lock, signal) = &*PHOTO_SLOTS;
        let deadline = Instant::now() + Duration::from_secs(30);
        let mut left = lock.lock().unwrap_or_else(|e| e.into_inner());
        while *left == 0 {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                return Err("THUMBNAIL_BUSY".into());
            }
            left = signal
                .wait_timeout(left, remaining)
                .unwrap_or_else(|e| e.into_inner())
                .0;
        }
        *left -= 1;
        Ok(PhotoSlot)
    }
}

impl Drop for PhotoSlot {
    fn drop(&mut self) {
        let (lock, signal) = &*PHOTO_SLOTS;
        let mut left = lock.lock().unwrap_or_else(|e| e.into_inner());
        *left += 1;
        signal.notify_one();
    }
}

#[derive(Clone)]
struct PendingLogin {
    config_dir: PathBuf,
    endpoint: String,
    email: String,
    code_hash: String,
    client: ClientProfile,
}

#[derive(Clone)]
struct ClientProfile {
    device_model: String,
    system_version: String,
    system_language: String,
    app_language: String,
}

impl Default for ClientProfile {
    fn default() -> Self {
        Self {
            device_model: "Android unknown".into(),
            system_version: "SDK 35".into(),
            system_language: "en-US".into(),
            app_language: "en".into(),
        }
    }
}

#[derive(Clone)]
struct CachedDialog {
    title: String,
    access_hash: u64,
    username: String,
    avatar: Option<PhotoPart>,
}

#[derive(Clone, Serialize, Deserialize)]
struct PhotoPart {
    volume_id: i64,
    local_id: i32,
    secret: i64,
    #[serde(default)]
    size: u32,
}

#[derive(Clone, Serialize, Deserialize)]
struct StoredMedia {
    access_hash: u64,
    version: i32,
    #[serde(default)]
    document_date: u32,
    #[serde(default)]
    size: i64,
    thumbnail: Option<PhotoPart>,
}

// Multiple messages can reuse one document ID with different document dates.
// Keep the same boundaries as the catalog instead of letting page order pick a version.
#[derive(Clone, Copy)]
struct MediaRef<'a> {
    account: &'a str,
    origin: &'a str,
    id: &'a str,
    date: i64,
    size: i64,
    version: i32,
}

impl MediaRef<'_> {
    fn document_key(&self) -> String {
        format!("{}:{}:{}", self.id, self.date, self.size)
    }

    fn key(&self) -> String {
        format!(
            "{}|{}|{}|{}",
            self.account,
            self.origin,
            self.version,
            self.document_key()
        )
    }

    fn lookup<'a>(&self, registry: &'a HashMap<String, StoredMedia>) -> Option<&'a StoredMedia> {
        // Only the still-authorized legacy installation can have unscoped entries.
        // A fresh session has its own registry, and all new entries retain the origin.
        registry
            .get(&self.key())
            .or_else(|| registry.get(&self.document_key()))
            .or_else(|| registry.get(self.id))
            .filter(|entry| {
                entry.version == self.version
                    && (entry.document_date == 0 || i64::from(entry.document_date) == self.date)
                    && (entry.size == 0 || entry.size == self.size)
            })
    }
}

#[derive(Serialize)]
struct DialogView {
    peer_type: String,
    peer_id: u32,
    account: String,
    title: String,
    username: String,
    top_message: u32,
    unread: u32,
    avatar_key: String,
}

#[derive(Serialize)]
struct DialogsResponse {
    ok: bool,
    status: &'static str,
    dialogs: Vec<DialogView>,
}

#[derive(Serialize)]
struct HistoryVideo {
    account: String,
    chat: String,
    chat_name: String,
    post: String,
    message: String,
    sent: i64,
    slot: i32,
    version: i64,
    reference_version: Option<i32>,
    edited: i64,
    unavailable: bool,
    caption: String,
    file_name: String,
    sender: String,
    width: i32,
    height: i32,
    duration: i64,
    size: i64,
    media_id: String,
    thumb_id: String,
}

#[derive(Serialize)]
struct HistoryResponse {
    ok: bool,
    status: &'static str,
    next_offset: u32,
    oldest_id: u32,
    newest_id: u32,
    scanned: u32,
    oldest_sent: i64,
    ended: bool,
    photos: u32,
    gif_images: u32,
    animated_videos: u32,
    animation_messages: usize,
    videos: Vec<HistoryVideo>,
    #[serde(default)]
    filtered: bool,
    #[serde(default)]
    connect_ms: u64,
    #[serde(default)]
    request_ms: u64,
    #[serde(default)]
    media_ms: u64,
    #[serde(default)]
    probe: String,
}

#[derive(Serialize)]
struct CommandResult {
    ok: bool,
    status: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    code: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    code_length: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    delivery: Option<&'static str>,
}

impl CommandResult {
    fn ok(status: &'static str) -> Self {
        Self {
            ok: true,
            status,
            code: None,
            code_length: None,
            delivery: None,
        }
    }

    fn error(code: impl Into<String>) -> Self {
        Self {
            ok: false,
            status: "error",
            code: Some(code.into()),
            code_length: None,
            delivery: None,
        }
    }

    fn text(code: impl Into<String>) -> String {
        serde_json::to_string(&Self::error(code)).expect("serialize command result")
    }
}

pub fn establish_session(config_dir: &Path, endpoint: &str) -> String {
    let _guard = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
    match establish_session_inner(config_dir, endpoint) {
        Ok(()) => serde_json::to_string(&CommandResult::ok("session_created"))
            .expect("serialize command result"),
        Err(error) => CommandResult::text(error),
    }
}

fn establish_session_inner(config_dir: &Path, endpoint: &str) -> Result<(), String> {
    fs::create_dir_all(config_dir).map_err(|e| format!("CONFIG_IO:{e}"))?;
    let auth_key = routes::open(endpoint, create_auth_key)?;
    // Never attach a previous account's private media registry to a new key.
    for name in ["account.id", "account.key", "media.json"] {
        let path = config_dir.join(name);
        if path.exists() {
            fs::remove_file(path).map_err(|_| "CONFIG_IO".to_string())?;
        }
    }
    DIALOGS.lock().unwrap_or_else(|e| e.into_inner()).clear();
    *MEDIA_POOL.lock().unwrap_or_else(|e| e.into_inner()) = MediaPool::default();
    write_private_file(&config_dir.join("authkey.bin"), &auth_key)
}

fn start_handshake(endpoint: &str, timeout: Duration) -> Result<(TcpStream, Obfuscated<Abridged>, Plain, authentication::Step1, grammers_tl_types::enums::ResPq), String> {
    let address = endpoint
        .to_socket_addrs()
        .map_err(|e| format!("NETWORK:{e}"))?
        .next()
        .ok_or("NETWORK:invalid endpoint")?;
    let mut stream = TcpStream::connect_timeout(&address, timeout)
        .map_err(|e| format!("NETWORK:{e}"))?;
    stream
        .set_read_timeout(Some(DEFAULT_TIMEOUT))
        .map_err(|e| format!("NETWORK:{e}"))?;
    stream
        .set_write_timeout(Some(timeout))
        .map_err(|e| format!("NETWORK:{e}"))?;

    let mut transport = Obfuscated::new(Abridged::new());
    let mut plain = Plain::new();

    let (request, step1) = authentication::step1().map_err(|e| e.to_string())?;
    let response = exchange(&mut stream, &mut transport, &mut plain, &request.to_bytes(), timeout)?;
    let response = grammers_tl_types::enums::ResPq::from_bytes(&response)
        .map_err(|e| format!("RES_PQ:{e:?}"))?;
    let grammers_tl_types::enums::ResPq::Pq(ref pq) = response;
    if pq.nonce != request.nonce {
        return Err("NETWORK:unexpected response".into());
    }
    Ok((stream, transport, plain, step1, response))
}

fn create_auth_key(endpoint: &str, timeout: Duration) -> Result<[u8; 256], String> {
    let (mut stream, mut transport, mut plain, step1, response) = start_handshake(endpoint, timeout)?;
    let (request, step2) = authentication::step2(step1, response).map_err(|e| e.to_string())?;
    let response = exchange(&mut stream, &mut transport, &mut plain, &request.to_bytes(), timeout)?;
    let response = grammers_tl_types::enums::ServerDhParams::from_bytes(&response)
        .map_err(|e| format!("DH_PARAMS:{e:?}"))?;

    let (request, step3) = authentication::step3(step2, response).map_err(|e| e.to_string())?;
    let response = exchange(&mut stream, &mut transport, &mut plain, &request.to_bytes(), timeout)?;
    let response = grammers_tl_types::enums::SetClientDhParamsAnswer::from_bytes(&response)
        .map_err(|e| format!("DH_FINISH:{e:?}"))?;

    authentication::create_key(step3, response)
        .map(|finished| finished.auth_key)
        .map_err(|e| e.to_string())
}

fn exchange(
    stream: &mut TcpStream,
    transport: &mut Obfuscated<Abridged>,
    mtp: &mut Plain,
    body: &[u8],
    timeout: Duration,
) -> Result<Vec<u8>, String> {
    const MAX_HANDSHAKE_BYTES: usize = 1024 * 1024;
    let started = Instant::now();
    let mut outgoing = DequeBuffer::with_capacity(body.len() + 128, 0);
    mtp.push(&mut outgoing, body);
    mtp.finalize(&mut outgoing);
    transport.pack(&mut outgoing);
    stream
        .write_all(outgoing.as_ref())
        .map_err(|e| format!("NETWORK:{e}"))?;

    let mut incoming = Vec::new();
    loop {
        if incoming.len() >= MAX_HANDSHAKE_BYTES {
            return Err("NETWORK:handshake response too large".into());
        }
        let elapsed = started.elapsed();
        if elapsed >= timeout {
            return Err("NETWORK:handshake timed out".into());
        }
        stream
            .set_read_timeout(Some(timeout - elapsed))
            .map_err(|e| format!("NETWORK:{e}"))?;
        let mut chunk = [0u8; 4096];
        let read = stream
            .read(&mut chunk)
            .map_err(|e| format!("NETWORK:{e}"))?;
        if read == 0 {
            return Err("NETWORK:connection closed".into());
        }
        if incoming.len() + read > MAX_HANDSHAKE_BYTES {
            return Err("NETWORK:handshake response too large".into());
        }
        incoming.extend_from_slice(&chunk[..read]);
        match catch_unwind(AssertUnwindSafe(|| transport.unpack(&mut incoming))) {
            Ok(Ok(offset)) => {
                let range = offset.data_range;
                if range.start > range.end || range.start > incoming.len() || range.end > incoming.len() {
                    return Err("TRANSPORT:malformed frame".into());
                }
                let payload = &mut incoming[range];
                let parsed = mtp
                    .deserialize(payload)
                    .map_err(|e| format!("PLAIN_RESPONSE:{e:?}"))?;
                for item in parsed {
                    if let Deserialization::RpcResult(result) = item {
                        return Ok(result.body);
                    }
                }
                return Err("PLAIN_RESPONSE:unexpected type".into());
            }
            Ok(Err(grammers_mtproto::transport::Error::MissingBytes)) => continue,
            Ok(Err(e)) => return Err(format!("TRANSPORT:{e:?}")),
            Err(_) => return Err("TRANSPORT:malformed frame".into()),
        }
    }
}

pub fn send_email_code(config_dir: &Path, endpoint: &str, email: &str) -> String {
    send_email_code_with_profile(config_dir, endpoint, email, ClientProfile::default())
}

fn send_email_code_with_profile(
    config_dir: &Path,
    endpoint: &str,
    email: &str,
    client: ClientProfile,
) -> String {
    let _guard = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
    *CLIENT.lock().unwrap_or_else(|e| e.into_inner()) = client.clone();
    match send_email_code_inner(config_dir, endpoint, email, client) {
        Ok((result, pending)) => {
            *PENDING.lock().unwrap_or_else(|e| e.into_inner()) = Some(pending);
            serde_json::to_string(&result).expect("serialize command result")
        }
        Err(error) => CommandResult::text(error),
    }
}

pub fn list_dialogs(config_dir: &Path, endpoint: &str) -> String {
    let _guard = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
    match list_dialogs_inner(config_dir, endpoint) {
        Ok(dialogs) => serde_json::to_string(&DialogsResponse {
            ok: true,
            status: "dialogs",
            dialogs,
        })
        .expect("serialize dialogs"),
        Err(error) => CommandResult::text(error),
    }
}

fn list_dialogs_inner(config_dir: &Path, endpoint: &str) -> Result<Vec<DialogView>, String> {
    let mut connection = connect(config_dir, endpoint)?;
    let request = commands::build_get_dialogs_req(100);
    let client = current_client();
    let response = invoke_tato(&mut connection, request, &client)?;
    let (items, entities) = types::parse_dialogs_full(&response)?;
    let scanned = scan_dialog_entities(&response);
    let account = account_scope(config_dir, endpoint)?;
    let mut cache = DIALOGS.lock().unwrap_or_else(|e| e.into_inner());
    cache.clear();
    let mut views = Vec::with_capacity(items.len());
    for item in items {
        let entity = entities
            .iter()
            .find(|entry| entry.ptype == item.ptype && entry.id == item.peer_id);
        let scanned = scanned
            .iter()
            .rev()
            .find(|entry| entry.peer_type == item.ptype && entry.peer_id == item.peer_id);
        let title = scanned
            .map(|entry| entry.title.trim())
            .or_else(|| entity.map(|entry| entry.name.trim()))
            .filter(|name| !name.is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| format!("{} {}", item.ptype, item.peer_id));
        let access_hash = scanned
            .map(|entry| entry.access_hash)
            .filter(|hash| *hash != 0)
            .or_else(|| entity.map(|entry| entry.access_hash))
            .unwrap_or(0);
        let avatar = scanned.and_then(|entry| entry.avatar.clone());
        let username = scanned.map(|entry| entry.username.clone()).unwrap_or_default();
        let avatar_key = avatar.as_ref().map(photo_key).unwrap_or_default();
        cache.insert(
            format!("{account}:{}:{}", item.ptype, item.peer_id),
            CachedDialog {
                title: title.clone(),
                access_hash,
                username: username.clone(),
                avatar,
            },
        );
        views.push(DialogView {
            peer_type: item.ptype.to_string(),
            peer_id: item.peer_id,
            account: account.clone(),
            title,
            username,
            top_message: item.top_message,
            unread: item.unread,
            avatar_key,
        });
    }
    Ok(views)
}

fn fetch_history(
    config_dir: &Path,
    endpoint: &str,
    account: &str,
    peer_type: &str,
    peer_id: u32,
    offset_id: u32,
    limit: i32,
    fast: bool,
) -> String {
    let _guard = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
    if let Err(error) = require_scope(config_dir, account) {
        return CommandResult::text(error);
    }
    match fetch_history_inner(config_dir, endpoint, peer_type, peer_id, offset_id, limit, fast) {
        Ok(result) => serde_json::to_string(&result).expect("serialize history"),
        Err(error) => CommandResult::text(error),
    }
}

fn history_count(raw: &[u8]) -> Result<usize, String> {
    let mut reader = TLReader::new(raw);
    let fields = match reader.ctor()? {
        types::C_MESSAGES_MESSAGES => 0,
        types::C_MESSAGES_SLICE => 1,
        types::C_MESSAGES_CHANNEL_HISTORY => 3,
        _ => return Err("INVALID_PAGE".into()),
    };
    for _ in 0..fields {
        reader.uint()?;
    }
    if reader.ctor()? != types::C_VECTOR {
        return Err("INVALID_PAGE".into());
    }
    Ok(reader.uint()? as usize)
}

// The upstream video parser omits messageService. Count these non-video
// records only when the peer, timestamp and typed action all agree.
fn service_edge(raw: &[u8], kind: &str, id: u32) -> Option<(u32, i64)> {
    let mut reader = TLReader::new(raw);
    let ctor = reader.ctor().ok()?;
    let flags = reader.uint().ok()?;
    if ctor == 0x8C75_C832 {
        reader.uint().ok()?; // Tato flags2
    } else if ctor != 0x9E19_A1F6 {
        return None;
    }
    let message = reader.uint().ok()?;
    let from = if flags & 256 != 0 || ctor == 0x8C75_C832 {
        Some(reader.uint().ok()?)
    } else {
        None
    };
    let peer = types::read_peer(&mut reader).ok()?;
    let incoming = kind == "user" && flags & 2 == 0;
    if peer.ptype != kind || (if incoming { from } else { Some(peer.id) }) != Some(id) {
        return None;
    }
    if flags & 8 != 0 {
        reader.uint().ok()?;
    }
    let sent = reader.uint().ok()?;
    let action = reader.ctor().ok()?;
    let known = schema::RPC_METHODS.iter().any(|method| {
        method.ctor == action && method.name.starts_with("messageAction")
    });
    (message > 0 && sent > 0 && known).then_some((message, i64::from(sent) * 1000))
}

fn fetch_history_inner(
    config_dir: &Path,
    endpoint: &str,
    peer_type: &str,
    peer_id: u32,
    offset_id: u32,
    limit: i32,
    fast: bool,
) -> Result<HistoryResponse, String> {
    if !matches!(peer_type, "user" | "chat" | "channel") || peer_id == 0 {
        return Err("PEER_INVALID".into());
    }
    let account = account_scope(config_dir, endpoint)?;
    let key = format!("{account}:{peer_type}:{peer_id}");
    let dialog = DIALOGS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .get(&key)
        .cloned()
        .ok_or_else(|| "DIALOG_NOT_LOADED".to_string())?;
    let peer = format!("{peer_type}_{peer_id}");
    let session = history_session(config_dir, endpoint)?;
    let mut link = HistoryLink::open(config_dir, endpoint, &session)?;
    let client = current_client();
    let mut probe = String::new();
    let mut filtered = false;
    let (response, request_ms) = if fast && offset_id > 0 {
        match search_page(&mut link, config_dir, endpoint, &session, &peer, dialog.access_hash,
            offset_id, &client, &mut probe) {
            Ok(Some(result)) => {
                filtered = true;
                result
            }
            Ok(None) => link.call(config_dir, endpoint, || {
                history_request(&peer, dialog.access_hash, offset_id, limit)
            }, &client)?,
            Err(error) => return Err(error),
        }
    } else {
        link.call(config_dir, endpoint, || {
            history_request(&peer, dialog.access_hash, offset_id, limit)
        }, &client)?
    };
    // A filtered page can legitimately run out of documents below the last
    // offset while text/service messages continue. Never close coverage on a
    // filtered empty page alone: replay the unfiltered tail from this offset.
    let (response, request_ms) = if filtered && history_count(&response)? == 0 {
        probe.push_str(" | empty->raw");
        filtered = false;
        link.call(config_dir, endpoint, || {
            history_request(&peer, dialog.access_hash, offset_id, limit)
        }, &client)?
    } else {
        (response, request_ms)
    };
    let messages = types::parse_messages_container(&response)?;
    // The dependency skips records it cannot decode. Only the wire vector
    // count can establish an empty final page.
    let declared = history_count(&response)?;
    let services = if declared > messages.len() {
        (0..response.len()).step_by(4)
            .filter_map(|pos| service_edge(&response[pos..], peer_type, peer_id))
            .collect()
    } else {
        Vec::new()
    };
    if declared != messages.len() + services.len() {
        return Err(format!(
            "INCOMPLETE_PAGE:declared={declared}:parsed={}:services={}:bytes={}",
            messages.len(),
            services.len(),
            response.len()
        ));
    }
    let senders = types::parse_users_from_raw(&response);
    let mut oldest_sent = 0;
    let mut media_updates = Vec::new();
    let mut videos = Vec::new();
    let headers = identity::headers(&response);
    let mut next_offset = u32::MAX;
    let mut oldest_id = 0u32;
    let mut newest_id = 0u32;
    let mut photos = 0;
    let mut gif_images = 0;
    let mut animated_videos = 0;
    let mut animation_messages = HashSet::new();
    for message in &messages {
        next_offset = next_offset.min(message.real_id);
        if oldest_id == 0 || message.real_id < oldest_id {
            oldest_id = message.real_id;
        }
        newest_id = newest_id.max(message.real_id);
        if message.media_ctor == types::C_MEDIA_PHOTO {
            photos += 1;
        }
        let header = headers
            .get(&message.real_id)
            .filter(|row| row.belongs_to(peer_type, peer_id));
        if (message.peer.ptype != peer_type || message.peer.id != peer_id) && header.is_none() {
            // Never attribute a message from another dialog to the requested
            // peer. The old fallback scanned the whole response by id alone.
            continue;
        }
        let sent = i64::from(header.map_or(message.date_unix, |row| row.sent)) * 1000;
        if message.real_id == oldest_id {
            oldest_sent = sent;
        }
        let fallback;
        let media = if let Some(row) = header {
            row.media
        } else if message.media_ctor == types::C_MEDIA_DOCUMENT {
            let Some(bytes) = types::find_message_media(&response, message.real_id)? else {
                continue;
            };
            fallback = bytes;
            &fallback
        } else {
            continue;
        };
        let Some((mime, size, file_name)) = types::document_meta(media) else {
            continue;
        };
        if mime.eq_ignore_ascii_case("image/gif") {
            gif_images += 1;
            animation_messages.insert(message.real_id);
            continue;
        }
        let flags = header.map_or(0, |row| row.flags);
        let details = identity::document_details(media, flags);
        let video = details.video.or_else(|| video_attribute(media));
        if !mime.starts_with("video/") && video.is_none() {
            continue;
        }
        if has_animated_attribute(media) {
            animated_videos += 1;
            animation_messages.insert(message.real_id);
            continue;
        }
        let Some((document_id, access_hash, document_date)) = document_identity(media) else {
            continue;
        };
        let edited = details
            .edited
            .map(|date| i64::from(date) * 1000)
            .unwrap_or(sent)
            .max(sent);
        let (duration, width, height) = video.map_or((0, 0, 0), |(duration, width, height)| {
            (i64::from(duration) * 1000, width, height)
        });
        let media_id = format!("tato-doc-{document_id}");
        let thumbnail = document_thumbnail(media);
        let origin = format!("{peer}:{}:0", message.real_id);
        let reference = MediaRef {
            account: &account,
            origin: &origin,
            version: details.version.unwrap_or(0),
            id: &media_id,
            date: i64::from(document_date),
            size: size.max(0),
        };
        let unavailable = flags & 0xC000_0000 != 0;
        // A withdrawn/expired message may carry a redacted document. Keep
        // the last valid reference and thumbnail for this exact origin.
        if !unavailable {
            media_updates.push((
                reference.key(),
                StoredMedia {
                    access_hash,
                    version: reference.version,
                    document_date,
                    size: size.max(0),
                    thumbnail: thumbnail.clone(),
                },
            ));
        }
        videos.push(HistoryVideo {
            account: account.clone(),
            chat: peer.clone(),
            chat_name: dialog.title.clone(),
            post: message_link(&dialog.username, message.real_id),
            message: message.real_id.to_string(),
            sent,
            slot: 0,
            version: i64::from(document_date),
            reference_version: details.version,
            edited,
            unavailable,
            caption: match (&header, details.caption) {
                (Some(row), Some(caption)) if !row.text.is_empty() && !caption.is_empty() => {
                    format!("{} {caption}", row.text)
                }
                (Some(row), _) if !row.text.is_empty() => row.text.clone(),
                (_, Some(caption)) => caption,
                _ => message.text.clone(),
            },
            file_name: file_name.unwrap_or_default(),
            sender: senders
                .iter()
                .find(|(id, _)| *id == header.and_then(|row| row.from).unwrap_or(message.from_id))
                .map(|(_, name)| name.clone())
                .unwrap_or_else(|| message.from_id.to_string()),
            width,
            height,
            duration,
            size: size.max(0),
            media_id: media_id.clone(),
            thumb_id: if thumbnail.is_some() {
                media_id
            } else {
                String::new()
            },
        });
    }
    for (message, sent) in services {
        next_offset = next_offset.min(message);
        newest_id = newest_id.max(message);
        if oldest_id == 0 || message < oldest_id {
            oldest_id = message;
            oldest_sent = sent;
        }
    }
    let flushing = Instant::now();
    media_registry_changed(config_dir, media_updates)?;
    let media_ms = flushing.elapsed().as_millis() as u64;
    let connect_ms = link.connect_ms;
    link.park(&session);
    Ok(HistoryResponse {
        ok: true,
        status: "history",
        next_offset: if declared == 0 { 0 } else { next_offset },
        oldest_id,
        newest_id,
        scanned: declared as u32,
        oldest_sent,
        ended: declared == 0,
        photos,
        gif_images,
        animated_videos,
        animation_messages: animation_messages.len(),
        videos,
        filtered,
        connect_ms,
        request_ms,
        media_ms,
        probe,
    })
}

fn history_session(config_dir: &Path, endpoint: &str) -> Result<HistorySession, String> {
    let modified = fs::metadata(config_dir.join("authkey.bin"))
        .and_then(|metadata| metadata.modified())
        .map_err(|_| "SESSION_MISSING".to_string())?;
    Ok((config_dir.to_owned(), endpoint.to_owned(), modified))
}

fn take_history_link(session: &HistorySession) -> Option<PotatoConnection> {
    let mut slot = HISTORY_LINK.lock().unwrap_or_else(|e| e.into_inner());
    match slot.take() {
        Some((cached, at, connection)) if cached == *session && at.elapsed() < HISTORY_IDLE
            && routes::matches(&session.1, &connection) => {
            Some(connection)
        }
        _ => None,
    }
}

// Only a network/protocol failure on a reused socket justifies a reconnect.
fn stale_link_error(error: &str) -> bool {
    error == "NETWORK_OR_PROTOCOL"
}

struct HistoryLink {
    connection: PotatoConnection,
    reused: bool,
    connect_ms: u64,
}

impl HistoryLink {
    fn open(config_dir: &Path, endpoint: &str, session: &HistorySession) -> Result<Self, String> {
        let started = Instant::now();
        if let Some(connection) = take_history_link(session) {
            return Ok(Self { connection, reused: true, connect_ms: 0 });
        }
        let connection = connect(config_dir, endpoint)?;
        Ok(Self {
            connection,
            reused: false,
            connect_ms: started.elapsed().as_millis() as u64,
        })
    }

    fn call(
        &mut self,
        config_dir: &Path,
        endpoint: &str,
        request: impl Fn() -> Result<Vec<u8>, String>,
        client: &ClientProfile,
    ) -> Result<(Vec<u8>, u64), String> {
        let started = Instant::now();
        match invoke_tato(&mut self.connection, request()?, client) {
            Ok(response) => Ok((response, started.elapsed().as_millis() as u64)),
            Err(error) if self.reused && stale_link_error(&error) => {
                self.reused = false;
                let reconnecting = Instant::now();
                self.connection = connect(config_dir, endpoint)?;
                self.connect_ms += reconnecting.elapsed().as_millis() as u64;
                let started = Instant::now();
                invoke_tato(&mut self.connection, request()?, client)
                    .map(|response| (response, started.elapsed().as_millis() as u64))
            }
            Err(error) => Err(error),
        }
    }

    fn park(self, session: &HistorySession) {
        *HISTORY_LINK.lock().unwrap_or_else(|e| e.into_inner()) =
            Some((session.clone(), Instant::now(), self.connection));
    }
}

fn history_request(peer: &str, access_hash: u64, offset_id: u32, limit: i32) -> Result<Vec<u8>, String> {
    let mut request = TLWriter::new();
    request.ctor(schema::find_ctor("messages.getHistory").ok_or("HISTORY_UNAVAILABLE")?);
    commands::write_input_peer(&mut request, peer, access_hash)?;
    request.int(offset_id as i32);
    request.int(0);
    request.int(0);
    request.int(limit.clamp(1, HISTORY_LIMIT));
    request.int(0);
    request.int(0);
    request.int(0);
    Ok(request.build())
}

// Tato keeps pre-flag constructor ids while sometimes adding flag fields, so
// the exact messages.search layout is probed once per process (A: no flags,
// C: flags then max_id/limit, B: flags then limit/max_id/min_id).
fn search_request(
    peer: &str,
    access_hash: u64,
    offset_id: u32,
    layout: u8,
    filter: u32,
) -> Result<Vec<u8>, String> {
    if !matches!(layout, b'A' | b'B' | b'C') {
        return Err("SEARCH_LAYOUT".into());
    }
    let mut request = TLWriter::new();
    request.ctor(schema::find_ctor("messages.search").ok_or("SEARCH_UNAVAILABLE")?);
    if layout != b'A' {
        request.int(0);
    }
    commands::write_input_peer(&mut request, peer, access_hash)?;
    request.string("");
    request.ctor(filter);
    request.int(0);
    request.int(0);
    request.int(offset_id as i32);
    request.int(0);
    if layout == b'B' {
        request.int(SEARCH_LIMIT);
        request.int(0);
        request.int(0);
    } else {
        request.int(0);
        request.int(SEARCH_LIMIT);
    }
    Ok(request.build())
}

// Ok(None) means this page must come from the unfiltered request instead.
// While the layout and filter are still unknown, every structurally valid
// answer is compared with an unfiltered page at the same offset: all documents
// of the control page must appear in it before the pair is trusted.
fn search_page(
    link: &mut HistoryLink,
    config_dir: &Path,
    endpoint: &str,
    session: &HistorySession,
    peer: &str,
    access_hash: u64,
    offset_id: u32,
    client: &ClientProfile,
    probe: &mut String,
) -> Result<Option<(Vec<u8>, u64)>, String> {
    let state = *SEARCH_LAYOUT.lock().unwrap_or_else(|e| e.into_inner());
    let (layouts, filters): (Vec<(char, u8)>, Vec<(char, u32)>) = match state {
        SearchLayout::Layout { layout, filter } => {
            let tag = SEARCH_FILTERS.iter().find(|(_, ctor)| *ctor == filter).map(|(tag, _)| *tag).unwrap_or('?');
            (vec![(layout as char, layout)], vec![(tag, filter)])
        }
        SearchLayout::Disabled => return Ok(None),
        SearchLayout::Unknown => (
            SEARCH_LAYOUTS.iter().map(|layout| (*layout as char, *layout)).collect(),
            SEARCH_FILTERS.to_vec(),
        ),
    };
    let fixed = matches!(state, SearchLayout::Layout { .. });
    let mut notes = Vec::new();
    'layouts: for (_, layout) in layouts {
        for (tag, filter) in &filters {
            let outcome = link.call(config_dir, endpoint, || {
                search_request(peer, access_hash, offset_id, layout, *filter)
            }, client);
            let (response, request_ms) = match outcome {
                Ok(result) => result,
                Err(error) => {
                    notes.push(format!("{}{tag}:err {error}", layout as char));
                    if fixed && stale_link_error(&error) {
                        return Err(error);
                    }
                    if fixed {
                        disable_search(&mut notes);
                        *probe = notes.join(" | ");
                        return Ok(None);
                    }
                    if stale_link_error(&error) {
                        // A rejected layout can drop the socket. Probe the next
                        // candidate on a fresh connection instead of failing the page.
                        *link = HistoryLink::open(config_dir, endpoint, session)?;
                    }
                    continue;
                }
            };
            let nonempty = match search_response_valid(&response) {
                Ok(nonempty) => nonempty,
                Err(error) => {
                    notes.push(format!("{}{tag}:{error}", layout as char));
                    if fixed {
                        disable_search(&mut notes);
                        *probe = notes.join(" | ");
                        return Ok(None);
                    }
                    // A structural rejection is about the layout, not the filter.
                    continue 'layouts;
                }
            };
            notes.push(format!("{}{tag}:{}", layout as char, if nonempty { "ok" } else { "empty" }));
            if nonempty && !fixed {
                let control = link.call(config_dir, endpoint, || {
                    history_request(peer, access_hash, offset_id, HISTORY_LIMIT)
                }, client)?.0;
                let documents = document_ids(&control)?;
                let videos = video_ids(&control)?;
                if videos.is_empty() {
                    // No document in the control window: nothing to prove yet.
                    notes.push("ctl=none".into());
                    *probe = notes.join(" | ");
                    return Ok(None);
                }
                let offered = document_ids(&response)?;
                let missing_videos = videos.difference(&offered).count();
                notes.push(format!("ctl docs={}/{} videos={}/{}",
                    documents.len() - documents.difference(&offered).count(), documents.len(),
                    videos.len() - missing_videos, videos.len()));
                if missing_videos > 0 {
                    continue;
                }
                *SEARCH_LAYOUT.lock().unwrap_or_else(|e| e.into_inner()) =
                    SearchLayout::Layout { layout, filter: *filter };
            }
            // An empty answer is kept as an ending page. Kotlin still compares
            // it with an unfiltered page before trusting it.
            *probe = notes.join(" | ");
            return Ok(Some((response, request_ms)));
        }
    }
    *probe = notes.join(" | ");
    Ok(None)
}

fn disable_search(notes: &mut Vec<String>) {
    *SEARCH_LAYOUT.lock().unwrap_or_else(|e| e.into_inner()) = SearchLayout::Disabled;
    notes.push("disabled".into());
}

fn document_ids(response: &[u8]) -> Result<HashSet<u32>, String> {
    Ok(types::parse_messages_container(response)?
        .iter()
        .filter(|message| message.media_ctor == types::C_MEDIA_DOCUMENT)
        .map(|message| message.real_id)
        .collect())
}

// The catalog keeps video documents, so the control check only demands that
// every video below the offset shows up in the filtered page.
fn video_ids(response: &[u8]) -> Result<HashSet<u32>, String> {
    let mut ids = HashSet::new();
    for message in types::parse_messages_container(response)? {
        if message.media_ctor != types::C_MEDIA_DOCUMENT {
            continue;
        }
        if let Ok(Some(media)) = types::find_message_media(response, message.real_id) {
            if types::document_meta(&media).map_or(false, |(mime, _, _)| mime.starts_with("video/")) {
                ids.insert(message.real_id);
            }
        }
    }
    Ok(ids)
}
fn search_response_valid(response: &[u8]) -> Result<bool, String> {
    let declared = history_count(response)?;
    let messages = types::parse_messages_container(response)?;
    if declared != messages.len() {
        return Err("INCOMPLETE_PAGE".into());
    }
    if messages.windows(2).any(|pair| pair[0].real_id <= pair[1].real_id) {
        return Err("SEARCH_ORDER".into());
    }
    Ok(declared > 0)
}

fn current_client() -> ClientProfile {
    CLIENT.lock().unwrap_or_else(|e| e.into_inner()).clone()
}

fn document_identity(media: &[u8]) -> Option<(u64, u64, u32)> {
    if media.len() < 24 {
        return None;
    }
    let mut reader = TLReader::new(media);
    if reader.ctor().ok()? != types::C_MEDIA_DOCUMENT {
        return None;
    }
    let flags = reader.uint().ok()?;
    if flags & 1 == 0 {
        return None;
    }
    reader.ctor().ok()?;
    let id = reader.ulong().ok()?;
    let access_hash = reader.ulong().ok()?;
    let date = reader.uint().ok()?;
    Some((id, access_hash, date))
}

// A GIF may be carried in an MP4 document that also has a video attribute.
// Only inspect TL attribute vectors, since thumbnails and captions can contain arbitrary bytes.
fn has_animated_attribute(media: &[u8]) -> bool {
    for (index, word) in media.chunks_exact(4).enumerate() {
        if word != types::C_VECTOR.to_le_bytes() {
            continue;
        }
        let attributes = &media[index * 4 + 4..];
        let mut reader = TLReader::new(attributes);
        let Ok(count @ 1..=64) = reader.uint() else {
            continue;
        };
        for _ in 0..count {
            match reader.ctor() {
                Ok(0x11B5_8939) => return true,
                Ok(0x0EF0_2CE6) => reader.pos += 16, // flags, duration, width, height
                Ok(0x6C37_C15C) => reader.pos += 8,  // image size
                Ok(0x1559_0068) if reader.string().is_ok() => {}
                Ok(0x9801_D2F7) => {}
                _ => break,
            }
            if reader.pos >= attributes.len() {
                break;
            }
        }
    }
    false
}

fn video_attribute(media: &[u8]) -> Option<(i32, i32, i32)> {
    let marker = 0x0EF0_2CE6u32.to_le_bytes();
    let mut position = 0usize;
    while position + 20 <= media.len() {
        if media[position..position + 4] == marker {
            let parsed = (|| {
                let mut reader = TLReader::new(&media[position + 4..]);
                reader.uint().ok()?;
                let duration = reader.int().ok()?.max(0);
                let width = reader.int().ok()?.max(0);
                let height = reader.int().ok()?.max(0);
                (width > 0 && height > 0).then_some((duration, width, height))
            })();
            if parsed.is_some() {
                return parsed;
            }
        }
        position += 4;
    }
    None
}

#[derive(Clone)]
struct ScannedDialog {
    peer_type: &'static str,
    peer_id: u32,
    access_hash: u64,
    title: String,
    username: String,
    avatar: Option<PhotoPart>,
}

fn scan_dialog_entities(raw: &[u8]) -> Vec<ScannedDialog> {
    let mut result = Vec::new();
    let mut position = 0usize;
    while position + 16 <= raw.len() {
        let ctor = u32::from_le_bytes(raw[position..position + 4].try_into().unwrap());
        let parsed = match ctor {
            0xB7E3_7196 | 0x3BDA_1BDE => parse_dialog_chat(raw, position, false),
            0x450B_7115 | 0xD31A_961E => parse_dialog_chat(raw, position, true),
            _ => None,
        };
        if let Some(dialog) = parsed {
            result.push(dialog);
        }
        position += 4;
    }
    result
}

fn parse_dialog_chat(raw: &[u8], position: usize, channel: bool) -> Option<ScannedDialog> {
    let mut reader = TLReader::new(raw);
    reader.pos = position;
    reader.ctor().ok()?;
    let flags = reader.uint().ok()?;
    let id = reader.uint().ok()?;
    if id == 0 {
        return None;
    }
    let access_hash = if channel && flags & 0x2000 != 0 {
        reader.ulong().ok()?
    } else {
        0
    };
    let title = reader.string().ok()?;
    if title.trim().is_empty() || title.chars().any(char::is_control) {
        return None;
    }
    let username = if channel && flags & 0x40 != 0 {
        reader.string().ok()?.to_string()
    } else {
        String::new()
    };
    let photo_ctor = reader.peek_uint()?;
    let avatar = match photo_ctor {
        0x6153_276A => {
            reader.ctor().ok()?;
            parse_photo_part(&mut reader)
        }
        0xD20B_9F3C => {
            reader.ctor().ok()?;
            reader.uint().ok()?;
            parse_photo_part(&mut reader)
        }
        _ => None,
    };
    Some(ScannedDialog {
        peer_type: if channel { "channel" } else { "chat" },
        peer_id: id,
        access_hash,
        title: title.trim().to_string(),
        username,
        avatar,
    })
}

fn message_link(username: &str, message: u32) -> String {
    if message == 0 || username.is_empty()
        || !username.bytes().all(|byte| byte.is_ascii_alphanumeric() || byte == b'_')
    {
        return String::new();
    }
    format!("pt://resolve?domain={username}&post={message}")
}

fn parse_photo_part(reader: &mut TLReader) -> Option<PhotoPart> {
    let ctor = reader.ctor().ok()?;
    match ctor {
        0x53D6_9076 => {
            let _dc = reader.int().ok()?;
            let volume_id = reader.long().ok()?;
            let local_id = reader.int().ok()?;
            let secret = reader.long().ok()?;
            Some(PhotoPart {
                volume_id,
                local_id,
                secret,
                size: 0,
            })
        }
        0x4407_1204 => {
            let _flags = reader.uint().ok()?;
            let _dc = reader.int().ok()?;
            let volume_id = reader.long().ok()?;
            let local_id = reader.int().ok()?;
            let secret = reader.long().ok()?;
            Some(PhotoPart {
                volume_id,
                local_id,
                secret,
                size: 0,
            })
        }
        _ => None,
    }
}

fn photo_key(part: &PhotoPart) -> String {
    format!(
        "{:016x}-{:08x}",
        part.volume_id as u64, part.local_id as u32
    )
}

fn document_thumbnail(media: &[u8]) -> Option<PhotoPart> {
    let marker = 0x77BF_B61Bu32.to_le_bytes();
    let mut best: Option<(u64, PhotoPart)> = None;
    let mut position = 0usize;
    while position + 20 <= media.len() {
        if media[position..position + 4] == marker {
            let mut reader = TLReader::new(media);
            reader.pos = position + 4;
            let parsed = (|| {
                reader.string().ok()?;
                let part = parse_photo_part(&mut reader)?;
                let width = reader.int().ok()?.max(0) as u64;
                let height = reader.int().ok()?.max(0) as u64;
                let size = reader.uint().ok()?;
                if width == 0
                    || height == 0
                    || width > 10_000
                    || height > 10_000
                    || size > 5_000_000
                {
                    return None;
                }
                let area = width * height;
                // Tato stores several thumbnail sizes in the document. The
                // former ranking always preferred the 320px preview even when
                // a sharper size was available. Prefer the largest bounded
                // preview, and only fall back to a larger one when necessary.
                let rank = if area <= 1280 * 1280 {
                    1_000_000_000u64 + area
                } else {
                    area
                };
                Some((rank, PhotoPart { size, ..part }))
            })();
            if let Some((rank, part)) = parsed {
                if best.as_ref().map_or(true, |(current, _)| rank > *current) {
                    best = Some((rank, part));
                }
            }
        }
        position += 4;
    }
    best.map(|(_, part)| part)
}

fn load_media_registry(config_dir: &Path) -> HashMap<String, StoredMedia> {
    fs::read(config_dir.join("media.json"))
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .unwrap_or_default()
}

// One in-memory copy serves history pages, thumbnails and range reads. The
// on-disk file is a cache of re-fetchable references, so periodic flushes skip
// the fsync and only the end of a scan pays for a durable write.
fn with_media_registry<T>(
    config_dir: &Path,
    body: impl FnOnce(&mut HashMap<String, StoredMedia>) -> T,
) -> T {
    let mut pool = MEDIA_POOL.lock().unwrap_or_else(|e| e.into_inner());
    let registry = pool
        .registry
        .get_or_insert_with(|| load_media_registry(config_dir));
    body(registry)
}

fn media_registry_changed(config_dir: &Path, updates: Vec<(String, StoredMedia)>) -> Result<(), String> {
    let mut pool = MEDIA_POOL.lock().unwrap_or_else(|e| e.into_inner());
    let due = pool
        .registry_flushed
        .map_or(true, |at| at.elapsed() >= REGISTRY_FLUSH_EVERY);
    {
        let registry = pool
            .registry
            .get_or_insert_with(|| load_media_registry(config_dir));
        for (key, media) in updates {
            registry.insert(key, media);
        }
    }
    pool.registry_dirty = true;
    if !due {
        return Ok(());
    }
    let bytes = {
        let registry = pool
            .registry
            .get_or_insert_with(|| load_media_registry(config_dir));
        serde_json::to_vec(&*registry).map_err(|e| format!("MEDIA_IO:{e}"))?
    };
    replace_file(&config_dir.join("media.json"), &bytes, false)?;
    pool.registry_flushed = Some(Instant::now());
    pool.registry_dirty = false;
    Ok(())
}

fn flush_media_registry(config_dir: &Path) -> Result<(), String> {
    let mut pool = MEDIA_POOL.lock().unwrap_or_else(|e| e.into_inner());
    if !pool.registry_dirty {
        return Ok(());
    }
    let registry = pool
        .registry
        .get_or_insert_with(|| load_media_registry(config_dir));
    let bytes = serde_json::to_vec(&*registry).map_err(|e| format!("MEDIA_IO:{e}"))?;
    replace_file(&config_dir.join("media.json"), &bytes, true)?;
    pool.registry_flushed = Some(Instant::now());
    pool.registry_dirty = false;
    Ok(())
}

fn fetch_avatar(
    config_dir: &Path,
    endpoint: &str,
    account: &str,
    peer_type: &str,
    peer_id: u32,
    output_path: &Path,
) -> String {
    let result = (|| {
        require_scope(config_dir, account)?;
        let key = format!("{account}:{peer_type}:{peer_id}");
        let avatar = DIALOGS
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&key)
            .and_then(|dialog| dialog.avatar.clone())
            .ok_or_else(|| "AVATAR_UNAVAILABLE".to_string())?;
        fetch_photo(config_dir, endpoint, &avatar, output_path)
    })();
    match result {
        Ok(()) => serde_json::to_string(&CommandResult::ok("avatar_saved"))
            .expect("serialize avatar result"),
        Err(error) => CommandResult::text(error),
    }
}

fn fetch_thumbnail(
    config_dir: &Path,
    endpoint: &str,
    reference: MediaRef<'_>,
    output_path: &Path,
) -> String {
    let result = (|| {
        require_scope(config_dir, reference.account)?;
        let media = with_media_registry(config_dir, |registry| reference.lookup(registry).cloned())
            .ok_or_else(|| "THUMBNAIL_UNAVAILABLE".to_string())?;
        let thumbnail = media
            .thumbnail
            .ok_or_else(|| "THUMBNAIL_UNAVAILABLE".to_string())?;
        fetch_photo(config_dir, endpoint, &thumbnail, output_path)
    })();
    match result {
        Ok(()) => serde_json::to_string(&CommandResult::ok("thumbnail_saved"))
            .expect("serialize thumbnail result"),
        Err(error) => CommandResult::text(error),
    }
}

fn fetch_photo(
    config_dir: &Path,
    endpoint: &str,
    photo: &PhotoPart,
    output_path: &Path,
) -> Result<(), String> {
    let _slot = PhotoSlot::acquire()?;
    let expected = photo.size as usize;
    if expected == 0 || expected > 5_000_000 {
        return Err("THUMBNAIL_TOO_LARGE".into());
    }
    let session = (
        config_dir.to_owned(),
        endpoint.to_owned(),
        fs::metadata(config_dir.join("authkey.bin"))
            .and_then(|m| m.modified())
            .map_err(|_| "SESSION_MISSING".to_string())?,
        config_dir.to_string_lossy().to_string(),
    );
    let idle = {
        let mut pool = PHOTO_POOL.lock().unwrap_or_else(|e| e.into_inner());
        if pool.session.as_ref() != Some(&session) {
            *pool = PhotoPool::default();
            pool.session = Some(session.clone());
        }
        pool.idle
            .retain(|(time, conn)| time.elapsed() < Duration::from_secs(25) && routes::matches(endpoint, conn));
        pool.idle.pop()
    };
    let mut reused = idle.is_some();
    let mut connection = match idle {
        Some((_, connection)) => connection,
        None => connect(config_dir, endpoint)?,
    };
    let client = current_client();
    let mut offset = 0usize;
    let mut bytes = Vec::with_capacity(expected.max(262_144));
    let mut attempts = 0usize;
    loop {
        attempts += 1;
        let mut query = TLWriter::new();
        query.ctor(schema::find_ctor("upload.getFile").ok_or("UPLOAD_UNAVAILABLE")?);
        query.ctor(0x1463_7196);
        query.long(photo.volume_id);
        query.int(photo.local_id);
        query.long(photo.secret);
        query.int(offset as i32);
        query.int(262_144);
        let response = match invoke_tato(&mut connection, query.build(), &client) {
            Ok(response) => response,
            Err(error) if reused && offset == 0 && error == "NETWORK_OR_PROTOCOL" => {
                reused = false;
                connection = connect(config_dir, endpoint)?;
                continue;
            }
            Err(_error) if attempts < 4 => {
                reused = false;
                connection = connect(config_dir, endpoint)?;
                attempts = 0;
                continue;
            }
            Err(error) => return Err(error),
        };
        let part = upload_bytes(&response)?;
        if part.is_empty() {
            return Err("PHOTO_EMPTY".into());
        }
        let take = if expected == 0 {
            part.len()
        } else {
            part.len().min(expected.saturating_sub(bytes.len()))
        };
        bytes.extend_from_slice(&part[..take]);
        if expected == 0 || bytes.len() >= expected || part.len() < 262_144 {
            break;
        }
        offset = bytes.len();
    }
    connection.drain_updates();
    {
        let mut pool = PHOTO_POOL.lock().unwrap_or_else(|e| e.into_inner());
        if pool.session.as_ref() == Some(&session) && pool.idle.len() < PHOTO_POOL_MAX_IDLE {
            pool.idle.push((Instant::now(), connection));
        }
    }
    if let Some(parent) = output_path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("PHOTO_IO:{e}"))?;
    }
    write_private_file(output_path, &bytes)
}

fn upload_bytes(response: &[u8]) -> Result<Vec<u8>, String> {
    if response.len() < 12 {
        return Err("UPLOAD_RESPONSE_TOO_SHORT".into());
    }
    let mut reader = TLReader::new(response);
    if reader.ctor().map_err(|e| e.to_string())? != 0x096A_18D5 {
        return Err("UPLOAD_RESPONSE_INVALID".into());
    }
    reader.ctor().map_err(|e| e.to_string())?;
    reader.int().map_err(|e| e.to_string())?;
    reader.bytes().map_err(|e| e.to_string())
}

fn probe_media(config_dir: &Path, endpoint: &str, reference: MediaRef<'_>) -> String {
    let _guard = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
    let result: Result<(), String> = (|| {
        require_scope(config_dir, reference.account)?;
        let media = with_media_registry(config_dir, |registry| reference.lookup(registry).cloned())
            .ok_or_else(|| "MEDIA_NOT_INDEXED".to_string())?;
        let document_id = reference
            .id
            .strip_prefix("tato-doc-")
            .and_then(|value| value.parse::<u64>().ok())
            .ok_or_else(|| "MEDIA_ID_INVALID".to_string())?;
        let mut connection = connect(config_dir, endpoint)?;
        let mut query = TLWriter::new();
        query.ctor(schema::find_ctor("upload.getFile").ok_or("UPLOAD_UNAVAILABLE")?);
        query.ctor(0x430F_0724);
        query.long(document_id as i64);
        query.long(media.access_hash as i64);
        query.int(media.version);
        query.int(0);
        query.int(4096);
        let client = current_client();
        let response = invoke_tato(&mut connection, query.build(), &client)?;
        if upload_bytes(&response)?.is_empty() {
            return Err("MEDIA_RANGE_EMPTY".into());
        }
        Ok(())
    })();
    match result {
        Ok(()) => {
            serde_json::to_string(&CommandResult::ok("available")).expect("serialize probe result")
        }
        Err(error) => CommandResult::text(error),
    }
}

fn read_media_range(
    config_dir: &Path,
    endpoint: &str,
    reference: MediaRef<'_>,
    offset: u32,
    length: i32,
) -> Result<Vec<u8>, String> {
    if length <= 0 {
        return Err("MEDIA_RANGE_INVALID".into());
    }
    if offset % 4096 != 0 {
        return Err("MEDIA_RANGE_OFFSET_UNALIGNED".into());
    }
    let document_id = reference
        .id
        .strip_prefix("tato-doc-")
        .and_then(|value| value.parse::<u64>().ok())
        .ok_or_else(|| "MEDIA_ID_INVALID".to_string())?;
    let modified = fs::metadata(config_dir.join("authkey.bin"))
        .and_then(|m| m.modified())
        .map_err(|_| "SESSION_MISSING".to_string())?;
    let session = (
        config_dir.to_owned(),
        modified,
        reference.account.to_owned(),
    );
    let (media, idle) = {
        let mut pool = MEDIA_POOL.lock().unwrap_or_else(|e| e.into_inner());
        if pool.session.as_ref() != Some(&session) {
            require_scope(config_dir, reference.account)?;
            *pool = MediaPool::default();
            pool.session = Some(session.clone());
        }
        let registry = pool
            .registry
            .get_or_insert_with(|| load_media_registry(config_dir));
        let media = reference
            .lookup(registry)
            .cloned()
            .ok_or_else(|| "MEDIA_NOT_INDEXED".to_string())?;
        // A speed test borrows only connections to the requested address.
        // Keep other lanes warm for normal playback.
        pool.idle.retain(|(time, _)| time.elapsed() < Duration::from_secs(25));
        let index = pool.idle.iter().rposition(|(_, conn)| routes::matches(endpoint, conn));
        (media, index.map(|i| pool.idle.swap_remove(i)))
    };
    let mut reused = idle.is_some();
    let mut connection = match idle {
        Some((_, connection)) => connection,
        None => connect(config_dir, endpoint)?,
    };
    let client = current_client();
    let wanted = length as usize;
    let mut output = Vec::with_capacity(wanted);
    let started = Instant::now();
    let mut attempts = 0usize;

    while output.len() < wanted {
        attempts += 1;
        if attempts > 64 || started.elapsed() > Duration::from_secs(30) {
            return Err("MEDIA_RANGE_STALLED".into());
        }
        let remaining = wanted - output.len();
        let request_offset = offset
            .checked_add(output.len() as u32)
            .ok_or_else(|| "MEDIA_RANGE_INVALID".to_string())?;
        if request_offset % 4096 != 0 {
            return Err("MEDIA_RANGE_UNALIGNED".into());
        }
        let mut query = TLWriter::new();
        query.ctor(schema::find_ctor("upload.getFile").ok_or("UPLOAD_UNAVAILABLE")?);
        query.ctor(0x430F_0724);
        query.long(document_id as i64);
        query.long(media.access_hash as i64);
        query.int(media.version);
        query.int(request_offset as i32);
        query.int(remaining.min(262_144) as i32);
        let response = match invoke_tato(&mut connection, query.build(), &client) {
            Ok(response) => response,
            Err(error) if reused && error == "NETWORK_OR_PROTOCOL" => {
                reused = false;
                connection = connect(config_dir, endpoint)?;
                continue;
            }
            Err(error) => return Err(error),
        };
        let bytes = upload_bytes(&response)?;
        if bytes.is_empty() {
            return Err("MEDIA_RANGE_EMPTY".into());
        }
        if bytes.len() != remaining
            && (bytes.len() > remaining || bytes.len() < 4096 || bytes.len() % 4096 != 0)
        {
            return Err("MEDIA_RANGE_SHORT".into());
        }
        output.extend_from_slice(&bytes);
    }
    connection.drain_updates();
    let mut pool = MEDIA_POOL.lock().unwrap_or_else(|e| e.into_inner());
    if pool.session.as_ref() != Some(&session) {
        return Err("SESSION_CHANGED".into());
    }
    if pool.idle.len() < 64 {
        pool.idle.push((Instant::now(), connection));
    }
    Ok(output)
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_resetMediaPool(
    _env: JNIEnv<'_>,
    _this: JObject<'_>,
) {
    let _guard = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
    *PENDING.lock().unwrap_or_else(|e| e.into_inner()) = None;
    DIALOGS.lock().unwrap_or_else(|e| e.into_inner()).clear();
    *HISTORY_LINK.lock().unwrap_or_else(|e| e.into_inner()) = None;
    *SEARCH_LAYOUT.lock().unwrap_or_else(|e| e.into_inner()) = SearchLayout::Unknown;
    *MEDIA_POOL.lock().unwrap_or_else(|e| e.into_inner()) = MediaPool::default();
}

// A logout drops temporary references, while the catalog keeps its scan cursor.
// Resolve just the requested origin again instead of replaying the entire chat.
fn resolve_media(
    config_dir: &Path,
    endpoint: &str,
    chat: &str,
    message: u32,
    reference: MediaRef<'_>,
) -> Result<(), String> {
    let _guard = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
    require_scope(config_dir, reference.account)?;
    if reference.origin != format!("{chat}:{message}:0") {
        return Err("MEDIA_CHANGED".into());
    }
    {
        let mut pool = MEDIA_POOL.lock().unwrap_or_else(|e| e.into_inner());
        let registry = pool
            .registry
            .get_or_insert_with(|| load_media_registry(config_dir));
        if reference.lookup(registry).is_some() {
            return Ok(());
        }
    }
    let (kind, id) = chat.split_once('_').ok_or("PEER_INVALID")?;
    let peer = id.parse::<u32>().map_err(|_| "PEER_INVALID")?;
    let offset = message.checked_add(1).ok_or("OFFSET_INVALID")?;
    if !DIALOGS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .contains_key(&format!("{}:{kind}:{peer}", reference.account))
    {
        list_dialogs_inner(config_dir, endpoint)?;
    }
    let page = fetch_history_inner(config_dir, endpoint, kind, peer, offset, 1, false)?;
    if page.videos.iter().any(|row| {
        row.message == message.to_string()
            && row.account == reference.account
            && !row.unavailable
            && row.media_id == reference.id
            && row.version == reference.date
            && row.reference_version.unwrap_or(0) == reference.version
            && row.size == reference.size
    }) {
        Ok(())
    } else {
        Err("MEDIA_CHANGED".into())
    }
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_resolveMedia(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    config_dir: jstring,
    endpoint: jstring,
    chat: jstring,
    message: i64,
    account: jstring,
    origin: jstring,
    version: i32,
    media_id: jstring,
    date: i64,
    size: i64,
) -> jni::sys::jboolean {
    let result = (|| {
        let directory = jni_string(&mut env, config_dir)?;
        let endpoint = jni_string(&mut env, endpoint)?;
        let chat = jni_string(&mut env, chat)?;
        let account = jni_string(&mut env, account)?;
        let origin = jni_string(&mut env, origin)?;
        let media_id = jni_string(&mut env, media_id)?;
        let message = u32::try_from(message).map_err(|_| "OFFSET_INVALID")?;
        resolve_media(
            Path::new(&directory),
            &endpoint,
            &chat,
            message,
            MediaRef {
                account: &account,
                origin: &origin,
                version,
                id: &media_id,
                date,
                size,
            },
        )
    })();
    result.is_ok().into()
}

fn send_email_code_inner(
    config_dir: &Path,
    endpoint: &str,
    email: &str,
    client: ClientProfile,
) -> Result<(CommandResult, PendingLogin), String> {
    let email = email.trim();
    if email.is_empty() {
        return Err("EMAIL_REQUIRED".into());
    }
    let mut connection = connect(config_dir, endpoint)?;
    let mut request = TLWriter::new();
    request.ctor(AUTH_SEND_EMAIL_CODE);
    request.int(8); // for_sign_in
    request.string(email);
    request.int(TATO_API_ID);
    request.string(TATO_API_HASH);
    let response = invoke_tato(&mut connection, request.build(), &client)?;
    let sent = parse_sent_code(&response)?;

    let status = if sent.captcha_required {
        "captcha_required"
    } else {
        "code_sent"
    };
    let result = CommandResult {
        ok: true,
        status,
        code: None,
        code_length: sent.code_length,
        delivery: Some(sent.delivery),
    };
    Ok((
        result,
        PendingLogin {
            config_dir: config_dir.to_path_buf(),
            endpoint: endpoint.to_string(),
            email: email.to_string(),
            code_hash: sent.code_hash,
            client,
        },
    ))
}

struct SentCode {
    code_hash: String,
    code_length: Option<i32>,
    delivery: &'static str,
    captcha_required: bool,
}

fn parse_sent_code(raw: &[u8]) -> Result<SentCode, String> {
    if raw.len() < 4 {
        return Err("LOGIN_RESPONSE_TOO_SHORT".into());
    }
    let constructor = u32::from_le_bytes(raw[..4].try_into().unwrap());
    if constructor != AUTH_SENT_CODE && constructor != AUTH_SENT_CODE_CAPTCHA {
        return Err(format!("LOGIN_RESPONSE:0x{constructor:08X}"));
    }

    let mut reader = TLReader::new(&raw[4..]);
    let _flags = reader.int().map_err(|e| e.to_string())?;
    let code_type = reader.ctor().map_err(|e| e.to_string())?;
    let (delivery, code_length) = match code_type {
        AUTH_CODE_TYPE_FLASH_CALL => {
            let _pattern = reader.string().map_err(|e| e.to_string())?;
            ("flash_call", None)
        }
        AUTH_CODE_TYPE_PUSH => {
            let _number = reader.string().map_err(|e| e.to_string())?;
            let _captcha = reader.string().map_err(|e| e.to_string())?;
            let _captcha_hash = reader.string().map_err(|e| e.to_string())?;
            ("push", None)
        }
        value if AUTH_CODE_TYPE_LENGTH.contains(&value) => {
            let length = reader.int().map_err(|e| e.to_string())?;
            let label = if value == 0x143D_BBF1 {
                "email"
            } else if value == 0xC000_BBA2 {
                "sms"
            } else if value == 0x3DDB_5986 {
                "app"
            } else if value == 0x5353_E5A7 {
                "call"
            } else {
                "other"
            };
            (label, Some(length))
        }
        value => return Err(format!("UNKNOWN_CODE_TYPE:0x{value:08X}")),
    };
    let code_hash = reader.string().map_err(|e| e.to_string())?;
    Ok(SentCode {
        code_hash,
        code_length,
        delivery,
        captcha_required: constructor == AUTH_SENT_CODE_CAPTCHA,
    })
}

pub fn sign_in_with_email_code(code: &str) -> String {
    let _guard = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
    let pending = PENDING.lock().unwrap_or_else(|e| e.into_inner()).clone();
    let Some(pending) = pending else {
        return CommandResult::text("CODE_REQUEST_EXPIRED");
    };
    match sign_in_inner(&pending, code.trim()) {
        Ok(()) => {
            *PENDING.lock().unwrap_or_else(|e| e.into_inner()) = None;
            serde_json::to_string(&CommandResult::ok("authorized"))
                .expect("serialize command result")
        }
        Err(error) if error == "SESSION_PASSWORD_NEEDED" => {
            serde_json::to_string(&CommandResult::ok("password_required"))
                .expect("serialize command result")
        }
        Err(error) => CommandResult::text(error),
    }
}

fn sign_in_inner(pending: &PendingLogin, code: &str) -> Result<(), String> {
    if code.is_empty() {
        return Err("EMAIL_CODE_REQUIRED".into());
    }
    let mut connection = connect(&pending.config_dir, &pending.endpoint)?;
    let mut request = TLWriter::new();
    request.ctor(AUTH_SIGN_IN_EMAIL);
    request.string(&pending.email);
    request.string(&pending.code_hash);
    request.string(code);
    let response = invoke_tato(&mut connection, request.build(), &pending.client)?;
    if response.len() < 4 {
        return Err("LOGIN_RESPONSE_TOO_SHORT".into());
    }
    let constructor = u32::from_le_bytes(response[..4].try_into().unwrap());
    if constructor != AUTH_AUTHORIZATION {
        return Err(format!("LOGIN_RESPONSE:0x{constructor:08X}"));
    }
    if let Some(scope) = identity::login_scope(&response) {
        identity::write_scope(&pending.config_dir, &scope)?;
    }
    Ok(())
}

fn invoke_tato(
    connection: &mut PotatoConnection,
    query: Vec<u8>,
    client: &ClientProfile,
) -> Result<Vec<u8>, String> {
    connection
        .invoke(&wrap_tato_request(query, client))
        .map_err(map_rpc_error)
}

fn wrap_tato_request(query: Vec<u8>, client: &ClientProfile) -> Vec<u8> {
    let mut request = TLWriter::new();
    request.ctor(INVOKE_WITH_LAYER);
    request.int(TATO_CLIENT_LAYER);
    request.ctor(INIT_CONNECTION);
    request.int(0);
    request.int(TATO_API_ID);
    request.string(&client.device_model);
    request.string(&client.system_version);
    request.string(TATO_APP_VERSION);
    request.string(&client.system_language);
    request.string("android");
    request.string(&client.app_language);
    request.buf.extend_from_slice(&query);
    request.build()
}

fn connect(config_dir: &Path, endpoint: &str) -> Result<PotatoConnection, String> {
    fs::create_dir_all(config_dir).map_err(|e| format!("CONFIG_IO:{e}"))?;
    let auth_key = config_dir.join("authkey.bin");
    if fs::metadata(&auth_key).map(|m| m.len()).unwrap_or(0) != 256 {
        return Err("SESSION_MISSING".into());
    }
    HOME_INIT.call_once(|| std::env::set_var("TATOTALK_HOME", config_dir));
    routes::open(endpoint, |address, timeout| {
        let connection = PotatoConnection::new_at(None, timeout.as_secs(), Some(address))
            .map_err(map_rpc_error)?;
        connection.set_io_timeout(DEFAULT_TIMEOUT).map_err(|_| "NETWORK_OR_PROTOCOL".to_string())?;
        Ok(connection)
    })
}

fn map_rpc_error(error: String) -> String {
    let Some((_, message)) = error.rsplit_once(": ") else {
        return "NETWORK_OR_PROTOCOL".into();
    };
    let message = message.trim();
    if message
        .chars()
        .all(|c| c.is_ascii_uppercase() || c.is_ascii_digit() || c == '_')
    {
        return message.to_string();
    }
    if error.starts_with("command failed: RPC error 401: SESSION_PASSWORD_NEEDED") {
        return "SESSION_PASSWORD_NEEDED".into();
    }
    // std::io::Error Display capitalizes ("Connection reset by peer"), and a
    // stale socket must surface as a network failure rather than a login one.
    let lower = message.to_ascii_lowercase();
    if lower.contains("timed out") || lower.contains("connection") || lower.contains("os error") {
        return "NETWORK_OR_PROTOCOL".into();
    }
    // Only HTTP-style 401 auth rejections are login failures. Arbitrary RPC
    // errors carry free-form text and must not trigger reconnects or logout UI.
    if error.contains("RPC error 401:") || error.starts_with("401 ") || message.starts_with("401 ") {
        return "AUTH_FAILED".into();
    }
    if let Some(pos) = error.find("RPC error ") {
        let rest = &error[pos + 10..];
        let digits: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
        let short: String = message
            .chars()
            .filter(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == ' ')
            .take(32)
            .collect();
        if !digits.is_empty() {
            return format!("RPC_{digits}_{}", short.trim().replace(' ', "_"));
        }
    }
    "RPC_FAILED".into()
}

fn write_private_file(path: &Path, bytes: &[u8]) -> Result<(), String> {
    replace_file(path, bytes, true)
}

fn replace_file(path: &Path, bytes: &[u8], durable: bool) -> Result<(), String> {
    let mut suffix = [0u8; 16];
    getrandom::fill(&mut suffix).map_err(|e| format!("CONFIG_IO:{e}"))?;
    let suffix: String = suffix.iter().map(|byte| format!("{byte:02x}")).collect();
    let temporary = path.with_extension(format!("bin.{suffix}.tmp"));
    let result = (|| {
        let mut options = fs::OpenOptions::new();
        // O_EXCL / CREATE_NEW refuses a pre-existing symlink or file, so a
        // local attacker cannot redirect the write through a predicted name.
        options.create_new(true).write(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let mut file = options
            .open(&temporary)
            .map_err(|e| format!("CONFIG_IO:{e}"))?;
        file.write_all(bytes)
            .map_err(|e| format!("CONFIG_IO:{e}"))?;
        if durable {
            file.sync_all().map_err(|e| format!("CONFIG_IO:{e}"))?;
        }
        fs::rename(&temporary, path).or_else(|first| {
            if path.exists() {
                fs::remove_file(path).map_err(|e| format!("CONFIG_IO:{e}"))?;
                fs::rename(&temporary, path).map_err(|e| format!("CONFIG_IO:{e}"))
            } else {
                Err(format!("CONFIG_IO:{first}"))
            }
        })
    })();
    if result.is_err() {
        let _ = fs::remove_file(&temporary);
    }
    result
}

fn jni_string(env: &mut JNIEnv<'_>, value: jstring) -> Result<String, String> {
    let input = if value.is_null() {
        return Err("MISSING_ARGUMENT".into());
    } else {
        unsafe { JString::from_raw(value) }
    };
    env.get_string(&input)
        .map(Into::into)
        .map_err(|e| format!("JNI:{e}"))
}

fn jni_return(env: &mut JNIEnv<'_>, value: String) -> jstring {
    env.new_string(value)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_establishSession(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    config_dir: jstring,
    endpoint: jstring,
) -> jstring {
    let result = (|| {
        let config_dir = jni_string(&mut env, config_dir)?;
        let endpoint = jni_string(&mut env, endpoint)?;
        Ok::<_, String>(establish_session(Path::new(&config_dir), &endpoint))
    })()
    .unwrap_or_else(CommandResult::text);
    jni_return(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_sendEmailCode(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    config_dir: jstring,
    endpoint: jstring,
    email: jstring,
    device_model: jstring,
    system_version: jstring,
    system_language: jstring,
    app_language: jstring,
) -> jstring {
    let result = (|| {
        let config_dir = jni_string(&mut env, config_dir)?;
        let endpoint = jni_string(&mut env, endpoint)?;
        let email = jni_string(&mut env, email)?;
        let client = ClientProfile {
            device_model: jni_string(&mut env, device_model)?,
            system_version: jni_string(&mut env, system_version)?,
            system_language: jni_string(&mut env, system_language)?,
            app_language: jni_string(&mut env, app_language)?,
        };
        Ok::<_, String>(send_email_code_with_profile(
            Path::new(&config_dir),
            &endpoint,
            &email,
            client,
        ))
    })()
    .unwrap_or_else(CommandResult::text);
    jni_return(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_signInWithEmailCode(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    code: jstring,
) -> jstring {
    let result = jni_string(&mut env, code)
        .map(|code| sign_in_with_email_code(&code))
        .unwrap_or_else(CommandResult::text);
    jni_return(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_accountScope(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    config_dir: jstring,
    endpoint: jstring,
) -> jstring {
    let _guard = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
    let result = (|| {
        let directory = jni_string(&mut env, config_dir)?;
        let endpoint = jni_string(&mut env, endpoint)?;
        account_scope(Path::new(&directory), &endpoint)
    })();
    jni_return(
        &mut env,
        result.unwrap_or_else(|error| match error.as_str() {
            "SELF_VECTOR" | "SESSION_MISSING" | "NETWORK_OR_PROTOCOL" => error,
            _ => "SELF_UNAVAILABLE".into(),
        }),
    )
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_listDialogs(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    config_dir: jstring,
    endpoint: jstring,
) -> jstring {
    let result = (|| {
        let config_dir = jni_string(&mut env, config_dir)?;
        let endpoint = jni_string(&mut env, endpoint)?;
        Ok::<_, String>(list_dialogs(Path::new(&config_dir), &endpoint))
    })()
    .unwrap_or_else(CommandResult::text);
    jni_return(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_history(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    config_dir: jstring,
    endpoint: jstring,
    account: jstring,
    peer_type: jstring,
    peer_id: i64,
    offset_id: i64,
    limit: i32,
    fast: jboolean,
) -> jstring {
    let result = (|| {
        let config_dir = jni_string(&mut env, config_dir)?;
        let endpoint = jni_string(&mut env, endpoint)?;
        let account = jni_string(&mut env, account)?;
        let peer_type = jni_string(&mut env, peer_type)?;
        let peer_id = u32::try_from(peer_id).map_err(|_| "PEER_INVALID".to_string())?;
        let offset_id = u32::try_from(offset_id).map_err(|_| "OFFSET_INVALID".to_string())?;
        Ok::<_, String>(fetch_history(
            Path::new(&config_dir),
            &endpoint,
            &account,
            &peer_type,
            peer_id,
            offset_id,
            limit,
            fast != JNI_FALSE,
        ))
    })()
    .unwrap_or_else(CommandResult::text);
    jni_return(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_setFastHistory(
    _env: JNIEnv<'_>,
    _this: JObject<'_>,
    enabled: jboolean,
) {
    let _guard = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
    if enabled == JNI_FALSE {
        *SEARCH_LAYOUT.lock().unwrap_or_else(|e| e.into_inner()) = SearchLayout::Disabled;
    }
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_flushMediaRegistry(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    config_dir: jstring,
) -> jstring {
    let _guard = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
    let result = jni_string(&mut env, config_dir)
        .and_then(|directory| flush_media_registry(Path::new(&directory)))
        .map(|()| serde_json::to_string(&CommandResult::ok("media_flushed")).expect("serialize flush"))
        .unwrap_or_else(CommandResult::text);
    jni_return(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_messageState(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    config_dir: jstring,
    endpoint: jstring,
    account: jstring,
    chat: jstring,
    message: i64,
) -> jstring {
    let _guard = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
    let result = (|| {
        let dir = jni_string(&mut env, config_dir)?;
        let endpoint = jni_string(&mut env, endpoint)?;
        let account = jni_string(&mut env, account)?;
        let chat = jni_string(&mut env, chat)?;
        let message = u32::try_from(message).map_err(|_| "MESSAGE_INVALID")?;
        identity::verify_message(Path::new(&dir), &endpoint, &account, &chat, message)
    })();
    let state = match result {
        Ok(state) => state,
        Err(error) if error == "NETWORK_OR_PROTOCOL" => "network",
        Err(error) if error == "MESSAGE_ID_INVALID" => "invalid",
        Err(_) => "unavailable",
    };
    jni_return(&mut env, state.into())
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_fetchAvatar(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    config_dir: jstring,
    endpoint: jstring,
    account: jstring,
    peer_type: jstring,
    peer_id: i64,
    output_path: jstring,
) -> jstring {
    let result = (|| {
        let config_dir = jni_string(&mut env, config_dir)?;
        let endpoint = jni_string(&mut env, endpoint)?;
        let account = jni_string(&mut env, account)?;
        let peer_type = jni_string(&mut env, peer_type)?;
        let peer_id = u32::try_from(peer_id).map_err(|_| "PEER_INVALID".to_string())?;
        let output_path = jni_string(&mut env, output_path)?;
        Ok::<_, String>(fetch_avatar(
            Path::new(&config_dir),
            &endpoint,
            &account,
            &peer_type,
            peer_id,
            Path::new(&output_path),
        ))
    })()
    .unwrap_or_else(CommandResult::text);
    jni_return(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_fetchThumbnail(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    config_dir: jstring,
    endpoint: jstring,
    account: jstring,
    origin: jstring,
    version: i32,
    media_id: jstring,
    date: i64,
    size: i64,
    output_path: jstring,
) -> jstring {
    let result = (|| {
        let config_dir = jni_string(&mut env, config_dir)?;
        let endpoint = jni_string(&mut env, endpoint)?;
        let account = jni_string(&mut env, account)?;
        let origin = jni_string(&mut env, origin)?;
        let media_id = jni_string(&mut env, media_id)?;
        let output_path = jni_string(&mut env, output_path)?;
        Ok::<_, String>(fetch_thumbnail(
            Path::new(&config_dir),
            &endpoint,
            MediaRef {
                account: &account,
                origin: &origin,
                version,
                id: &media_id,
                date,
                size,
            },
            Path::new(&output_path),
        ))
    })()
    .unwrap_or_else(CommandResult::text);
    jni_return(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_probeMedia(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    config_dir: jstring,
    endpoint: jstring,
    account: jstring,
    origin: jstring,
    version: i32,
    media_id: jstring,
    date: i64,
    size: i64,
) -> jstring {
    let result = (|| {
        let config_dir = jni_string(&mut env, config_dir)?;
        let endpoint = jni_string(&mut env, endpoint)?;
        let account = jni_string(&mut env, account)?;
        let origin = jni_string(&mut env, origin)?;
        let media_id = jni_string(&mut env, media_id)?;
        Ok::<_, String>(probe_media(
            Path::new(&config_dir),
            &endpoint,
            MediaRef {
                account: &account,
                origin: &origin,
                version,
                id: &media_id,
                date,
                size,
            },
        ))
    })()
    .unwrap_or_else(CommandResult::text);
    jni_return(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_readRange(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    config_dir: jstring,
    endpoint: jstring,
    account: jstring,
    origin: jstring,
    version: i32,
    media_id: jstring,
    date: i64,
    size: i64,
    offset: i64,
    length: i32,
) -> jbyteArray {
    let result = (|| {
        let config_dir = jni_string(&mut env, config_dir)?;
        let endpoint = jni_string(&mut env, endpoint)?;
        let account = jni_string(&mut env, account)?;
        let origin = jni_string(&mut env, origin)?;
        let media_id = jni_string(&mut env, media_id)?;
        let offset = u32::try_from(offset).map_err(|_| "OFFSET_INVALID".to_string())?;
        read_media_range(
            Path::new(&config_dir),
            &endpoint,
            MediaRef {
                account: &account,
                origin: &origin,
                version,
                id: &media_id,
                date,
                size,
            },
            offset,
            length,
        )
    })();
    match result {
        Ok(bytes) => env
            .byte_array_from_slice(&bytes)
            .map(|array| array.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        Err(_) => std::ptr::null_mut(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn service_message_is_a_page_edge_even_without_video() {
        let mut page = TLWriter::new();
        page.ctor(types::C_MESSAGES_SLICE).int(10).ctor(types::C_VECTOR).int(1);
        let mut record = TLWriter::new();
        record.ctor(0x8C75_C832).int(256).int(0).int(12).int(4)
            .ctor(types::C_PEER_CHAT).int(9).int(1700000000).ctor(0xA663_8B9A);
        let raw = record.build();
        page.buf.extend_from_slice(&raw);
        let container = page.build();
        assert_eq!(history_count(&container), Ok(1));
        assert!(types::parse_messages_container(&container).unwrap().is_empty());
        assert_eq!(service_edge(&raw, "chat", 9), Some((12, 1700000000000)));
        assert_eq!(service_edge(&raw, "chat", 10), None);
        assert_eq!(service_edge(&raw[..28], "chat", 9), None);
    }

    fn sent_code(constructor: u32, code_type: u32, digits: i32) -> Vec<u8> {
        let mut writer = TLWriter::new();
        writer.ctor(constructor);
        writer.int(1);
        writer.ctor(code_type);
        writer.int(digits);
        writer.string("opaque-bind");
        writer.build()
    }

    #[test]
    fn parses_email_verification_challenge_without_exposing_hash() {
        let parsed = parse_sent_code(&sent_code(AUTH_SENT_CODE, 0x143D_BBF1, 7)).unwrap();
        assert_eq!(parsed.delivery, "email");
        assert_eq!(parsed.code_length, Some(7));
        assert_eq!(parsed.code_hash, "opaque-bind");
        assert!(!parsed.captcha_required);
    }

    #[test]
    fn recognizes_additional_captcha_before_asking_for_code() {
        let parsed = parse_sent_code(&sent_code(AUTH_SENT_CODE_CAPTCHA, 0x143D_BBF1, 6)).unwrap();
        assert!(parsed.captcha_required);
    }

    #[test]
    fn keeps_protocol_error_names() {
        assert_eq!(
            map_rpc_error("command failed: RPC error 400: EMAIL_INVALID".into()),
            "EMAIL_INVALID"
        );
        assert_eq!(
            map_rpc_error("connection closed by peer".into()),
            "NETWORK_OR_PROTOCOL"
        );
    }

    #[test]
    fn wraps_login_queries_with_the_official_client_identity() {
        let mut query = TLWriter::new();
        query.ctor(AUTH_SEND_EMAIL_CODE);
        query.int(8);
        let client = ClientProfile {
            device_model: "vivo V2502A".into(),
            system_version: "SDK 36".into(),
            system_language: "zh-CN".into(),
            app_language: "zh-CN".into(),
        };

        let wire = wrap_tato_request(query.build(), &client);
        let mut reader = TLReader::new(&wire);
        assert_eq!(reader.ctor().unwrap(), INVOKE_WITH_LAYER);
        assert_eq!(reader.int().unwrap(), TATO_CLIENT_LAYER);
        assert_eq!(reader.ctor().unwrap(), INIT_CONNECTION);
        assert_eq!(reader.int().unwrap(), 0);
        assert_eq!(reader.int().unwrap(), TATO_API_ID);
        assert_eq!(reader.string().unwrap(), "vivo V2502A");
        assert_eq!(reader.string().unwrap(), "SDK 36");
        assert_eq!(reader.string().unwrap(), TATO_APP_VERSION);
        assert_eq!(reader.string().unwrap(), "zh-CN");
        assert_eq!(reader.string().unwrap(), "android");
        assert_eq!(reader.string().unwrap(), "zh-CN");
        assert_eq!(reader.ctor().unwrap(), AUTH_SEND_EMAIL_CODE);
    }

    #[test]
    fn animated_mp4_is_distinct_from_an_ordinary_video() {
        let mut attributes = TLWriter::new();
        attributes.ctor(types::C_VECTOR);
        attributes.uint(2);
        attributes.ctor(0x0EF0_2CE6);
        attributes.uint(0);
        attributes.int(3);
        attributes.int(480);
        attributes.int(640);
        attributes.ctor(0x11B5_8939);
        let bytes = attributes.build();
        assert!(has_animated_attribute(&bytes));
        assert!(!has_animated_attribute(&bytes[..bytes.len() - 4]));
        assert!(!has_animated_attribute(&bytes[8..]));
        assert!(video_attribute(&bytes).is_some());
    }

    #[test]
    fn malformed_video_attribute_candidates_do_not_hide_later_attributes() {
        let mut bytes = 0x0EF0_2CE6u32.to_le_bytes().to_vec();
        bytes.extend_from_slice(&[0, 0, 0, 0]);
        bytes.extend_from_slice(&0x0EF0_2CE6u32.to_le_bytes());
        bytes.extend_from_slice(&0u32.to_le_bytes());
        bytes.extend_from_slice(&91i32.to_le_bytes());
        bytes.extend_from_slice(&1080i32.to_le_bytes());
        bytes.extend_from_slice(&1920i32.to_le_bytes());
        assert_eq!(video_attribute(&bytes), Some((91, 1080, 1920)));
    }

    #[test]
    fn message_links_require_a_public_username() {
        assert_eq!(message_link("example_channel", 42), "pt://resolve?domain=example_channel&post=42");
        assert_eq!(message_link("", 42), "");
        assert_eq!(message_link("bad?domain=x", 42), "");
    }

    #[test]
    fn media_versions_survive_overlapping_history_and_legacy_entries() {
        let id = "tato-doc-42";
        let entry = |document_date, size| StoredMedia {
            access_hash: 0,
            version: 0,
            document_date,
            size,
            thumbnail: None,
        };
        let first = MediaRef {
            account: "tato:test",
            origin: "chat:message:0",
            version: 0,
            id,
            date: 100,
            size: 64,
        };
        let later = MediaRef {
            account: "tato:test",
            origin: "chat:message:0",
            version: 0,
            id,
            date: 200,
            size: 64,
        };
        let resized = MediaRef {
            account: "tato:test",
            origin: "chat:message:0",
            version: 0,
            id,
            date: 200,
            size: 96,
        };
        let mut registry = HashMap::from([(id.to_owned(), entry(100, 64))]);
        assert!(first.lookup(&registry).is_some());
        assert!(later.lookup(&registry).is_none());
        registry.insert(later.key(), entry(200, 64));
        registry.insert(first.key(), entry(100, 64));
        assert!(resized.lookup(&registry).is_none());
        registry.insert(resized.key(), entry(200, 96));
        assert_eq!(first.lookup(&registry).unwrap().document_date, 100);
        assert_eq!(later.lookup(&registry).unwrap().size, 64);
        assert_eq!(resized.lookup(&registry).unwrap().size, 96);
    }

    #[test]
    fn a_media_location_is_scoped_to_account_origin_and_read_version() {
        let base = MediaRef {
            account: "tato:one",
            origin: "chat_12:34:0",
            id: "tato-doc-12",
            version: 0,
            date: 100,
            size: 512,
        };
        let second = MediaRef {
            origin: "chat_12:35:0",
            ..base
        };
        let slot = MediaRef {
            origin: "chat_12:34:1",
            ..base
        };
        let newer = MediaRef { version: 1, ..base };
        let foreign = MediaRef {
            account: "tato:two",
            ..base
        };
        let mut registry = HashMap::new();
        for (i, reference) in [base, second, slot, newer].iter().enumerate() {
            registry.insert(
                reference.key(),
                StoredMedia {
                    access_hash: (i + 1) as u64,
                    version: reference.version,
                    document_date: 100,
                    size: 512,
                    thumbnail: None,
                },
            );
        }
        assert_eq!(base.lookup(&registry).unwrap().access_hash, 1);
        assert_eq!(second.lookup(&registry).unwrap().access_hash, 2);
        assert_eq!(slot.lookup(&registry).unwrap().access_hash, 3);
        assert_eq!(newer.lookup(&registry).unwrap().access_hash, 4);
        assert!(foreign.lookup(&registry).is_none());
    }

    #[test]
    fn reads_video_document_identity_without_using_access_hash_as_identity() {
        let mut media = TLWriter::new();
        media.ctor(types::C_MEDIA_DOCUMENT);
        media.int(1);
        media.ctor(0x8723_2BC7);
        media.long(987_654_321);
        media.long(i64::MAX);
        media.uint(1_700_000_000);
        media.string("video/mp4");
        media.int(12_345_678);
        media.ctor(0x0EF0_2CE6);
        media.uint(3);
        media.int(91);
        media.int(1080);
        media.int(1920);

        let bytes = media.build();
        assert_eq!(
            document_identity(&bytes),
            Some((987_654_321, i64::MAX as u64, 1_700_000_000))
        );
        assert_eq!(video_attribute(&bytes), Some((91, 1080, 1920)));
    }

    #[test]
    fn reads_channel_avatar_and_document_thumbnail_locations() {
        let mut channel = TLWriter::new();
        channel.ctor(0x450B_7115);
        channel.uint(0x2040);
        channel.uint(77);
        channel.ulong(123_456);
        channel.string("Demo Group");
        channel.string("demo_channel");
        channel.ctor(0x6153_276A);
        channel.ctor(0x53D6_9076);
        channel.int(2);
        channel.long(42);
        channel.int(7);
        channel.long(99);
        channel.ctor(0x53D6_9076);
        channel.int(2);
        channel.long(43);
        channel.int(8);
        channel.long(100);
        let parsed = parse_dialog_chat(&channel.build(), 0, true).unwrap();
        assert_eq!(parsed.title, "Demo Group");
        assert_eq!(parsed.username, "demo_channel");
        assert_eq!(parsed.avatar.as_ref().unwrap().volume_id, 42);

        let mut document = TLWriter::new();
        document.ctor(types::C_MEDIA_DOCUMENT);
        document.int(1);
        document.ctor(0x8723_2BC7);
        document.long(9);
        document.long(10);
        document.uint(11);
        document.string("video/mp4");
        document.int(1000);
        document.ctor(0x77BF_B61B);
        document.string("m");
        document.ctor(0x53D6_9076);
        document.int(2);
        document.long(55);
        document.int(66);
        document.long(77);
        document.int(320);
        document.int(180);
        document.uint(2048);
        let thumbnail = document_thumbnail(&document.build()).unwrap();
        assert_eq!(thumbnail.volume_id, 55);
        assert_eq!(thumbnail.local_id, 66);
        assert_eq!(thumbnail.size, 2048);
    }

    #[test]
    fn photo_slots_limit_concurrent_fetches() {
        let slots: Vec<PhotoSlot> = (0..PHOTO_LIMIT)
            .map(|_| PhotoSlot::acquire().unwrap())
            .collect();
        let (sender, receiver) = std::sync::mpsc::channel();
        let waiter = std::thread::spawn(move || {
            let _slot = PhotoSlot::acquire().unwrap();
            sender.send(()).unwrap();
        });
        assert!(receiver.recv_timeout(Duration::from_millis(200)).is_err());
        drop(slots);
        receiver.recv_timeout(Duration::from_secs(2)).unwrap();
        waiter.join().unwrap();
    }

    #[test]
    fn history_request_keeps_the_verified_get_history_layout() {
        let raw = history_request("channel_42", 7, 100, 500).unwrap();
        let mut reader = TLReader::new(&raw);
        assert_eq!(reader.ctor().unwrap(), schema::find_ctor("messages.getHistory").unwrap());
        assert_eq!(reader.ctor().unwrap(), 0x20AD_AEF8);
        assert_eq!(reader.uint().unwrap(), 42);
        assert_eq!(reader.ulong().unwrap(), 7);
        assert_eq!(reader.int().unwrap(), 100);
        assert_eq!(reader.int().unwrap(), 0);
        assert_eq!(reader.int().unwrap(), 0);
        assert_eq!(reader.int().unwrap(), HISTORY_LIMIT);
        assert_eq!(reader.int().unwrap(), 0);
        assert_eq!(reader.int().unwrap(), 0);
        assert_eq!(reader.int().unwrap(), 0);
        assert_eq!(reader.remaining(), 0);
    }

    #[test]
    fn search_requests_probe_three_candidate_layouts() {
        let search = schema::find_ctor("messages.search").unwrap();
        for (layout, flags, tail) in [
            (b'A', false, vec![0, SEARCH_LIMIT]),
            (b'C', true, vec![0, SEARCH_LIMIT]),
            (b'B', true, vec![SEARCH_LIMIT, 0, 0]),
        ] {
            let filter = SEARCH_FILTERS[0].1;
            let raw = search_request("user_5", 9, 77, layout, filter).unwrap();
            let mut reader = TLReader::new(&raw);
            assert_eq!(reader.ctor().unwrap(), search);
            if flags {
                assert_eq!(reader.int().unwrap(), 0);
            }
            assert_eq!(reader.ctor().unwrap(), 0x7B8E_7DE6);
            assert_eq!(reader.uint().unwrap(), 5);
            assert_eq!(reader.ulong().unwrap(), 9);
            assert_eq!(reader.string().unwrap(), "");
            assert_eq!(reader.ctor().unwrap(), filter);
            assert_eq!(reader.int().unwrap(), 0);
            assert_eq!(reader.int().unwrap(), 0);
            assert_eq!(reader.int().unwrap(), 77);
            assert_eq!(reader.int().unwrap(), 0);
            for value in tail {
                assert_eq!(reader.int().unwrap(), value);
            }
            assert_eq!(reader.remaining(), 0);
        }
        assert!(search_request("channel_1", 0, 0, b'Z', 0).is_err());
        // The schema's document entry is not the official constructor; the
        // probe must start from the official value and verify it on the wire.
        assert_ne!(SEARCH_FILTERS[0].1, schema::find_ctor("inputMessagesFilterDocument").unwrap());
    }

    fn document_page(count: u32, ids: &[u32]) -> Vec<u8> {
        let mut page = TLWriter::new();
        page.ctor(types::C_MESSAGES_SLICE).int(count as i32).ctor(types::C_VECTOR).uint(count);
        for id in ids {
            page.ctor(0x44F9_B43D).int(0).uint(*id).ctor(types::C_PEER_CHANNEL).uint(42).uint(1_700_000_000).string("");
        }
        // Undecodable records still count on the wire but are skipped by the parser.
        for _ in ids.len()..count as usize {
            page.ctor(0x8C75_C832).int(256).int(0).int(12).int(4).ctor(types::C_PEER_CHAT).int(9).int(1_700_000_000).ctor(0xA663_8B9A);
        }
        page.ctor(types::C_VECTOR).int(0);
        page.ctor(types::C_VECTOR).int(0);
        page.build()
    }

    #[test]
    fn search_pages_must_be_complete_and_descending() {
        assert_eq!(search_response_valid(&document_page(3, &[30, 20, 10])), Ok(true));
        assert_eq!(search_response_valid(&document_page(3, &[30, 20])), Err("INCOMPLETE_PAGE".into()));
        assert_eq!(search_response_valid(&document_page(3, &[30, 30, 10])), Err("SEARCH_ORDER".into()));
        assert_eq!(search_response_valid(&document_page(3, &[20, 30, 10])), Err("SEARCH_ORDER".into()));
        assert_eq!(search_response_valid(&document_page(0, &[])), Ok(false));
    }

    #[test]
    fn socket_failures_are_network_errors_regardless_of_letter_case() {
        assert_eq!(map_rpc_error("x: Connection reset by peer (os error 104)".into()), "NETWORK_OR_PROTOCOL");
        assert_eq!(map_rpc_error("x: Broken pipe (os error 32)".into()), "NETWORK_OR_PROTOCOL");
        assert_eq!(map_rpc_error("x: I/O operation timed out (os error 116)".into()), "NETWORK_OR_PROTOCOL");
        assert_eq!(map_rpc_error("command failed: RPC error 400: PEER_ID_INVALID".into()), "PEER_ID_INVALID");
        assert_eq!(map_rpc_error("command failed: RPC error 406: PHONE_NUMBER_INVALID".into()), "PHONE_NUMBER_INVALID");
        assert_eq!(map_rpc_error("command failed: RPC error 400: filter constructor is not supported".into()), "RPC_400_filter_constructor_is_not_suppor");
        assert!(!stale_link_error("AUTH_FAILED"));
        assert!(!stale_link_error("RPC_400_BAD_REQUEST"));
        assert!(stale_link_error("NETWORK_OR_PROTOCOL"));
    }

    #[test]
    fn dialog_list_parser_accepts_newer_channel_layouts_and_count_drift() {
        fn dialog(channel: u32) -> Vec<u8> {
            let mut writer = TLWriter::new();
            writer.ctor(types::C_DIALOG).int(0).ctor(types::C_PEER_CHANNEL).uint(channel)
                .int(100).int(1).int(1).int(0).int(0);
            writer.build()
        }
        let mut raw = TLWriter::new();
        raw.ctor(types::C_MESSAGES_DIALOGS);
        raw.ctor(types::C_VECTOR).uint(2);
        raw.buf.extend_from_slice(&dialog(7));
        raw.buf.extend_from_slice(&dialog(9));
        raw.ctor(types::C_VECTOR).uint(0);
        // The server omits one referenced chat and leads with channel#D31A961E.
        raw.ctor(types::C_VECTOR).uint(1);
        raw.ctor(types::C_CHANNEL_V2).int(0).uint(7).ulong(42).string("Chat");
        raw.ctor(types::C_VECTOR).uint(0);
        let (dialogs, entities) = types::parse_dialogs_full(&raw.build()).unwrap();
        assert_eq!(dialogs.len(), 2);
        assert_eq!(entities.len(), 1);
        assert_eq!((entities[0].ptype, entities[0].id, entities[0].access_hash), ("channel", 7, 42));
        assert_eq!(entities[0].name, "Chat");
    }
}
