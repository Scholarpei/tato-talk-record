mod authentication;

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
use tatotalk_cli::tl::{TLReader, TLWriter};
use tatotalk_cli::transport::PotatoConnection;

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
    match send_email_code_inner(config_dir, endpoint, email, client) {
        Ok((result, pending)) => {
            *PENDING.lock().unwrap_or_else(|e| e.into_inner()) = Some(pending);
            serde_json::to_string(&result).expect("serialize command result")
        }
        Err(error) => CommandResult::text(error),
    }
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
}
