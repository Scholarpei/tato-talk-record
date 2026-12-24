use std::time::{SystemTime, UNIX_EPOCH};

use crate::schema;
use crate::tl::TLWriter;
use crate::transport::PotatoConnection;
use crate::types;

#[allow(unused_imports)]
use super::*;

// ---------------------------------------------------------------------------
// 4. send
// ---------------------------------------------------------------------------
/// Strip trailing newlines and whitespace from a message.
/// `--text-file` / `--stdin` often keep a trailing `\n` (editors, echo, and heredocs all do).
/// Sending it as-is adds a blank line in the client. Interior newlines stay; only the tail is trimmed.
pub fn trim_msg_trailing(s: &str) -> &str {
    s.trim_end()
}

pub fn send_message_inner(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    text: &str,
    reply_to: Option<i32>,
) -> Result<(String, Option<u32>, String), String> {
    let text = trim_msg_trailing(text);
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;
    let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
    let random_id = (now as i64) & 0x7FFFFFFFFFFFFFFF;

    let mut flags = 0i32;
    if reply_to.is_some() {
        flags |= 1 << 0;
    }

    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.sendMessage").unwrap());
    w.int(flags);
    write_input_peer(&mut w, &spec, access_hash)?;
    if let Some(rid) = reply_to {
        w.int(rid);
    }
    w.string(text);
    w.long(random_id);

    let before_id = fetch_latest_real_id(conn, &spec, access_hash).unwrap_or(0);
    let raw = conn.invoke(&w.build())?;
    let mut verdict = types::judge_response(&raw, "send message")?;

    let needs_confirm = verdict.contains("needs read-back");
    let text_trim = text.trim().to_string();
    let tries = if needs_confirm { 6 } else { 2 };
    let mut new_real_id: Option<u32> = None;
    for attempt in 0..tries {
        if attempt > 0 {
            std::thread::sleep(std::time::Duration::from_millis(350 * (attempt + 1) as u64));
        }
        if let Some((new_id, new_text)) = fetch_latest_message(conn, &spec, access_hash) {
            if new_id > before_id && new_text.trim() == text_trim {
                new_real_id = Some(new_id);
                if needs_confirm {
                    verdict = "updates(read-back confirmed, stored)".to_string();
                }
                break;
            }
        }
    }
    if needs_confirm && new_real_id.is_none() {
        return Err(format!(
            "send unconfirmed: server returned updates with no new-message update; {} rereads found no new message with id>{} and text {:?}",
            tries,
            before_id,
            text_trim.chars().take(30).collect::<String>()
        ));
    }
    Ok((spec, new_real_id, verdict))
}

