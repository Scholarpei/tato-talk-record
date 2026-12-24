use std::fs;

use crate::schema;
use crate::tl::TLWriter;
use crate::transport::PotatoConnection;
use crate::types;

#[allow(unused_imports)]
use super::*;

// ---------------------------------------------------------------------------
// 7y. save — save chat media under <base>/<MMDD>/ by message date
// ---------------------------------------------------------------------------
/// Override the default directory with `TATOTALK_DOWNLOAD_DIR` (default `./downloads/<MMDD>/`).
/// Usage:
///   save --peer <name> --id 822              one message
///   save --peer <name> --limit 20            every media item in the latest 20
///   save --peer <name> --limit 50 --since 2026-11-18

/// Scan media bytes for `documentAttributeFilename#15590068` and read the following TL string.
/// (A document's thumb layout is not fixed, so attributes cannot be reached by sequential parse; scan instead.)
pub(super) fn find_document_filename(media: &[u8]) -> Option<String> {
    let pat = [0x68u8, 0x00, 0x59, 0x15]; // 0x15590068 little-endian
    let mut i = 0usize;
    while i + 5 <= media.len() {
        if media[i..i + 4] == pat {
            let lp = media[i + 4] as usize;
            let (hdr, len) = if lp == 0xFE && i + 8 <= media.len() {
                (8usize, media[i + 5] as usize | ((media[i + 6] as usize) << 8) | ((media[i + 7] as usize) << 16))
            } else if lp != 0xFE {
                (5usize, lp)
            } else {
                i += 1;
                continue;
            };
            if len > 0 && i + hdr + len <= media.len() {
                if let Ok(t) = std::str::from_utf8(&media[i + hdr..i + hdr + len]) {
                    let t = t.trim();
                    if !t.is_empty() && !t.chars().any(|c| c.is_control()) {
                        return Some(t.to_string());
                    }
                }
            }
        }
        i += 1;
    }
    None
}

/// Sanitize a Windows filename (illegal characters become `-`).
fn sanitize_filename(s: &str) -> String {
    s.chars()
        .map(|c| match c {
            '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|' => '-',
            _ => c,
        })
        .collect::<String>()
        .trim()
        .to_string()
}

/// If the name already exists, append `-2` / `-3`… (batch save, so files do not overwrite each other).
/// 2026-11-19: an empty dir used to produce `/name-2.ext` (filesystem root), so a bare filename was lost.
pub(super) fn unique_path(path: &str) -> String {
    if !std::path::Path::new(path).exists() {
        return path.to_string();
    }
    let p = std::path::Path::new(path);
    let stem = p.file_stem().map(|s| s.to_string_lossy().to_string()).unwrap_or_default();
    let ext = p.extension().map(|s| s.to_string_lossy().to_string()).unwrap_or_default();
    let dir = p.parent().map(|d| d.to_string_lossy().to_string()).unwrap_or_default();
    for n in 2..1000 {
        let cand = if dir.is_empty() {
            // bare filename (no directory prefix)
            if ext.is_empty() {
                format!("{}-{}", stem, n)
            } else {
                format!("{}-{}.{}", stem, n, ext)
            }
        } else if ext.is_empty() {
            format!("{}/{}-{}", dir, stem, n)
        } else {
            format!("{}/{}-{}.{}", dir, stem, n, ext)
        };
        if !std::path::Path::new(&cand).exists() {
            return cand;
        }
    }
    path.to_string()
}

/// Guess an image/file extension from magic bytes (photos; photoSize.type has no format info).
pub(super) fn ext_from_magic(b: &[u8]) -> Option<&'static str> {
    if b.starts_with(&[0xFF, 0xD8, 0xFF]) {
        Some("jpg")
    } else if b.starts_with(&[0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]) {
        Some("png")
    } else if b.starts_with(b"GIF8") {
        Some("gif")
    } else if b.len() >= 12 && &b[0..4] == b"RIFF" && &b[8..12] == b"WEBP" {
        Some("webp")
    } else if b.starts_with(b"BM") {
        Some("bmp")
    } else if b.starts_with(&[0x00, 0x00, 0x01, 0x00]) {
        Some("ico")
    } else if b.starts_with(&[0x49, 0x49, 0x2A, 0x00]) || b.starts_with(&[0x4D, 0x4D, 0x00, 0x2A]) {
        Some("tif")
    } else {
        None
    }
}

/// Resolve `--out` to the final path:
///   - empty / ends with a separator / existing directory → `<default_download_dir>/<MMDD>/<original name or peer_id.ext>`
///   - explicit file path → used as-is (extension added when missing)
/// `MMDD` is the day the file is saved.
pub(super) fn resolve_out_path(out_path: &str, spec: &str, msg_id: i32, loc: &MediaLoc) -> String {
    let trimmed = out_path.trim();
    let dir_like = trimmed.is_empty()
        || trimmed.ends_with('/')
        || trimmed.ends_with('\\')
        || std::path::Path::new(trimmed).is_dir();
    if dir_like {
        let base = if trimmed.is_empty() {
            crate::config::default_download_dir()
        } else {
            trimmed.trim_end_matches(['/', '\\']).to_string()
        };
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs() as u32)
            .unwrap_or(0);
        let dir = std::path::PathBuf::from(&base).join(mdy_folder(now));
        let name = loc
            .filename
            .as_ref()
            .map(|n| sanitize_filename(n))
            .filter(|n| !n.is_empty())
            .unwrap_or_else(|| format!("{}_{}.{}", sanitize_filename(spec), msg_id, loc.ext));
        dir.join(name).to_string_lossy().to_string()
    } else if !trimmed.contains('.') {
        format!("{}.{}", trimmed, loc.ext)
    } else {
        trimmed.to_string()
    }
}


