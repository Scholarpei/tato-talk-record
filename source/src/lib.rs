mod authentication;

use std::collections::HashMap;
use std::fs;
use std::io::{Read, Write};
use std::net::TcpStream;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::Duration;

use grammers_crypto::DequeBuffer;
use grammers_mtproto::mtp::{Deserialization, Mtp, Plain};
use grammers_mtproto::transport::{Abridged, Obfuscated, Transport};
use grammers_tl_types::{Deserializable, Serializable};
use jni::objects::{JObject, JString};
use jni::sys::jstring;
use jni::JNIEnv;
use once_cell::sync::Lazy;
use serde::Serialize;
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
static PENDING: Lazy<Mutex<Option<PendingLogin>>> = Lazy::new(|| Mutex::new(None));
static CLIENT: Lazy<Mutex<ClientProfile>> = Lazy::new(|| Mutex::new(ClientProfile::default()));
static DIALOGS: Lazy<Mutex<HashMap<String, CachedDialog>>> =
    Lazy::new(|| Mutex::new(HashMap::new()));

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
}

#[derive(Serialize)]
struct DialogView {
    peer_type: String,
    peer_id: u32,
    title: String,
    top_message: u32,
    unread: u32,
}

#[derive(Serialize)]
struct DialogsResponse {
    ok: bool,
    status: &'static str,
    dialogs: Vec<DialogView>,
}

#[derive(Serialize)]
struct HistoryVideo {
    account: &'static str,
    chat: String,
    chat_name: String,
    message: String,
    sent: i64,
    slot: i32,
    version: i64,
    edited: i64,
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
    scanned: u32,
    videos: Vec<HistoryVideo>,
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
    let auth_key = create_auth_key(endpoint)?;
    write_private_file(&config_dir.join("authkey.bin"), &auth_key)
}