pub fn cmd_send(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    text: &str,
    reply_to: Option<i32>,
    as_json: bool,
) -> Result<(), String> {
    let (spec, new_real_id, verdict) = send_message_inner(conn, peer_arg, text, reply_to)?;
    let real_id_json = new_real_id.map(|v| v.to_string()).unwrap_or_else(|| "null".to_string());
    if as_json {
        println!(
            "{{\"status\":\"sent\",\"target\":\"{}\",\"real_id\":{},\"reply_to\":{},\"response\":\"{}\"}}",
            spec,
            real_id_json,
            reply_to.map(|v| v.to_string()).unwrap_or_else(|| "null".to_string()),
            verdict
        );
    } else {
        let rt = reply_to.map(|v| format!(" (reply #{})", v)).unwrap_or_default();
        let rid = new_real_id.map(|v| format!(", real_id {}", v)).unwrap_or_default();
        println!("message sent to {}{} ({}{})", spec, rt, verdict, rid);
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// 5. edit
// ---------------------------------------------------------------------------
pub fn edit_message_inner(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    msg_id: i32,
    new_text: &str,
) -> Result<(String, String), String> {
    let new_text = trim_msg_trailing(new_text);
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;

    // 2026-11-18: the reread window was a fixed 50 messages, so editing or deleting
    // anything older than that always missed and reported "edit unconfirmed /
    // reread confirmation unavailable". Reread is now exact by message id (offset_id=id+1).

    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.editMessage").unwrap());
    w.int(0x800); // flags: bit 11 includes the message text
    write_input_peer(&mut w, &spec, access_hash)?;
    w.int(msg_id);
    w.string(new_text);

    let raw = conn.invoke(&w.build())?;
    let mut verdict = types::judge_response(&raw, "edit message")?;

    // edit used to report success from the response alone, the same false-success
    // class as delete. It now rereads and checks that the text is actually the
    // new content. The reread retries, because a read immediately after the write
    // can still see the old value.
    let mut edit_confirmed = false;
    let mut last_actual: Option<String> = None;
    let mut saw_msg = false;
    for attempt in 0..4 {
        if attempt > 0 {
            std::thread::sleep(std::time::Duration::from_millis(400 * attempt as u64));
        }
        match fetch_message_text(conn, &spec, access_hash, msg_id) {
            Some(Some(actual)) => {
                saw_msg = true;
                if actual.trim() == new_text.trim() {
                    edit_confirmed = true;
                    break;
                }
                last_actual = Some(actual);
            }
            Some(None) => continue,
            None => break,
        }
    }

    if edit_confirmed {
        verdict = format!("{} (confirmed by reread)", verdict);
    } else if saw_msg {
        return Err(format!(
            "edit did not apply: server returned {}, but the reread text is still {:?} (expected {:?})",
            verdict,
            last_actual.unwrap_or_default().chars().take(60).collect::<String>(),
            new_text.chars().take(60).collect::<String>()
        ));
    } else {
        return Err(format!(
            "edit unconfirmed: server returned {}, but reread could not find message #{}",
            verdict, msg_id
        ));
    }
    Ok((spec, verdict))
}

pub fn cmd_edit(conn: &mut PotatoConnection, peer_arg: &str, msg_id: i32, new_text: &str, as_json: bool) -> Result<(), String> {
    let (spec, verdict) = edit_message_inner(conn, peer_arg, msg_id, new_text)?;
    if as_json {
        println!(
            "{{\"status\":\"edited\",\"target\":\"{}\",\"msg_id\":{},\"response\":\"{}\"}}",
            spec, msg_id, verdict
        );
    } else {
        println!("message {} edited ({}).", msg_id, verdict);
    }
    Ok(())
}

/// Reread one message's body. `Some(None)` if the message is missing; `None` if the request fails.
fn fetch_message_text(
    conn: &mut PotatoConnection,
    spec: &str,
    access_hash: u64,
    msg_id: i32,
) -> Option<Option<String>> {
    // Exact reread: offset_id = msg_id+1, limit = 1 hits this one message (no window cap).
    let raw = fetch_history_at(conn, spec, access_hash, msg_id).ok()?;
    let msgs = types::parse_messages_container(&raw).ok()?;
    Some(msgs.iter().find(|m| m.real_id == msg_id as u32).map(|m| m.text.clone()))
}

// ---------------------------------------------------------------------------
// 6. delete
// ---------------------------------------------------------------------------
/// Delete one message (with reread confirmation). Returns (verified, verdict text).
/// verified=false means the reread result could not be read (the response constructor is the verdict).
fn delete_one(
    conn: &mut PotatoConnection,
    spec: &str,
    access_hash: u64,
    msg_id: i32,
) -> Result<(bool, String), String> {
    let mut w = TLWriter::new();
    if spec.starts_with("channel_") {
        let ch_id: u32 = spec[8..].parse().map_err(|e| format!("invalid channel id: {}", e))?;
        w.ctor(schema::find_ctor("channels.deleteMessages").unwrap());
        // The first argument of channels.deleteMessages#84C1FD4E is **InputChannel#AFEB712E**
        // (id:int + access_hash:long), not InputPeerChannel#20ADAEF8.
        w.ctor(0xAFEB712E);
        w.int(ch_id as i32);
        w.ulong(access_hash);
        w.ctor(types::C_VECTOR).int(1).int(msg_id);
    } else {
        w.ctor(schema::find_ctor("messages.deleteMessages").unwrap());
        w.int(1); // flags: bit 0 = 1 (revoke, so the other side deletes too)
        w.ctor(types::C_VECTOR).int(1).int(msg_id);
    }

    let raw = conn.invoke(&w.build())?;
    let verdict = types::judge_response(&raw, "revoke message")?;

    match fetch_msg_exists(conn, spec, access_hash, msg_id) {
        Some(false) => Ok((true, format!("{} (confirmed by reread)", verdict))),
        Some(true) => Err(format!(
            "revoke failed: server returned {}, but message {} is still in chat {}.",
            verdict, msg_id, spec
        )),
        None => Ok((false, format!("{} (reread confirmation unavailable)", verdict))),
    }
}

/// Set a channel or group photo (`channel_*` and ordinary group `chat_*`).
pub fn cmd_set_photo(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    file_path: &str,
    as_json: bool,
) -> Result<(), String> {
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;
    let (is_chat, gid): (bool, i32) = if let Some(rest) = spec.strip_prefix("channel_") {
        (false, rest.parse().map_err(|_| format!("invalid channel id: {}", spec))?)
    } else if let Some(rest) = spec.strip_prefix("chat_") {
        (true, rest.parse().map_err(|_| format!("invalid chat id: {}", spec))?)
    } else {
        return Err(format!("set-photo only supports groups/channels (channel_* / chat_*), current target: {}", spec));
    };

    let file_bytes = std::fs::read(file_path)
        .map_err(|e| format!("failed to read avatar file {}: {}", file_path, e))?;
    if file_bytes.is_empty() {
        return Err("avatar file is empty".to_string());
    }
    let filename = std::path::Path::new(file_path)
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("avatar.jpg")
        .to_string();

    let now_ns = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_nanos() as u64;
    let file_id = (now_ns as i64) & 0x7FFF_FFFF_FFFF_FFFF;
    let md5_hex: String = crate::crypto::md5(&file_bytes)
        .iter()
        .map(|b| format!("{:02x}", b))
        .collect();

    const PART_SIZE: usize = 32 * 1024;
    let total_parts = ((file_bytes.len() + PART_SIZE - 1) / PART_SIZE).max(1);
    for part in 0..total_parts {
        let start = part * PART_SIZE;
        let end = ((part + 1) * PART_SIZE).min(file_bytes.len());
        let mut w_up = TLWriter::new();
        w_up.ctor(schema::find_ctor("upload.saveFilePart").unwrap());
        w_up.long(file_id);
        w_up.int(part as i32);
        w_up.bytes(&file_bytes[start..end]);
        let up_raw = conn.invoke(&w_up.try_build()?)?;
        let up_ctor = if up_raw.len() >= 4 {
            u32::from_le_bytes([up_raw[0], up_raw[1], up_raw[2], up_raw[3]])
        } else {
            0
        };
        if up_ctor != types::C_BOOL_TRUE {
            return Err(format!(
                "avatar upload part {}/{} failed: 0x{:08X}",
                part + 1,
                total_parts,
                up_ctor
            ));
        }
    }

    let mut w = TLWriter::new();
    if is_chat {
        w.ctor(schema::find_ctor("messages.editChatPhoto").unwrap());
        w.int(gid);
    } else {
        w.ctor(0xF12E57C9); // channels.editPhoto
        w.ctor(0xAFEB712E).int(gid).ulong(access_hash); // InputChannel
    }
    w.ctor(0x927C55B4); // inputChatUploadedPhoto { file: InputFile }
    w.ctor(0xF52FF27F); // inputFile
    w.long(file_id);
    w.int(total_parts as i32);
    w.string(&filename);
    w.string(&md5_hex);

    let resp = conn.invoke(&w.build())?;
    let rctor = if resp.len() >= 4 {
        u32::from_le_bytes([resp[0], resp[1], resp[2], resp[3]])
    } else {
        0
    };
    if rctor == 0x2144CA19 {
        let emsg = crate::types::rpc_error_message(&resp);
        return Err(format!("failed to set photo: {}", emsg));
    }
    if as_json {
        println!(
            "{{\"status\":\"updated\",\"target\":\"{}\",\"file\":\"{}\",\"bytes\":{},\"response_ctor\":\"0x{:08X}\"}}",
            spec,
            json_escape(&filename),
            file_bytes.len(),
            rctor
        );
    } else {
        println!(
            "updated photo for {}: {} ({} bytes, response 0x{:08X})",
            spec,
            filename,
            file_bytes.len(),
            rctor
        );
    }
    Ok(())
}

/// Pin or unpin a channel/group message (channels.updatePinnedMessage#A72DED52).
pub fn cmd_pin(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    msg_id: i32,
    unpin: bool,
    silent: bool,
    as_json: bool,
) -> Result<(), String> {
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;
    let cid: i32 = spec
        .strip_prefix("channel_")
        .ok_or_else(|| format!("pin only supports groups/channels (channel_*), current target: {}", spec))?
        .parse()
        .map_err(|_| format!("invalid channel id: {}", spec))?;
    let ah = access_hash;
    let flags: u32 = if silent { 1 } else { 0 };
    let target_id: i32 = if unpin { 0 } else { msg_id };

    let mut w = TLWriter::new();
    w.ctor(0xA72DED52); // channels.updatePinnedMessage
    w.uint(flags);
    w.ctor(0xAFEB712E).int(cid).ulong(ah); // InputChannel
    w.int(target_id);

    let resp = conn.invoke(&w.build())?;
    let rctor = if resp.len() >= 4 {
        u32::from_le_bytes([resp[0], resp[1], resp[2], resp[3]])
    } else {
        0
    };
    if rctor == 0x2144CA19 {
        let emsg = crate::types::rpc_error_message(&resp);
        return Err(format!("pin failed: {}", emsg));
    }
    let action = if unpin { "unpinned" } else { "pinned" };
    if as_json {
        println!(
            "{{\"status\":\"{}\",\"target\":\"{}\",\"msg_id\":{},\"silent\":{},\"response_ctor\":\"0x{:08X}\"}}",
            action, spec, target_id, silent, rctor
        );
    } else if unpin {
        println!("unpinned: {} (response 0x{:08X})", spec, rctor);
    } else {
        println!("pinned message #{} -> {} (response 0x{:08X})", msg_id, spec, rctor);
    }
    Ok(())
}

pub fn cmd_delete(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    msg_ids: &[i32],
    as_json: bool,
) -> Result<(), String> {
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;

    let mut ok: Vec<(i32, bool, String)> = Vec::new();
    let mut fails: Vec<String> = Vec::new();
    for &id in msg_ids {
        match delete_one(conn, &spec, access_hash, id) {
            Ok((verified, verdict)) => {
                if !as_json {
                    println!("✓ #{} deleted ({})", id, verdict);
                }
                ok.push((id, verified, verdict));
            }
            Err(e) => fails.push(format!("#{}: {}", id, e)),
        }
    }

    if msg_ids.len() == 1 && fails.is_empty() {
        let (id, verified, verdict) = &ok[0];
        if as_json {
            println!(
                "{{\"status\":\"deleted\",\"verified\":{},\"target\":\"{}\",\"msg_id\":{},\"response\":\"{}\"}}",
                verified, spec, id, json_escape(verdict)
            );
        } else {
            println!("message {} deleted ({}).", id, verdict);
        }
        return Ok(());
    }

    if as_json {
        println!(
            "{{\"status\":\"deleted\",\"target\":\"{}\",\"deleted\":{},\"total\":{},\"results\":[{}],\"failed\":[{}]}}",
            spec,
            ok.len(),
            msg_ids.len(),
            ok.iter()
                .map(|(id, v, r)| format!(
                    "{{\"msg_id\":{},\"verified\":{},\"response\":\"{}\"}}",
                    id, v, json_escape(r)
                ))
                .collect::<Vec<_>>()
                .join(","),
            fails.iter().map(|s| format!("\"{}\"", json_escape(s))).collect::<Vec<_>>().join(",")
        );
    } else {
        println!(
            "done: deleted {} / {}{}",
            ok.len(),
            msg_ids.len(),
            if fails.is_empty() {
                String::new()
            } else {
                format!("; failed: {}", fails.join("; "))
            }
        );
    }
    if !fails.is_empty() {
        return Err(format!(
            "{} / {} deleted; failed: {}",
            ok.len(),
            msg_ids.len(),
            fails.join("; ")
        ));
    }
    Ok(())
}

/// Latest message real_id in the target chat (None if it cannot be read).
pub(super) fn fetch_latest_real_id(conn: &mut PotatoConnection, spec: &str, ah: u64) -> Option<u32> {
    fetch_latest_message(conn, spec, ah).map(|(id, _)| id)
}

/// Fetch the raw response bytes for one exact message.
/// getHistory offset_id: `offset_id = N` returns only messages with **real_id < N**.
/// So offset_id = msg_id + 1 and limit = 1 hits the target. If it is gone, an older
/// neighbor is returned; the caller compares real_id and treats a mismatch as missing.
pub(super) fn fetch_history_at(
    conn: &mut PotatoConnection,
    spec: &str,
    access_hash: u64,
    msg_id: i32,
) -> Result<Vec<u8>, String> {
    let offset = if msg_id >= i32::MAX { i32::MAX } else { msg_id + 1 };
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.getHistory").unwrap());
    write_input_peer(&mut w, spec, access_hash)?;
    w.int(offset);
    w.int(0); // offset_date
    w.int(0); // add_offset
    w.int(1); // limit
    w.int(0); w.int(0); w.int(0);
    conn.invoke(&w.build())
}

/// Latest message in the target chat as (real_id, display text).
pub(super) fn fetch_latest_message(
    conn: &mut PotatoConnection,
    spec: &str,
    ah: u64,
) -> Option<(u32, String)> {
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.getHistory").unwrap());
    write_input_peer(&mut w, spec, ah).ok()?;
    w.int(0); w.int(0); w.int(0); w.int(1);
    w.int(0); w.int(0); w.int(0);
    let raw = conn.invoke(&w.build()).ok()?;
    let msgs = types::parse_messages_container(&raw).ok()?;
    msgs.first().map(|m| (m.real_id, display_text(m)))
}

/// Reread the text of the latest N messages to confirm the send was stored.
#[allow(dead_code)]
pub(super) fn fetch_recent_texts(
    conn: &mut PotatoConnection,
    spec: &str,
    access_hash: u64,
    limit: i32,
) -> Option<Vec<String>> {
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.getHistory").unwrap());
    write_input_peer(&mut w, spec, access_hash).ok()?;
    w.int(0); w.int(0); w.int(0); w.int(limit);
    w.int(0); w.int(0); w.int(0);
    let raw = conn.invoke(&w.build()).ok()?;
    let msgs = types::parse_messages_container(&raw).ok()?;
    Some(msgs.into_iter().map(|m| m.text.trim().to_string()).collect())
}

/// Reread history and report whether a message is still there. None if the read fails.
pub(super) fn fetch_msg_exists(
    conn: &mut PotatoConnection,
    spec: &str,
    access_hash: u64,
    msg_id: i32,
) -> Option<bool> {
    // Exact reread (not capped at a 50-message window), so old messages can be confirmed deleted.
    let raw = fetch_history_at(conn, spec, access_hash, msg_id).ok()?;
    let msgs = types::parse_messages_container(&raw).ok()?;
    Some(msgs.iter().any(|m| m.real_id == msg_id as u32))
}


// ---------------------------------------------------------------------------
// 9. draft
// ---------------------------------------------------------------------------
pub fn cmd_draft(
    conn: &mut PotatoConnection,
    peer_arg: Option<&str>,
    text: Option<&str>,
    as_json: bool,
) -> Result<(), String> {
    // Write-draft mode: --peer + --text.
    // Measured: the server does not implement messages.saveDraft (RPC 400: NOT_IMPLEMENTED).
    // Fallback: write the system clipboard so a person can paste, check, and send in the client.
    if let Some(text) = text {
        #[cfg(windows)]
        {
            use std::io::Write as _;
            let mut child = std::process::Command::new("clip")
                .stdin(std::process::Stdio::piped())
                .spawn()
                .map_err(|e| format!("failed to start clip.exe: {}", e))?;
            let mut u16bytes: Vec<u8> = vec![0xFF, 0xFE]; // UTF-16LE BOM
            for u in text.encode_utf16() {
                u16bytes.extend_from_slice(&u.to_le_bytes());
            }
            child
                .stdin
                .take()
                .ok_or("could not get clip stdin")?
                .write_all(&u16bytes)
                .map_err(|e| format!("failed to write clipboard: {}", e))?;
            drop(child.stdin.take());
            let status = child.wait().map_err(|e| format!("failed while waiting for clip: {}", e))?;
            if !status.success() {
                return Err("clip.exe did not write the clipboard".to_string());
            }
        }
        #[cfg(not(windows))]
        {
            use std::io::Write as _;
            let cmd_candidates: &[(&str, &[&str])] = if cfg!(target_os = "macos") {
                &[("pbcopy", &[])]
            } else {
                &[
                    ("wl-copy", &[]),
                    ("xclip", &["-selection", "clipboard"]),
                    ("xsel", &["--clipboard", "--input"]),
                ]
            };
            let mut copied = false;
            for (bin, args) in cmd_candidates {
                if let Ok(mut child) = std::process::Command::new(bin)
                    .args(*args)
                    .stdin(std::process::Stdio::piped())
                    .spawn()
                {
                    if let Some(mut stdin) = child.stdin.take() {
                        let _ = stdin.write_all(text.as_bytes());
                    }
                    if child.wait().map(|s| s.success()).unwrap_or(false) {
                        copied = true;
                        break;
                    }
                }
            }
            if !copied {
                return Err("no usable system clipboard command (need pbcopy / wl-copy / xclip / xsel)".to_string());
            }
        }
        if as_json {
            println!(
                "{{\"status\":\"ok\",\"target\":\"clipboard\",\"chars\":{},\"sent\":false,\"peer_hint\":\"{}\",\"note\":\"server has no cloud draft (saveDraft NOT_IMPLEMENTED); text is on the clipboard, paste it into the GUI input, check it, then send\"}}",
                text.chars().count(),
                peer_arg.unwrap_or("")
            );
        } else {
            println!("=== text written to clipboard (not sent) ===");
            println!("  text : {} chars", text.chars().count());
            if let Some(p) = peer_arg {
                println!("  target : {} (hint; confirm when pasting)", p);
            }
            println!("  next : paste into the client GUI input -> check -> send manually");
            println!("  note : the server has no cloud draft sync (saveDraft NOT_IMPLEMENTED, measured),");
            println!("         so the GUI input cannot be written directly; the clipboard is the only path that does not send.");
        }
        return Ok(());
    }
    // This used to be a hardcoded stub that printed "draft is empty" without asking the server.
    // It now calls messages.getAllDrafts#6A3F8D65 (0 args) and reports the real response.
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.getAllDrafts").unwrap());

    match conn.invoke(&w.build()) {
        Ok(raw) => {
            if raw.len() >= 4 {
                let c = u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]]);
                if as_json {
                    println!(
                        "{{\"status\":\"ok\",\"cloud_draft_support\":true,\"response_ctor\":\"0x{:08X}\",\"bytes\":{}}}",
                        c, raw.len()
                    );
                } else {
                    println!("=== draft info ===");
                    println!("  server response : 0x{:08X} ({} bytes)", c, raw.len());
                    println!("  note            : the server returned data, but Draft parsing is not implemented yet");
                }
                return Ok(());
            }
            Err("getAllDrafts response too short".to_string())
        }
        Err(e) => {
            if as_json {
                println!(
                    "{{\"status\":\"unsupported\",\"cloud_draft_support\":false,\"error\":\"{}\",\"note\":\"Tato Talk server has no cloud draft sync; drafts stay on the client\"}}",
                    json_escape(&e)
                );
                Ok(())
            } else {
                println!("=== draft info ===");
                println!("  query result : {}", e);
                println!("  conclusion   : Tato Talk server has no cloud draft sync (messages.getAllDrafts is unavailable),");
                println!("                 so input drafts stay on the client and the CLI cannot read them.");
                Ok(())
            }
        }
    }
}