/// Format a unix timestamp as MMDD in the local timezone (download directory).
fn mdy_folder(date_unix: u32) -> String {
    let secs = date_unix as i64 + TZ_OFFSET_SECS.load(std::sync::atomic::Ordering::Relaxed) as i64;
    let s = secs.max(0) as u64;
    let mut d = s / 86400;
    let mut year = 1970u64;
    loop {
        let leap = if (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0) { 1 } else { 0 };
        let diy = 365 + leap;
        if d >= diy { d -= diy; year += 1; } else { break; }
    }
    let leap = if (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0) { 1 } else { 0 };
    let month_days = [31, 28 + leap, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31];
    let mut month = 1;
    for mdays in month_days.iter() {
        if d >= *mdays { d -= *mdays; month += 1; } else { break; }
    }
    format!("{:02}{:02}", month, d + 1)
}

pub fn cmd_save(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    ids: &[i32],
    base_dir: &str,
    limit: i32,
    since_unix: Option<i64>,
    by_msg_date: bool,
    as_json: bool,
) -> Result<(), String> {
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;

    // --id mode must page back far enough to hit old messages; window is at least 100.
    let fetch_n = if ids.is_empty() { limit.max(1) } else { limit.max(100) };
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.getHistory").unwrap());
    write_input_peer(&mut w, &spec, access_hash)?;
    w.int(0); w.int(0); w.int(0); w.int(fetch_n);
    w.int(0); w.int(0); w.int(0);
    let raw = conn.invoke(&w.build())?;
    let msgs = types::parse_messages_container(&raw).map_err(|e| e.to_string())?;

    // 2026-11-19: todo now owns its items (clone). If --id is outside the recent
    // window, look it up exactly (offset_id = id+1, limit = 1) instead of
    // skipping it because it was not in the latest N.
    let mut todo: Vec<types::MessageItem> = Vec::new();
    if ids.is_empty() {
        for m in &msgs {
            if m.media.is_empty() {
                continue;
            }
            if let Some(su) = since_unix {
                if (m.date_unix as i64) < su {
                    continue;
                }
            }
            todo.push(m.clone());
        }
    } else {
        for id in ids {
            if let Some(m) = msgs.iter().find(|m| m.real_id == *id as u32) {
                todo.push(m.clone());
                continue;
            }
            match fetch_history_at(conn, &spec, access_hash, *id)
                .and_then(|r| types::parse_messages_container(&r))
            {
                Ok(pm) => match pm.into_iter().find(|m| m.real_id == *id as u32) {
                    Some(m) => todo.push(m),
                    None => eprintln!("skip #{}: message is not in this chat", id),
                },
                Err(e) => eprintln!("skip #{}: lookup failed ({})", id, e),
            }
        }
    }
    if todo.is_empty() {
        return Err("no media messages to save".to_string());
    }

    let mut saved = 0usize;
    let mut failed = 0usize;
    let mut results: Vec<(u32, String, usize)> = Vec::new();

    for m in todo.iter() {
        let media_bytes = match types::find_message_media(&raw, m.real_id) {
            Ok(Some(b)) => b,
            _ => {
                eprintln!("skip #{}: no media bytes", m.real_id);
                failed += 1;
                continue;
            }
        };
        let loc = match extract_media_location(&media_bytes) {
            Ok(v) => v,
            Err(e) => {
                eprintln!("skip #{}: {}", m.real_id, e);
                failed += 1;
                continue;
            }
        };
        let day_src = if by_msg_date {
            m.date_unix
        } else {
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_secs() as u32)
                .unwrap_or(m.date_unix)
        };
        let dir = format!("{}/{}", base_dir.trim_end_matches(['/', '\\']), mdy_folder(day_src));
        fs::create_dir_all(&dir).map_err(|e| format!("failed to create directory {}: {}", dir, e))?;
        let fname = loc
            .filename
            .as_ref()
            .map(|n| sanitize_filename(n))
            .filter(|n| !n.is_empty())
            .unwrap_or_else(|| {
                format!("{}_{}.{}", loc.desc.split('(').next().unwrap_or("file"), m.real_id, loc.ext)
            });
        let path = unique_path(&format!("{}/{}", dir, fname));
        let (written, path) = match download_to_file(conn, &loc, &path, &format!("#{}", m.real_id)) {
            Ok(n) => n,
            Err(e) => {
                eprintln!("failed #{}: {}", m.real_id, e);
                failed += 1;
                continue;
            }
        };
        println!("✓ #{} {} → {} ({} bytes)", m.real_id, loc.desc, path, written);
        results.push((m.real_id, path, written as usize));
        saved += 1;
    }

    if as_json {
        println!("{{\"saved\":{},\"failed\":{},\"files\":[", saved, failed);
        for (i, (rid, path, sz)) in results.iter().enumerate() {
            let comma = if i + 1 < results.len() { "," } else { "" };
            println!("  {{\"real_id\":{},\"path\":\"{}\",\"bytes\":{}}}{}", rid, json_escape(path), sz, comma);
        }
        println!("]}}");
    } else {
        println!("\ndone: saved {}, failed {} (directory {}/<MMDD>/)", saved, failed, base_dir);
    }
    if saved == 0 {
        return Err("nothing was saved".to_string());
    }
    Ok(())
}


