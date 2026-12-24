//! Local single-connection RPC reuse for the daemon (127.0.0.1, random port + random token).
//!
//! Problems this solves:
//! - Several processes opening new MTProto connections with the same `authkey.bin` often get kicked by the server,
//!   and every cold start repeats endpoint discovery and the handshake (3-5 seconds).
//! - On startup `daemon` listens on `127.0.0.1:0` and writes `<data_dir>/daemon-rpc.json`;
//!   short commands prefer local RPC and reuse the daemon's long-lived connection (<100ms, no kicks),
//!   and fall back to a direct connection automatically when `daemon` is unreachable.

use std::fs;
use std::io::{BufRead, BufReader, Write};
use std::net::{TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::mpsc::{self, Receiver, Sender};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};

pub struct PendingRpc {
    pub req: Value,
    pub reply: Sender<Value>,
}

fn rpc_info_path() -> Option<PathBuf> {
    let mut p = crate::config::data_dir()?;
    fs::create_dir_all(&p).ok();
    p.push("daemon-rpc.json");
    Some(p)
}

fn gen_token() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let pid = std::process::id() as u128;
    let mixed = nanos ^ (pid << 48) ^ 0x5A3C_91E7_4B2D_F081u128;
    format!("{:032x}", mixed)
}

/// Start the local 127.0.0.1 RPC listener thread inside the daemon and return the request-queue receiver.
pub fn start_server() -> Option<Receiver<PendingRpc>> {
    let listener = TcpListener::bind("127.0.0.1:0").ok()?;
    let port = listener.local_addr().ok()?.port();
    let token = gen_token();
    if let Some(p) = rpc_info_path() {
        let info = json!({
            "port": port,
            "token": token,
            "pid": std::process::id(),
        });
        let tmp = p.with_extension("json.tmp");
        if fs::write(&tmp, info.to_string()).is_ok() && fs::rename(&tmp, &p).is_err() {
            let _ = fs::remove_file(&tmp);
        }
    }
    let (tx, rx) = mpsc::channel::<PendingRpc>();
    std::thread::spawn(move || {
        for incoming in listener.incoming().flatten() {
            let tx_c = tx.clone();
            let tok = token.clone();
            std::thread::spawn(move || handle_conn(incoming, &tok, tx_c));
        }
    });
    Some(rx)
}

fn handle_conn(mut stream: TcpStream, expected_token: &str, tx: Sender<PendingRpc>) {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(30)));
    let mut line = String::new();
    {
        let mut reader = BufReader::new(&stream);
        if reader.read_line(&mut line).is_err() {
            return;
        }
    }
    let req: Value = match serde_json::from_str(line.trim()) {
        Ok(v) => v,
        Err(_) => {
            let _ = writeln!(stream, "{}", json!({"ok": false, "error": "invalid json"}));
            return;
        }
    };
    if req.get("token").and_then(|v| v.as_str()) != Some(expected_token) {
        let _ = writeln!(stream, "{}", json!({"ok": false, "error": "unauthorized"}));
        return;
    }
    if req.get("op").and_then(|v| v.as_str()) == Some("ping") {
        let _ = writeln!(stream, "{}", json!({"ok": true, "pid": std::process::id()}));
        return;
    }
    let (rtx, rrx) = mpsc::channel::<Value>();
    if tx.send(PendingRpc { req, reply: rtx }).is_err() {
        let _ = writeln!(stream, "{}", json!({"ok": false, "error": "daemon closed"}));
        return;
    }
    let resp = rrx
        .recv_timeout(Duration::from_secs(30))
        .unwrap_or_else(|_| json!({"ok": false, "error": "daemon rpc timeout"}));
    let _ = writeln!(stream, "{}", resp);
}

fn call_daemon(mut payload: Value) -> Result<Value, String> {
    let p = rpc_info_path().ok_or("data_dir unavailable")?;
    let raw = fs::read_to_string(&p).map_err(|_| "daemon-rpc.json absent")?;
    let info: Value = serde_json::from_str(&raw).map_err(|_| "bad daemon-rpc.json")?;
    let port = info.get("port").and_then(|v| v.as_u64()).ok_or("no port")? as u16;
    let token = info
        .get("token")
        .and_then(|v| v.as_str())
        .ok_or("no token")?
        .to_string();
    if let Some(obj) = payload.as_object_mut() {
        obj.insert("token".to_string(), Value::String(token));
    }
    let addr = format!("127.0.0.1:{}", port);
    let mut stream = TcpStream::connect_timeout(
        &addr.parse().map_err(|_| "bad addr")?,
        Duration::from_millis(300),
    )
    .map_err(|e| format!("daemon rpc connect: {}", e))?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(30)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));
    writeln!(stream, "{}", payload).map_err(|e| format!("rpc write: {}", e))?;
    let _ = stream.flush();
    let mut resp_line = String::new();
    let mut reader = BufReader::new(&stream);
    reader
        .read_line(&mut resp_line)
        .map_err(|e| format!("rpc read: {}", e))?;
    let resp: Value = serde_json::from_str(resp_line.trim()).map_err(|e| format!("rpc parse: {}", e))?;
    if resp.get("ok").and_then(|v| v.as_bool()) == Some(true) {
        Ok(resp)
    } else {
        Err(resp
            .get("error")
            .and_then(|v| v.as_str())
            .unwrap_or("daemon rpc failed")
            .to_string())
    }
}

pub fn try_send(peer: &str, text: &str, reply_to: Option<i32>) -> Result<Value, String> {
    call_daemon(json!({
        "op": "send",
        "peer": peer,
        "text": text,
        "reply_to": reply_to,
    }))
}

pub fn try_edit(peer: &str, msg_id: i32, text: &str) -> Result<Value, String> {
    call_daemon(json!({
        "op": "edit",
        "peer": peer,
        "msg_id": msg_id,
        "text": text,
    }))
}

pub fn try_history(
    peer: &str,
    limit: i32,
    offset_id: i32,
    from_id: Option<u32>,
    since: Option<u32>,
    until: Option<u32>,
) -> Result<String, String> {
    let resp = call_daemon(json!({
        "op": "history",
        "peer": peer,
        "limit": limit,
        "offset_id": offset_id,
        "from_id": from_id,
        "since": since,
        "until": until,
    }))?;
    resp.get("json")
        .and_then(|v| v.as_str())
        .map(|s| s.to_string())
        .ok_or_else(|| "missing history json".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn token_is_32_hex_chars() {
        let t = gen_token();
        assert_eq!(t.len(), 32);
        assert!(t.chars().all(|c| c.is_ascii_hexdigit()));
    }
}