// ---------------------------------------------------------------------------
// 10e. forward — forward messages
// ---------------------------------------------------------------------------
/// Display text of the latest N messages in the target chat, for forward reread confirmation.
#[allow(dead_code)]
fn fetch_recent_display_texts(
    conn: &mut PotatoConnection,
    spec: &str,
    access_hash: u64,
    limit: i32,
) -> Option<Vec<String>> {
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.getHistory").unwrap());
    write_input_peer(&mut w, spec, access_hash).ok()?;
    w.int(0); w.int(0); w.int(0); w.int(limit);
    w.int(0); w.int(0); w.int(0);
    let raw = conn.invoke(&w.build()).ok()?;
    let msgs = types::parse_messages_container(&raw).ok()?;
    Some(msgs.iter().map(|m| display_text(m).trim().to_string()).collect())
}

/// Forward one message (with reread confirmation). On success returns (response text, new real_id in the target chat).
fn forward_one(
    conn: &mut PotatoConnection,
    from_spec: &str,
    from_ah: u64,
    to_spec: &str,
    to_ah: u64,
    msg_id: i32,
) -> Result<(String, u32), String> {
    // Read the source message first (used for reread confirmation).
    let src = fetch_single_message(conn, from_spec, from_ah, msg_id)?
        .ok_or_else(|| format!("source message #{} does not exist or was deleted ({})", msg_id, from_spec))?;
    let src_text = display_text(&src.0);
    // Latest id in the target chat. Must be taken **before** the forward, or it is
    // the forwarded message and `new_id > before_id` is always false (the first
    // version had the order backwards).
    let before_id = fetch_latest_real_id(conn, to_spec, to_ah).unwrap_or(0);

    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let random_id = (now as i64) & 0x7FFFFFFFFFFFFFFF;

    // messages.forwardMessages#708E0195 (ctor matches upstream, laid out the same way):
    //   flags | from_peer | id:Vector<int> | random_id:Vector<long> | to_peer
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.forwardMessages").unwrap());
    w.int(0); // flags
    write_input_peer(&mut w, from_spec, from_ah)?;
    w.ctor(types::C_VECTOR).int(1).int(msg_id);
    w.ctor(types::C_VECTOR).int(1).long(random_id);
    write_input_peer(&mut w, to_spec, to_ah)?;
    let raw = conn.invoke(&w.build())?;
    let verdict = types::judge_response(&raw, "forward message")?;

    // Reread confirmation (rewritten 2026-11-18):
    //   The old check was "the same text appears in the target's latest 30", so
    //   forwarding any media was a false success (media display text is always
    //   [photo]/[file], and the target already had some).
    //   Now: record the target's latest id before the forward. After it, a
    //   **newer id** must appear, and its display text must match the source
    //   (placeholders for media, full text for text).
    let want = src_text.trim().to_string();
    let mut confirmed = false;
    let mut new_real_id: Option<u32> = None;
    for attempt in 0..6 {
        if attempt > 0 {
            std::thread::sleep(std::time::Duration::from_millis(400 * attempt as u64));
        }
        if let Some((new_id, new_text)) = fetch_latest_message(conn, to_spec, to_ah) {
            if new_id > before_id && new_text.trim() == want {
                // 2026-11-19: also return the new message real_id (so it can be referenced or deleted immediately).
                new_real_id = Some(new_id);
                confirmed = true;
                break;
            }
        }
    }
    if !confirmed {
        return Err(format!(
            "forward unconfirmed: server returned {}, but target {} has no new message with text {:?}",
            verdict,
            to_spec,
            want.chars().take(40).collect::<String>()
        ));
    }
    Ok((verdict, new_real_id.unwrap_or(0)))
}

