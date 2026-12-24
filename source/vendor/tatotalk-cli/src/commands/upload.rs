use std::fs;
use std::time::{SystemTime, UNIX_EPOCH};

use crate::crypto;
use crate::schema;
use crate::tl::TLWriter;
use crate::transport::PotatoConnection;
use crate::types;

#[allow(unused_imports)]
use super::*;

// ---------------------------------------------------------------------------
// 7. send_media (photo/file send)
// ---------------------------------------------------------------------------
/// Send a local photo or file.
///
/// `photo_only = true` (`send-photo`):
///   Force `inputMediaUploadedPhoto#2F37E231`, the photo-only path.
///   Body shape: `flags:int | file:InputFile | caption:string`.
///
/// `photo_only = false` (`send-media`):
///   Choose by extension. Images take the photo path; everything else uses
///   `inputMediaUploadedDocument#E39621FD` (mime_type + attributes).
/// Whether media is in the expected class. The placeholder may be a bare `[file]`,
/// or it may carry metadata `[file] name 22 B`. Equality alone treats a named
/// media item as a mismatch (hit in production on 2026-11-19).
pub(super) fn media_matches(media: &str, want: &str) -> bool {
    media == want
        || media.starts_with(&format!("{} ", want))
        || media.starts_with("[photo]")
        || media.starts_with("[file]")
        || media.starts_with("[video]")
        || media.starts_with("[audio]")
}

/// Reread the latest 30 messages and find one with id > before whose media matches (backoff retries).
/// Send commands use this to obtain real_id. Even when updates already contain the new
/// message, the receipt must include real_id, or the user cannot edit/delete next
/// (send-media used to print "real_id":null for a long time).
fn find_new_media_id(
    conn: &mut PotatoConnection,
    spec: &str,
    access_hash: u64,
    before_id: u32,
    want_media: &str,
    attempts: u32,
) -> Option<u32> {
    for attempt in 0..attempts {
        if attempt > 0 {
            std::thread::sleep(std::time::Duration::from_millis(350 * attempt as u64));
        }
        let mut wv = TLWriter::new();
        wv.ctor(schema::find_ctor("messages.getHistory").unwrap());
        if write_input_peer(&mut wv, spec, access_hash).is_err() {
            continue;
        }
        wv.int(0);
        wv.int(0);
        wv.int(0);
        wv.int(30);
        wv.int(0);
        wv.int(0);
        wv.int(0);
        if let Ok(payload) = wv.try_build() {
            if let Ok(hist) = conn.invoke(&payload) {
                if let Ok(msgs) = types::parse_messages_container(&hist) {
                    if let Some(m) = msgs.iter().find(|m| {
                        m.real_id > before_id && media_matches(m.media.as_str(), want_media)
                    }) {
                        return Some(m.real_id);
                    }
                }
            }
        }
    }
    None
}

