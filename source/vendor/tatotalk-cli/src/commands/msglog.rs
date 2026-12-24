use std::fs;

use crate::types;

#[allow(unused_imports)]
use super::*;

// ---------------------------------------------------------------------------
// Local message log (storage for anti-revoke / edit comparison)
// ---------------------------------------------------------------------------
// Boundary: a server revoke is a real delete, and the server keeps no edit
// history. The only source is the local cache.
// Log = <data_dir>/msglog/<peer>.jsonl, one message per line (append-only).

pub fn msglog_dir() -> Option<std::path::PathBuf> {
    crate::config::data_dir().map(|p| p.join("msglog"))
}

/// Per-file msglog rotation threshold (32MB) and generations kept (3 archives per chat).
pub(super) const MSGLOG_MAX_BYTES: u64 = 32 * 1024 * 1024;
const MSGLOG_KEEP_ARCHIVES: usize = 3;

pub(super) fn msglog_should_rotate(len: u64) -> bool {
    len > MSGLOG_MAX_BYTES
}

/// Rename an oversized msglog to msglog/archive/<peer>.<millis>.jsonl and keep the latest 3.
/// If rename fails (another process is reading it, or a sharing conflict), skip and retry next round. Never delete the original.
pub(super) fn rotate_msglog(dir: &std::path::Path, path: &std::path::Path) {
    let archive = dir.join("archive");
    if fs::create_dir_all(&archive).is_err() {
        return;
    }
    let stem = path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("peer")
        .to_string();
    let ms = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);
    let target = archive.join(format!("{}.{}.jsonl", stem, ms));
    if fs::rename(path, &target).is_err() {
        return;
    }
    let prefix = format!("{}.", stem);
    let mut olds: Vec<std::path::PathBuf> = fs::read_dir(&archive)
        .map(|rd| {
            rd.flatten()
                .map(|e| e.path())
                .filter(|p| {
                    p.file_name()
                        .and_then(|n| n.to_str())
                        .map(|n| n.starts_with(&prefix))
                        .unwrap_or(false)
                })
                .collect()
        })
        .unwrap_or_default();
    olds.sort();
    while olds.len() > MSGLOG_KEEP_ARCHIVES {
        let old = olds.remove(0);
        let _ = fs::remove_file(old);
    }
}

/// Append one message to the chat log (JSONL) in the given directory.
pub fn log_message_to(dir: &std::path::Path, peer_spec: &str, m: &types::MessageItem) -> Result<(), String> {
    fs::create_dir_all(dir).map_err(|e| format!("failed to create log directory: {}", e))?;
    let path = dir.join(format!("{}.jsonl", peer_spec));
    let line = format!(
        "{{\"real_id\":{},\"date\":{},\"from_id\":{},\"fwd_from\":{},\"reply_to\":{},\"text\":\"{}\",\"media\":\"{}\"}}\n",
        m.real_id,
        m.date_unix,
        m.from_id,
        m.fwd_from,
        m.reply_to.map(|v| v.to_string()).unwrap_or_else(|| "null".to_string()),
        json_escape(&m.text),
        json_escape(&m.media)
    );
    if let Ok(md) = fs::metadata(&path) {
        if msglog_should_rotate(md.len()) {
            rotate_msglog(dir, &path);
        }
    }
    use std::io::Write as _;
    let mut f = fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(&path)
        .map_err(|e| format!("failed to open log {}: {}", path.display(), e))?;
    f.write_all(line.as_bytes()).map_err(|e| format!("failed to write log: {}", e))?;
    Ok(())
}

/// Convenience wrapper: write into the default log directory.
pub fn log_message(peer_spec: &str, m: &types::MessageItem) -> Result<(), String> {
    let dir = msglog_dir().ok_or_else(|| "cannot locate data directory (set TATOTALK_HOME)".to_string())?;
    log_message_to(&dir, peer_spec, m)
}

/// Local log entry (one real_id may span multiple lines = versions; `versions` is the count).
#[derive(Debug, Clone)]
pub struct LogEntry {
    pub real_id: u32,
    pub date: u32,
    pub from_id: u32,
    pub text: String,
    pub versions: usize,
}

/// Read a string field from one JSONL line in fixed field order (with unescape).
fn json_line_str<'a>(line: &'a str, key: &str) -> Option<&'a str> {
    let pat = format!("\"{}\":\"", key);
    let start = line.find(&pat)? + pat.len();
    let rest = &line[start..];
    let mut esc = false;
    for (i, c) in rest.char_indices() {
        if esc {
            esc = false;
            continue;
        }
        match c {
            '\\' => esc = true,
            '"' => return Some(&rest[..i]),
            _ => {}
        }
    }
    None
}

fn json_line_num(line: &str, key: &str) -> Option<u32> {
    let pat = format!("\"{}\":", key);
    let start = line.find(&pat)? + pat.len();
    let rest = &line[start..];
    let end = rest.find(|c: char| !c.is_ascii_digit()).unwrap_or(rest.len());
    rest[..end].parse().ok()
}

/// Unescape the common sequences produced by json_escape (newline, CR, tab, quote, backslash).
/// Cast byte values to char so the source contains no backslash escapes (those corrupted the file twice).
pub(super) fn json_unescape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut chars = s.chars();
    while let Some(c) = chars.next() {
        if c != '\\' {
            out.push(c);
            continue;
        }
        match chars.next() {
            Some('n') => out.push(0x0a as char), // newline
            Some('r') => out.push(0x0d as char), // carriage return
            Some('t') => out.push(0x09 as char), // tab
            Some('"') => out.push('"'),
            Some(other) if other == 0x5c as char => out.push(0x5c as char),
            Some(other) => {
                out.push(0x5c as char);
                out.push(other);
            }
            None => out.push(0x5c as char),
        }
    }
    out
}

/// Read a chat's local log, aggregated by real_id (later lines win; `versions` counts them).
pub fn read_peer_log(spec: &str) -> Result<std::collections::HashMap<u32, LogEntry>, String> {
    let dir = msglog_dir().ok_or_else(|| "cannot locate data directory (set TATOTALK_HOME)".to_string())?;
    read_peer_log_from(&dir, spec)
}

pub fn read_peer_log_from(
    dir: &std::path::Path,
    spec: &str,
) -> Result<std::collections::HashMap<u32, LogEntry>, String> {
    let path = dir.join(format!("{}.jsonl", spec));
    let mut out: std::collections::HashMap<u32, LogEntry> = std::collections::HashMap::new();
    let content = match fs::read_to_string(&path) {
        Ok(c) => c,
        Err(_) => return Ok(out), // no log = empty map, not an error
    };
    for line in content.lines() {
        if line.trim().is_empty() {
            continue;
        }
        let real_id = match json_line_num(line, "real_id") {
            Some(v) => v,
            None => continue,
        };
        let text = json_line_str(line, "text").unwrap_or_default().to_string();
        let entry = out.entry(real_id).or_insert_with(|| LogEntry {
            real_id,
            date: json_line_num(line, "date").unwrap_or(0),
            from_id: json_line_num(line, "from_id").unwrap_or(0),
            text: json_unescape(&text),
            versions: 0,
        });
        // later lines are newer versions
        entry.text = json_unescape(&text);
        entry.date = json_line_num(line, "date").unwrap_or(entry.date);
        entry.versions += 1;
    }
    Ok(out)
}