/// 2026-11-19: --id accepts a comma-separated list (batch forward).
/// Forward and reread-confirm one by one. A single id keeps the old output shape; several ids print a summary.
pub fn cmd_forward(
    conn: &mut PotatoConnection,
    from_peer_arg: &str,
    msg_ids: &[i32],
    to_peer_arg: &str,
    as_json: bool,
) -> Result<(), String> {
    let (from_spec, from_ah) = resolve_or_name(conn, from_peer_arg)?;
    let (to_spec, to_ah) = resolve_or_name(conn, to_peer_arg)?;

    let mut ok: Vec<(i32, String, u32)> = Vec::new();
    let mut fails: Vec<String> = Vec::new();
    for &id in msg_ids {
        match forward_one(conn, &from_spec, from_ah, &to_spec, to_ah, id) {
            Ok((v, new_id)) => {
                ok.push((id, v, new_id));
            }
            Err(e) => fails.push(format!("#{}: {}", id, e)),
        }
    }

    if msg_ids.len() == 1 && fails.is_empty() {
        let (id, verdict, new_id) = &ok[0];
        if as_json {
            println!(
                "{{\"status\":\"forwarded\",\"from\":\"{}\",\"msg_id\":{},\"to\":\"{}\",\"new_real_id\":{},\"response\":\"{}\"}}",
                from_spec, id, to_spec, new_id, verdict
            );
        } else {
            println!(
                "message #{} forwarded from {} to {} ({}, confirmed by reread, new real_id {})",
                id, from_spec, to_spec, verdict, new_id
            );
        }
        return Ok(());
    }

    if as_json {
        println!(
            "{{\"status\":\"forwarded\",\"from\":\"{}\",\"to\":\"{}\",\"forwarded\":{},\"total\":{},\"results\":[{}],\"failed\":[{}]}}",
            from_spec,
            to_spec,
            ok.len(),
            msg_ids.len(),
            ok.iter()
                .map(|(id, r, nid)| format!(
                    "{{\"msg_id\":{},\"new_real_id\":{},\"response\":\"{}\"}}",
                    id, nid, json_escape(r)
                ))
                .collect::<Vec<_>>()
                .join(","),
            fails.iter().map(|s| format!("\"{}\"", json_escape(s))).collect::<Vec<_>>().join(",")
        );
    } else {
        for (id, _, nid) in &ok {
            println!("✓ #{} forwarded to {} (new real_id {})", id, to_spec, nid);
        }
        println!(
            "done: forwarded {} / {}{}",
            ok.len(),
            msg_ids.len(),
            if fails.is_empty() {
                String::new()
            } else {
                format!("; failed: {}", fails.join("; "))
            }
        );
    }
    if !fails.is_empty() {
        return Err(format!(
            "{} / {} forwarded; failed: {}",
            ok.len(),
            msg_ids.len(),
            fails.join("; ")
        ));
    }
    Ok(())
}