fn create_auth_key(endpoint: &str) -> Result<[u8; 256], String> {
    let mut stream = TcpStream::connect(endpoint).map_err(|e| format!("NETWORK:{e}"))?;
    stream
        .set_read_timeout(Some(DEFAULT_TIMEOUT))
        .map_err(|e| format!("NETWORK:{e}"))?;
    stream
        .set_write_timeout(Some(DEFAULT_TIMEOUT))
        .map_err(|e| format!("NETWORK:{e}"))?;

    let mut transport = Obfuscated::new(Abridged::new());
    let mut plain = Plain::new();

    let (request, step1) = authentication::step1().map_err(|e| e.to_string())?;
    let response = exchange(&mut stream, &mut transport, &mut plain, &request.to_bytes())?;
    let response = grammers_tl_types::enums::ResPq::from_bytes(&response)
        .map_err(|e| format!("RES_PQ:{e:?}"))?;

    let (request, step2) = authentication::step2(step1, response).map_err(|e| e.to_string())?;
    let response = exchange(&mut stream, &mut transport, &mut plain, &request.to_bytes())?;
    let response = grammers_tl_types::enums::ServerDhParams::from_bytes(&response)
        .map_err(|e| format!("DH_PARAMS:{e:?}"))?;

    let (request, step3) = authentication::step3(step2, response).map_err(|e| e.to_string())?;
    let response = exchange(&mut stream, &mut transport, &mut plain, &request.to_bytes())?;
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
) -> Result<Vec<u8>, String> {
    let mut outgoing = DequeBuffer::with_capacity(body.len() + 128, 0);
    mtp.push(&mut outgoing, body);
    mtp.finalize(&mut outgoing);
    transport.pack(&mut outgoing);
    stream
        .write_all(outgoing.as_ref())
        .map_err(|e| format!("NETWORK:{e}"))?;

    let mut incoming = Vec::new();
    loop {
        let mut chunk = [0u8; 4096];
        let read = stream
            .read(&mut chunk)
            .map_err(|e| format!("NETWORK:{e}"))?;
        if read == 0 {
            return Err("NETWORK:connection closed".into());
        }
        incoming.extend_from_slice(&chunk[..read]);
        match transport.unpack(&mut incoming) {
            Ok(offset) => {
                let payload = &mut incoming[offset.data_range];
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
            Err(grammers_mtproto::transport::Error::MissingBytes) => continue,
            Err(e) => return Err(format!("TRANSPORT:{e:?}")),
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
    let mut cache = DIALOGS.lock().unwrap_or_else(|e| e.into_inner());
    cache.clear();
    let mut views = Vec::with_capacity(items.len());
    for item in items {
        let entity = entities
            .iter()
            .find(|entry| entry.ptype == item.ptype && entry.id == item.peer_id);
        let title = entity
            .map(|entry| entry.name.trim())
            .filter(|name| !name.is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| format!("{} {}", item.ptype, item.peer_id));
        let access_hash = entity.map(|entry| entry.access_hash).unwrap_or(0);
        cache.insert(
            format!("{}:{}", item.ptype, item.peer_id),
            CachedDialog {
                title: title.clone(),
                access_hash,
            },
        );
        views.push(DialogView {
            peer_type: item.ptype.to_string(),
            peer_id: item.peer_id,
            title,
            top_message: item.top_message,
            unread: item.unread,
        });
    }
    Ok(views)
}

pub fn fetch_history(
    config_dir: &Path,
    endpoint: &str,
    peer_type: &str,
    peer_id: u32,
    offset_id: u32,
    limit: i32,
) -> String {
    let _guard = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
    match fetch_history_inner(config_dir, endpoint, peer_type, peer_id, offset_id, limit) {
        Ok(result) => serde_json::to_string(&result).expect("serialize history"),
        Err(error) => CommandResult::text(error),
    }
}

fn fetch_history_inner(
    config_dir: &Path,
    endpoint: &str,
    peer_type: &str,
    peer_id: u32,
    offset_id: u32,
    limit: i32,
) -> Result<HistoryResponse, String> {
    if !matches!(peer_type, "user" | "chat" | "channel") || peer_id == 0 {
        return Err("PEER_INVALID".into());
    }
    let key = format!("{peer_type}:{peer_id}");
    let dialog = DIALOGS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .get(&key)
        .cloned()
        .ok_or_else(|| "DIALOG_NOT_LOADED".to_string())?;
    let peer = format!("{peer_type}_{peer_id}");
    let mut connection = connect(config_dir, endpoint)?;
    let mut request = TLWriter::new();
    request.ctor(schema::find_ctor("messages.getHistory").ok_or("HISTORY_UNAVAILABLE")?);
    commands::write_input_peer(&mut request, &peer, dialog.access_hash)?;
    request.int(offset_id as i32);
    request.int(0);
    request.int(0);
    request.int(limit.clamp(1, 200));
    request.int(0);
    request.int(0);
    request.int(0);
    let client = current_client();
    let response = invoke_tato(&mut connection, request.build(), &client)?;
    let messages = types::parse_messages_container(&response)?;
    let mut videos = Vec::new();
    let mut next_offset = u32::MAX;
    for message in &messages {
        next_offset = next_offset.min(message.real_id);
        if message.media_ctor != types::C_MEDIA_DOCUMENT {
            continue;
        }
        let Some(media) = types::find_message_media(&response, message.real_id)? else {
            continue;
        };
        let Some((mime, size, file_name)) = types::document_meta(&media) else {
            continue;
        };
        let Some((document_id, document_date)) = document_identity(&media) else {
            continue;
        };
        let video = video_attribute(&media);
        if !mime.starts_with("video/") && video.is_none() {
            continue;
        }
        let sent = i64::from(message.date_unix) * 1000;
        let (duration, width, height) = video.map_or((0, 0, 0), |(duration, width, height)| {
            (i64::from(duration) * 1000, width, height)
        });
        videos.push(HistoryVideo {
            account: "tato",
            chat: peer.clone(),
            chat_name: dialog.title.clone(),
            message: message.real_id.to_string(),
            sent,
            slot: 0,
            version: i64::from(document_date),
            edited: sent,
            caption: message.text.clone(),
            file_name: file_name.unwrap_or_default(),
            sender: message.from_id.to_string(),
            width,
            height,
            duration,
            size: size.max(0),
            media_id: format!("tato-doc-{document_id}"),
            thumb_id: format!("tato-doc-{document_id}"),
        });
    }
    Ok(HistoryResponse {
        ok: true,
        status: "history",
        next_offset: if messages.is_empty() { 0 } else { next_offset },
        scanned: messages.len() as u32,
        videos,
    })
}

fn current_client() -> ClientProfile {
    CLIENT.lock().unwrap_or_else(|e| e.into_inner()).clone()
}

fn document_identity(media: &[u8]) -> Option<(u64, u32)> {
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
    reader.ulong().ok()?;
    let date = reader.uint().ok()?;
    Some((id, date))
}

fn video_attribute(media: &[u8]) -> Option<(i32, i32, i32)> {
    let marker = 0x0EF0_2CE6u32.to_le_bytes();
    let mut position = 0usize;
    while position + 20 <= media.len() {
        if media[position..position + 4] == marker {
            let mut reader = TLReader::new(&media[position + 4..]);
            reader.uint().ok()?;
            let duration = reader.int().ok()?.max(0);
            let width = reader.int().ok()?.max(0);
            let height = reader.int().ok()?.max(0);
            if width > 0 && height > 0 {
                return Some((duration, width, height));
            }
        }
        position += 4;
    }
    None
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
    std::env::set_var("TATOTALK_HOME", config_dir);
    PotatoConnection::new_at(None, DEFAULT_TIMEOUT.as_secs(), Some(endpoint)).map_err(map_rpc_error)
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
    if message.contains("timed out") || message.contains("connection") {
        "NETWORK_OR_PROTOCOL".into()
    } else {
        "LOGIN_FAILED".into()
    }
}

fn write_private_file(path: &Path, bytes: &[u8]) -> Result<(), String> {
    let temporary = path.with_extension("bin.tmp");
    let mut options = fs::OpenOptions::new();
    options.create(true).truncate(true).write(true);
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
    file.sync_all().map_err(|e| format!("CONFIG_IO:{e}"))?;
    fs::rename(&temporary, path).or_else(|first| {
        if path.exists() {
            fs::remove_file(path).map_err(|e| format!("CONFIG_IO:{e}"))?;
            fs::rename(&temporary, path).map_err(|e| format!("CONFIG_IO:{e}"))
        } else {
            Err(format!("CONFIG_IO:{first}"))
        }
    })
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
    peer_type: jstring,
    peer_id: i64,
    offset_id: i64,
    limit: i32,
) -> jstring {
    let result = (|| {
        let config_dir = jni_string(&mut env, config_dir)?;
        let endpoint = jni_string(&mut env, endpoint)?;
        let peer_type = jni_string(&mut env, peer_type)?;
        let peer_id = u32::try_from(peer_id).map_err(|_| "PEER_INVALID".to_string())?;
        let offset_id = u32::try_from(offset_id).map_err(|_| "OFFSET_INVALID".to_string())?;
        Ok::<_, String>(fetch_history(
            Path::new(&config_dir),
            &endpoint,
            &peer_type,
            peer_id,
            offset_id,
            limit,
        ))
    })()
    .unwrap_or_else(CommandResult::text);
    jni_return(&mut env, result)
}

#[cfg(test)]
mod tests {
    use super::*;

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
            Some((987_654_321, 1_700_000_000))
        );
        assert_eq!(video_attribute(&bytes), Some((91, 1080, 1920)));
    }
}