pub fn cmd_send_media(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    file_path: &str,
    caption: &str,
    photo_only: bool,
    as_json: bool,
) -> Result<(), String> {
    let caption = trim_msg_trailing(caption);
    let file_bytes = fs::read(file_path).map_err(|e| format!("failed to read file '{}': {}", file_path, e))?;
    // 2026-11-18: an empty upload gets 400 INTERNAL (unreadable error), so reject it locally.
    if file_bytes.is_empty() {
        return Err(format!("file '{}' is empty (0 bytes); the server rejects empty uploads.", file_path));
    }
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;

    let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
    let file_id = (now as i64) & 0x7FFFFFFFFFFFFFFF;
    let md5 = crypto::md5(&file_bytes);
    let md5_str = md5.iter().map(|b| format!("{:02x}", b)).collect::<String>();
    let filename = std::path::Path::new(file_path)
        .file_name()
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_else(|| "file".to_string());

    let ext = std::path::Path::new(file_path)
        .extension()
        .map(|s| s.to_string_lossy().to_lowercase())
        .unwrap_or_default();
    let is_image = matches!(ext.as_str(), "png" | "jpg" | "jpeg" | "gif" | "webp" | "bmp");
    let use_photo = photo_only || is_image;

    // 1. Chunked upload
    //
    // The whole file used to go in one saveFilePart (parts=1). Two problems:
    //   a) the TL bytes length field is 24 bits, so > 16MB silently corrupts the packet;
    //   b) Telegram's convention is one part <= 512KB, and the server rejects larger parts.
    // Parts are now PART_SIZE, via saveFilePart (small) or saveBigFilePart (large).
    // 2026-11-18, hooked client: a real ~256KB photo upload used 8 parts, so part = 32KB
    // (old Telegram convention), not 512KB. A 512KB part gets a fake boolTrue and is not stored.
    const PART_SIZE: usize = 32 * 1024;
    let total_parts = (file_bytes.len() + PART_SIZE - 1) / PART_SIZE;
    let total_parts = total_parts.max(1);

    if file_bytes.len() > 2000 * 1024 * 1024 {
        return Err("file exceeds 2GB, above Potato's single-file limit".to_string());
    }

    // > 10MB uses saveBigFilePart (TG convention); otherwise saveFilePart.
    let use_big = file_bytes.len() > 10 * 1024 * 1024;

    for part in 0..total_parts {
        let start = part * PART_SIZE;
        let end = ((part + 1) * PART_SIZE).min(file_bytes.len());
        let chunk = &file_bytes[start..end];

        let mut w_up = TLWriter::new();
        w_up.ctor(
            schema::find_ctor(if use_big {
                "upload.saveBigFilePart"
            } else {
                "upload.saveFilePart"
            })
            .unwrap(),
        );
        w_up.long(file_id);
        w_up.int(part as i32);
        // 2026-11-18 disassembly of client 0xbcde49: saveFilePart#B304A621 is
        //   ctor | file_id:long | file_part:int | bytes   (3 fields, no total_parts)
        // (adding total_parts returns 400 INTERNAL; confirmed).
        w_up.bytes(chunk);
        let payload = w_up.try_build()?;
        let up_raw = conn.invoke(&payload)?;

        // Important: this used to read the ctor only to print it, never to check it.
        // A failed upload (boolFalse) still sent sendMedia with a file_id that does
        // not exist, and the CLI reported it as sent. Every part must be boolTrue.
        let up_ctor = if up_raw.len() >= 4 {
            u32::from_le_bytes([up_raw[0], up_raw[1], up_raw[2], up_raw[3]])
        } else { 0 };
        if up_ctor != types::C_BOOL_TRUE {
            return Err(format!(
                "upload part {}/{} failed: server returned 0x{:08X} (expected boolTrue 0x{:08X})",
                part + 1,
                total_parts,
                up_ctor,
                types::C_BOOL_TRUE
            ));
        }
    }
    let up_ctor = types::C_BOOL_TRUE; // all parts done

    // 2. messages.sendMedia
    //    (sendMultiMedia#2095512F is what the client uses, but the server rejects
    //    the CLI wrapping with 400 "rpc more photo send already send" on every
    //    chat, so this falls back to sendMedia.)
    let random_id = ((now.wrapping_add(1)) as i64) & 0x7FFFFFFFFFFFFFFF;
    let mut w_m = TLWriter::new();
    w_m.ctor(schema::find_ctor("messages.sendMedia").unwrap());
    w_m.int(0);             // flags = 0 (no reply_to, no reply_markup)
    write_input_peer(&mut w_m, &spec, access_hash)?;

    if use_photo {
        // inputMediaUploadedPhoto#2F37E231
        w_m.ctor(0x2F37E231);
        w_m.int(0);         // flags = 0 (no stickers, no ttl)
        // inputFile#F52FF27F
        w_m.ctor(0xF52FF27F);
        w_m.long(file_id);
        w_m.int(total_parts as i32);   // parts = actual part count (used to be hardcoded 1)
        w_m.string(&filename);
        w_m.string(&md5_str);
        w_m.string(caption);
    } else {
        // inputMediaUploadedDocument#E39621FD
        w_m.ctor(0xE39621FD);
        w_m.int(0);         // flags
        // file
        w_m.ctor(0xF52FF27F);
        w_m.long(file_id);
        w_m.int(total_parts as i32);   // parts = actual part count (used to be hardcoded 1)
        w_m.string(&filename);
        w_m.string(&md5_str);
        // mime_type
        let mime = match ext.as_str() {
            "pdf" => "application/pdf",
            "zip" => "application/zip",
            "txt" | "md" | "log" => "text/plain",
            "json" => "application/json",
            "mp4" => "video/mp4",
            "mp3" => "audio/mpeg",
            "doc" => "application/msword",
            "docx" => "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "xls" => "application/vnd.ms-excel",
            "xlsx" => "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "pptx" => "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "rar" => "application/x-rar-compressed",
            "7z" => "application/x-7z-compressed",
            "gz" | "tgz" => "application/gzip",
            "tar" => "application/x-tar",
            "csv" => "text/csv",
            "html" | "htm" => "text/html",
            _ => "application/octet-stream",
        };
        w_m.string(mime);
        // attributes: Vector<DocumentAttribute>
        // 2026-11-18, compared against server objects: the client sends one
        // documentAttributeFilename (the real filename). The CLI used to send an
        // empty vector, so the server did not store the file (download 404, and
        // the official client could not download it either). The filename is required.
        w_m.ctor(types::C_VECTOR).int(1);
        w_m.ctor(0x15590068);       // documentAttributeFilename
        w_m.string(&filename);
        // caption
        w_m.string(caption);
    }

    w_m.long(random_id);
    // When flags & 4 == 0, never write a reply_markup null at the end (it shifts the whole packet and times out silently).
    // The caption is the string(caption) inside inputMedia; sendMedia does not repeat it.

    // 2026-11-18: record the baseline id before sending. The old check
    // "the latest 30 contain [photo]/[file]" hits an old message in any chat
    // that already has media, so it always reported a false success.
    let before_id = fetch_latest_real_id(conn, &spec, access_hash).unwrap_or(0);

    let raw = conn.invoke(&w_m.build())?;
    // Temporary diagnostic: print raw sendMedia response bytes (the document inside updates is the real id/ah).
    if std::env::var("POTATO_DUMP_UPDATES").is_ok() {
        eprintln!("--- sendMedia raw ({} bytes) ---", raw.len());
        for cs in (0..raw.len().min(1200)).step_by(16) {
            let end = (cs + 16).min(raw.len());
            let hx: String = raw[cs..end].iter().map(|b| format!("{:02x} ", b)).collect();
            eprintln!("  {:04x}  {}", cs, hx);
        }
    }
    let mut verdict = types::judge_response(&raw, "send media")?;

    // Same as send: updates with no new-message update is not a failure.
    // In a group, a photo send's updates may omit updateNewChannelMessage
    // even though the message was stored (a reread shows [photo]). Confirm by reread.
    let want_media = if use_photo { "[photo]" } else { "[file]" };
    if verdict.contains("needs read-back") {
        let new_real_id = find_new_media_id(conn, &spec, access_hash, before_id, want_media, 6);
        if new_real_id.is_some() {
            verdict = "updates(read-back confirmed, stored)".to_string();
        } else {
            return Err(format!(
                "send media unconfirmed: updates had no new-message update; 6 rereads found no new media message with id>{} (expected {})",
                before_id, want_media
            ));
        }
        let real_id_json = new_real_id.map(|v| v.to_string()).unwrap_or_else(|| "null".to_string());
        let kind = if use_photo { "photo" } else { "document" };
        if as_json {
            println!(
                "{{\"status\":\"sent\",\"kind\":\"{}\",\"target\":\"{}\",\"real_id\":{},\"file\":\"{}\",\"bytes\":{},\"md5\":\"{}\",\"upload_ctor\":\"0x{:08X}\",\"response\":\"{}\"}}",
                kind, spec, real_id_json, filename, file_bytes.len(), md5_str, up_ctor, verdict
            );
        } else {
            let rid = new_real_id.map(|v| format!(", real_id {}", v)).unwrap_or_default();
            println!("upload complete: {} ({} bytes) md5={}  upload_ctor=0x{:08X}", filename, file_bytes.len(), md5_str, up_ctor);
            println!("sent as {} to {} ({}{})", kind, spec, verdict, rid);
        }
        return Ok(());
    }

    let kind = if use_photo { "photo" } else { "document" };
    // Even when updates already contain the new message, reread so the caller gets real_id for an immediate edit/delete.
    let new_real_id = find_new_media_id(conn, &spec, access_hash, before_id, want_media, 3);
    if as_json {
        println!(
            "{{\"status\":\"sent\",\"kind\":\"{}\",\"target\":\"{}\",\"real_id\":{},\"file\":\"{}\",\"bytes\":{},\"md5\":\"{}\",\"upload_ctor\":\"0x{:08X}\",\"response\":\"{}\"}}",
            kind, spec, new_real_id.map(|v| v.to_string()).unwrap_or_else(|| "null".into()), filename, file_bytes.len(), md5_str, up_ctor, verdict
        );
    } else {
        println!("upload complete: {} ({} bytes) md5={}  upload_ctor=0x{:08X}", filename, file_bytes.len(), md5_str, up_ctor);
        println!("sent as {} to {} ({})", kind, spec, verdict);
    }
    Ok(())
}

