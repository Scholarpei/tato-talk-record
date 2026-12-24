use std::fs;
use std::time::{SystemTime, UNIX_EPOCH};

use crate::schema;
use crate::tl::TLWriter;
use crate::transport::PotatoConnection;
use crate::types;

#[allow(unused_imports)]
use super::*;

// ---------------------------------------------------------------------------
// 2. history
// ---------------------------------------------------------------------------
pub fn fetch_history_json(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    limit: i32,
    offset_id: i32,
    from_id: Option<u32>,
    since: Option<u32>,
    until: Option<u32>,
) -> Result<String, String> {
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;

    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.getHistory").unwrap());
    write_input_peer(&mut w, &spec, access_hash)?;
    w.int(offset_id);
    w.int(0); // offset_date
    w.int(0); // add_offset
    w.int(limit);
    w.int(0); // max_id
    w.int(0); // min_id
    w.int(0); // hash

    let raw = conn.invoke(&w.build())?;
    let mut msgs = types::parse_messages_container(&raw)?;
    let names = name_map_from_container(&raw);

    if let Some(want) = from_id {
        msgs.retain(|m| m.from_id == want);
    }
    if let Some(s) = since {
        msgs.retain(|m| m.date_unix >= s);
    }
    if let Some(u) = until {
        msgs.retain(|m| m.date_unix <= u);
    }

    let mut out = String::from("[\n");
    for (i, m) in msgs.iter().enumerate() {
        let comma = if i + 1 < msgs.len() { "," } else { "" };
        let media_json = if m.media.is_empty() {
            "null".to_string()
        } else {
            format!("\"{}\"", json_escape(&m.media))
        };
        let from_name = name_of(&names, "user", m.from_id).unwrap_or("");
        out.push_str(&format!(
            "  {{\n    \"id\": {},\n    \"real_id\": {},\n    \"date\": \"{}\",\n    \"peer\": \"{}_{}\",\n    \"from_id\": {},\n    \"from_name\": \"{}\",\n    \"reply_to\": {},\n    \"fwd_from\": {},\n    \"text\": \"{}\",\n    \"media\": {}\n  }}{}\n",
            m.id, m.real_id, format_ts(m.date_unix), m.peer.ptype, m.peer.id,
            m.from_id, json_escape(from_name), reply_json(m), fwd_json(m), json_escape(&m.text), media_json, comma
        ));
    }
    out.push(']');
    Ok(out)
}

pub fn cmd_history(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    limit: i32,
    offset_id: i32,
    from_id: Option<u32>,
    since: Option<u32>,
    until: Option<u32>,
    as_json: bool,
) -> Result<(), String> {
    if as_json {
        let s = fetch_history_json(conn, peer_arg, limit, offset_id, from_id, since, until)?;
        println!("{}", s);
        return Ok(());
    }
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;

    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.getHistory").unwrap());
    write_input_peer(&mut w, &spec, access_hash)?;
    w.int(offset_id);
    w.int(0); // offset_date
    w.int(0); // add_offset
    w.int(limit);
    w.int(0); // max_id
    w.int(0); // min_id
    w.int(0); // hash

    let raw = conn.invoke(&w.build())?;
    let mut msgs = types::parse_messages_container(&raw)?;
    let names = name_map_from_container(&raw);

    // 2026-11-14: --from filter (from_id is the actual sender; reliable in groups).
    // The page hint must use the oldest message **before** filtering. The oldest
    // real_id after filtering would skip the filtered-out span.
    let oldest_any = msgs.last().map(|m| m.real_id);
    if let Some(want) = from_id {
        msgs.retain(|m| m.from_id == want);
    }
    // Date filter (client side; --since/--unix are parsed in main.rs and passed in).
    if let Some(s) = since {
        msgs.retain(|m| m.date_unix >= s);
    }
    if let Some(u) = until {
        msgs.retain(|m| m.date_unix <= u);
    }

    if as_json {
        println!("[");
        for (i, m) in msgs.iter().enumerate() {
            let comma = if i + 1 < msgs.len() { "," } else { "" };
            let media_json = if m.media.is_empty() {
                "null".to_string()
            } else {
                format!("\"{}\"", json_escape(&m.media))
            };
            let from_name = name_of(&names, "user", m.from_id).unwrap_or("");
            println!(
                "  {{\n    \"id\": {},\n    \"real_id\": {},\n    \"date\": \"{}\",\n    \"peer\": \"{}_{}\",\n    \"from_id\": {},\n    \"from_name\": \"{}\",\n    \"reply_to\": {},\n    \"fwd_from\": {},\n    \"text\": \"{}\",\n    \"media\": {}\n  }}{}",
                m.id, m.real_id, format_ts(m.date_unix), m.peer.ptype, m.peer.id,
                m.from_id, json_escape(from_name), reply_json(m), fwd_json(m), json_escape(&m.text), media_json, comma
            );
        }
        println!("]");
    } else {
        println!("=== {} message(s) in {} ===", msgs.len(), spec);
        if let Some(oldest) = oldest_any {
            println!("(page back: add --offset-id {} to keep reading older messages)", oldest);
        }
        println!();
        for m in &msgs {
            println!(
                "[{}] {}  {}_{}  from:{}{}{}",
                m.real_id,
                format_ts(m.date_unix),
                m.peer.ptype,
                m.peer.id,
                human_from_id(&names, m.from_id),
                reply_disp(m),
                fwd_disp(m)
            );
            println!("    {}", display_text(m).replace('\n', "\n    "));
            println!();
        }
    }
    Ok(())
}


// ---------------------------------------------------------------------------
// 10b. boss — pull recent messages across chats (for a digest; omit --from for everyone)
// ---------------------------------------------------------------------------
/// Pull the latest M messages from the latest N chats and print them newest-first.
/// Default window is the last `--days` days (0 = no limit).
///
/// `--from` is optional. Omit it to keep every sender (`from_id`/`from_name` included).
///
/// Typical use:
///   tatotalk digest --days 2
///   tatotalk digest --from 10000001 --days 2
/// Display order: the chat with the newest hit comes first, and each hit list stays newest-first.
/// Text output walks that order so a global time sort does not split one group into several blocks.
pub(super) fn digest_group_order(hits: &[(u32, String, String, types::MessageItem)]) -> Vec<(u32, String)> {
    let mut groups: Vec<(u32, String)> = Vec::new();
    for (peer_id, name, _, _) in hits {
        if !groups.iter().any(|(id, _)| id == peer_id) {
            groups.push((*peer_id, name.clone()));
        }
    }
    groups
}

/// Digest incremental watermark file: <data_dir>/<digest_state_filename> ({"<from_id>": <unix_ts>}).
fn digest_watermark_path() -> Option<std::path::PathBuf> {
    crate::config::data_dir().map(|p| p.join(&crate::config::profile().digest_state_filename))
}

fn read_digest_watermark(from_id: u32) -> Option<u32> {
    let path = digest_watermark_path()?;
    let content = fs::read_to_string(path).ok()?;
    let pat = format!("\"{}\":", from_id);
    let start = content.find(&pat)? + pat.len();
    let rest = &content[start..];
    let end = rest.find(|c: char| !c.is_ascii_digit()).unwrap_or(rest.len());
    rest[..end].parse().ok()
}

fn write_digest_watermark(from_id: u32, ts: u32) -> Result<(), String> {
    let path = digest_watermark_path().ok_or("cannot locate data directory (set TATOTALK_HOME)")?;
    if let Some(dir) = path.parent() {
        fs::create_dir_all(dir).map_err(|e| format!("failed to create directory: {}", e))?;
    }
    let mut map: std::collections::BTreeMap<u32, u32> = std::collections::BTreeMap::new();
    if let Ok(content) = fs::read_to_string(&path) {
        for kv in content
            .trim_matches(|c: char| c.is_whitespace() || c == '{' || c == '}')
            .split(',')
        {
            if let Some((k, v)) = kv.split_once(':') {
                let k2 = k.trim().trim_matches('"');
                if let (Ok(k), Ok(v)) = (k2.parse::<u32>(), v.trim().parse::<u32>()) {
                    map.insert(k, v);
                }
            }
        }
    }
    map.insert(from_id, ts);
    let body = format!(
        "{{{}}}\n",
        map.iter()
            .map(|(k, v)| format!("\"{}\":{}", k, v))
            .collect::<Vec<_>>()
            .join(",")
    );
    fs::write(&path, body).map_err(|e| format!("failed to write watermark: {}", e))
}

pub fn cmd_digest(
    conn: &mut PotatoConnection,
    from_id: u32,
    days: i64,
    per_chat: i32,
    max_chats: i32,
    chat_arg: Option<&str>,
    proxy_override: Option<&str>,
    since_last: bool,
    since_ts: Option<u32>,
    as_json: bool,
) -> Result<(), String> {
    // 1. Fetch the dialog list (including names).
    let draw = conn.invoke(&build_get_dialogs_req(if max_chats > 0 { max_chats } else { 100 }))?;
    let (mut items, entities) = types::parse_dialogs_full(&draw)?;
    if let Some(chat) = chat_arg {
        let (chat_spec, _) = resolve_or_name(conn, chat)?;
        let (chat_type, chat_id) = chat_spec
            .split_once('_')
            .and_then(|(kind, id)| id.parse::<u32>().ok().map(|id| (kind, id)))
            .ok_or_else(|| format!("--chat resolve result is invalid: {}", chat_spec))?;
        items.retain(|d| d.ptype == chat_type && d.peer_id == chat_id);
        if items.is_empty() {
            return Err(format!("--chat '{}' is not in the current dialog list", chat));
        }
    } else if max_chats > 0 && items.len() > max_chats as usize {
        items.truncate(max_chats as usize);
    }

    // Build name + access_hash once (avoid refetching getDialogs per chat; that was the old 45s).
    let lookup: std::collections::HashMap<(&str, u32), &str> = entities
        .iter()
        .map(|e| ((e.ptype, e.id), e.name.as_str()))
        .collect();
    let ah_map: std::collections::HashMap<(&str, u32), u64> = entities
        .iter()
        .map(|e| ((e.ptype, e.id), e.access_hash))
        .collect();

    // 2. Pull the latest per_chat messages from each chat.
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);
    let cutoff = if days > 0 { now - days * 86400 } else { 0 };
    // --since-last: incremental watermark; only messages after the previous run.
    // Watermark = max(previous watermark, --days window). A 60s margin allows a
    // few duplicates so nothing is missed.
    // --since-ts: stateless window (an external script owns the watermark; this
    // does not read or write the state file).
    let mut cutoff = cutoff;
    if let Some(ts) = since_ts {
        let ts = ts as i64;
        if ts > cutoff {
            cutoff = ts;
        }
    }
    if since_last {
        if let Some(wm) = read_digest_watermark(from_id) {
            let wm = wm as i64;
            if wm > cutoff {
                cutoff = wm;
            }
        }
    }

    // 3. Fetch in parallel chunks (one connection serial = 16s, 4 connections ~4s).
    //    Each connection does its own obfuscated2 handshake and reuses the same auth_key.
    let targets: Vec<(String, String, u64)> = items
        .iter()
        .map(|d| {
            let name = lookup.get(&(d.ptype, d.peer_id)).copied().unwrap_or("").to_string();
            let ah = ah_map.get(&(d.ptype, d.peer_id)).copied().unwrap_or(0);
            (format!("{}_{}", d.ptype, d.peer_id), name, ah)
        })
        .collect();

    let scanned = targets.len();
    let nconn = if targets.len() >= 16 { 5 } else { 2 };
    let chunk = (targets.len() + nconn - 1) / nconn;
    let mut hits: Vec<(u32, String, String, types::MessageItem)> = Vec::new();

    std::thread::scope(|sc| {
        let mut handles = Vec::new();
        for (idx, part) in targets.chunks(chunk.max(1)).enumerate() {
            let proxy = std::env::var("TATOTALK_PROXY")
                .ok()
                .filter(|v| !v.trim().is_empty())
                .or_else(|| std::env::var("POTATO_PROXY").ok().filter(|v| !v.trim().is_empty()));
            handles.push(sc.spawn(move || -> Vec<(u32, String, String, types::MessageItem)> {
                let mut out: Vec<(u32, String, String, types::MessageItem)> = Vec::new();
                // Prefer the main connection's proxy argument.
                let eff_proxy: Option<String> = match proxy_override {
                    Some(p) => Some(p.to_string()),
                    None => proxy.clone(),
                };
                match PotatoConnection::new(eff_proxy.as_deref(), 30) {
                    Ok(mut c2) => {
                        for (spec, name, ah) in part {
                            let peer_id: u32 = spec
                                .rsplit_once('_')
                                .and_then(|(_, id)| id.parse().ok())
                                .unwrap_or(0);
                            let mut w2 = TLWriter::new();
                            w2.ctor(schema::find_ctor("messages.getHistory").unwrap());
                            if write_input_peer(&mut w2, spec, *ah).is_err() {
                                continue;
                            }
                            w2.int(0);
                            w2.int(0);
                            w2.int(0);
                            w2.int(per_chat);
                            w2.int(0);
                            w2.int(0);
                            w2.int(0);
                            let raw = match c2.invoke(&w2.build()) {
                                Ok(v) => v,
                                Err(_) => continue,
                            };
                            let msgs = match types::parse_messages_container(&raw) {
                                Ok(v) => v,
                                Err(_) => continue,
                            };
                            let names = name_map_from_container(&raw);
                            for m in msgs {
                                // from_id=0 (omitted --from) = do not filter by sender
                                if from_id != 0 && m.from_id != from_id {
                                    continue;
                                }
                                if cutoff > 0 && (m.date_unix as i64) < cutoff {
                                    continue;
                                }
                                let from_name =
                                    name_of(&names, "user", m.from_id).unwrap_or("").to_string();
                                out.push((peer_id, name.clone(), from_name, m));
                            }
                        }
                    }
                    Err(e) => {
                        eprintln!(
                            "digest: one parallel connection failed, {} chats skipped: {}",
                            part.len(),
                            e.lines().next().unwrap_or("unknown error")
                        );
                    }
                }
                out
            }));
            let _ = idx;
        }
        for h in handles {
            if let Ok(v) = h.join() {
                hits.extend(v);
            }
        }
    });

    hits.sort_by(|a, b| b.3.date_unix.cmp(&a.3.date_unix));

    // Incremental mode: advance the watermark after the scan (now - 60s margin; a few duplicates are better than a miss).
    if since_last {
        let _ = write_digest_watermark(from_id, (now - 60).max(0) as u32);
    }

    if as_json {
        println!("[");
        for (i, (peer_id, name, from_name, m)) in hits.iter().enumerate() {
            let comma = if i + 1 < hits.len() { "," } else { "" };
            let media_json = if m.media.is_empty() {
                "null".to_string()
            } else {
                format!("\"{}\"", json_escape(&m.media))
            };
            println!(
                "  {{\"chat\":\"{}\",\"chat_spec\":\"{}_{}\",\"peer_id\":{},\"from_id\":{},\"from_name\":\"{}\",\"real_id\":{},\"date\":\"{}\",\"text\":\"{}\",\"media\":{}}}{}",
                json_escape(name),
                m.peer.ptype,
                peer_id,
                peer_id,
                m.from_id,
                json_escape(from_name),
                m.real_id,
                format_ts(m.date_unix),
                json_escape(&m.text),
                media_json,
                comma
            );
        }
        println!("]");
    } else {
        if from_id == 0 {
            println!(
                "=== all messages {} (scanned {} chats; sender is from_name(from_id)) ===",
                hits.len(),
                scanned
            );
        } else {
            println!(
                "=== messages from {} : {} (scanned {} chats) ===",
                from_id,
                hits.len(),
                scanned
            );
        }
        for (peer_id, name) in digest_group_order(&hits) {
            println!();
            println!("[{}]", name);
            for (_, _, from_name, m) in hits.iter().filter(|(id, _, _, _)| *id == peer_id) {
                let who = if from_name.is_empty() {
                    format!("user {}", m.from_id)
                } else {
                    format!("{}({})", from_name, m.from_id)
                };
                println!(
                    "  [{}] {} {} {}",
                    m.real_id,
                    format_ts(m.date_unix),
                    who,
                    display_text(m).replace('\n', " / ")
                );
            }
        }
    }
    Ok(())
}


// ---------------------------------------------------------------------------
// 10c. get — fetch one message
// ---------------------------------------------------------------------------
/// Fetch one message (exact real_id). Returns None if it was deleted or never existed.
/// getHistory: a non-zero offset_id returns only messages with id < offset_id,
/// so offset_id = real_id + 1 and limit = 1 hits that one message.
/// If it was deleted, an older neighbor comes back, real_id does not match, and it is treated as missing.
pub(super) fn fetch_single_message(
    conn: &mut PotatoConnection,
    spec: &str,
    access_hash: u64,
    msg_id: i32,
) -> Result<Option<(types::MessageItem, NameMap)>, String> {
    let offset = if msg_id >= i32::MAX { i32::MAX } else { msg_id + 1 };
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.getHistory").unwrap());
    write_input_peer(&mut w, spec, access_hash)?;
    w.int(offset);
    w.int(0); // offset_date
    w.int(0); // add_offset
    w.int(1); // limit
    w.int(0); w.int(0); w.int(0);
    let raw = conn.invoke(&w.build())?;
    let names = name_map_from_container(&raw);
    let msgs = types::parse_messages_container(&raw)?;
    Ok(msgs.into_iter().find(|m| m.real_id == msg_id as u32).map(|m| (m, names)))
}

pub fn cmd_get(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    msg_id: i32,
    as_json: bool,
) -> Result<(), String> {
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;
    let found = fetch_single_message(conn, &spec, access_hash, msg_id)?;
    let (m, names) = found
        .ok_or_else(|| format!("message #{} does not exist or was deleted ({})", msg_id, spec))?;
    if as_json {
        let from_name = name_of(&names, "user", m.from_id).unwrap_or("");
        let media_json = if m.media.is_empty() {
            "null".to_string()
        } else {
            format!("\"{}\"", json_escape(&m.media))
        };
        println!(
            "{{\"peer\":\"{}\",\"real_id\":{},\"id\":{},\"date\":\"{}\",\"from_id\":{},\"from_name\":\"{}\",\"reply_to\":{},\"fwd_from\":{},\"text\":\"{}\",\"media\":{}}}",
            spec, m.real_id, m.id, format_ts(m.date_unix), m.from_id,
            json_escape(from_name), reply_json(&m), fwd_json(&m), json_escape(&m.text), media_json
        );
    } else {
        println!("=== message #{} @ {} ===", msg_id, spec);
        println!("  date : {}", format_ts(m.date_unix));
        println!("  from : {}{}{}", human_from_id(&names, m.from_id), reply_disp(&m), fwd_disp(&m));
        println!("  media: {}", if m.media.is_empty() { "-".to_string() } else { m.media.clone() });
        println!("  text : {}", m.text.replace('\n', "\n         "));
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// 10d. export — page through a chat and write its history to a file
// ---------------------------------------------------------------------------
pub fn cmd_export(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    out_path: &str,
    fmt: &str,
    max: i32,
    since: Option<u32>,
    until: Option<u32>,
    from_id: Option<u32>,
    as_json: bool,
) -> Result<(), String> {
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;
    let ptype = spec.split_once('_').map(|(t, _)| t).unwrap_or("user");
    let pid = spec.rsplit_once('_').and_then(|(_, i)| i.parse::<u32>().ok()).unwrap_or(0);

    let max = if max <= 0 { 5000usize } else { max as usize };
    let batch = 200;
    let mut all: Vec<types::MessageItem> = Vec::new();
    let mut seen: std::collections::HashSet<u32> = std::collections::HashSet::new();
    let mut names: NameMap = NameMap::new();
    let mut offset_id = 0i32;
    let mut pages = 0u32;
    loop {
        let mut w = TLWriter::new();
        w.ctor(schema::find_ctor("messages.getHistory").unwrap());
        write_input_peer(&mut w, &spec, access_hash)?;
        w.int(offset_id);
        w.int(0); w.int(0); w.int(batch); w.int(0); w.int(0); w.int(0);
        let raw = conn.invoke(&w.build())?;
        for (k, v) in name_map_from_container(&raw) {
            names.insert(k, v);
        }
        let msgs = types::parse_messages_container(&raw)?;
        if msgs.is_empty() {
            break;
        }
        pages += 1;
        // Page-count backstop: if max is useless or the server does not cursor, stop an infinite walk.
        // 2026-11-19: this used to be a hard 200 pages (40k messages), so --max 100000
        // hit the page cap first. The cap now follows max: max/200 + 8, still at least 200 pages.
        let page_cap = ((max as usize) / batch.max(1) as usize + 8).max(200);
        if pages >= page_cap as u32 {
            break;
        }
        // 2026-11-18: this compared the oldest message id with since's unix timestamp.
        // An id (hundreds or millions) is always less than a timestamp (~1.7e9), so
        // it broke on page one and --days could only export one page.
        let oldest_id = msgs.last().map(|m| m.real_id).unwrap_or(0);
        let oldest_date = msgs.last().map(|m| m.date_unix).unwrap_or(0);
        let mut any_new = false;
        for m in msgs {
            // 2026-11-19: any_new used to be set only when a message passed the --from
            // filter. If page one (latest 200) had none from that user, paging
            // stopped and every older message was dropped. any_new now means
            // "this page made progress"; --from does not affect the page decision.
            if seen.insert(m.real_id) {
                any_new = true;
                if let Some(f) = from_id {
                    if m.from_id != f {
                        continue;
                    }
                }
                all.push(m);
            }
        }
        // 2026-11-18: `all.len() >= max` never held (all is the running total, and
        // one page is already 200, so max<200 was never reached). --max did nothing,
        // and --max 0 exported everything. Now: (1) stop once the running total
        // exceeds max; (2) then truncate to exactly max in ascending real_id order.
        if !any_new || all.len() >= max as usize {
            break;
        }
        // Stop early once paging passes the since floor (older messages are out of range). Compare **message dates**.
        if let Some(s) = since {
            if (oldest_date as i64) < s as i64 {
                break;
            }
        }
        offset_id = oldest_id as i32;
        if offset_id <= 0 {
            break;
        }
    }
    if let Some(s) = since { all.retain(|m| m.date_unix >= s); }
    if let Some(u) = until { all.retain(|m| m.date_unix <= u); }
    all.sort_by_key(|m| m.date_unix);
    // --max is the export count cap: keep the **newest** max messages (take newest-first, then sort back to chronological).
    if max > 0 && all.len() > max as usize {
        let keep_from = all.len() - max as usize;
        all.drain(0..keep_from);
    }

    let chat_name = name_of(&names, ptype, pid).map(|x| x.to_string()).unwrap_or_default();
    let first = all.first().map(|m| format_ts(m.date_unix)).unwrap_or_default();
    let last = all.last().map(|m| format_ts(m.date_unix)).unwrap_or_default();

    let mut body = String::new();
    match fmt {
        "json" => {
            body.push_str("[\n");
            for (i, m) in all.iter().enumerate() {
                let comma = if i + 1 < all.len() { "," } else { "" };
                let from_name = name_of(&names, "user", m.from_id).unwrap_or("");
                let media_json = if m.media.is_empty() {
                    "null".to_string()
                } else {
                    format!("\"{}\"", json_escape(&m.media))
                };
                body.push_str(&format!(
                    "  {{\"peer\":\"{}\",\"chat_name\":\"{}\",\"real_id\":{},\"date\":\"{}\",\"from_id\":{},\"from_name\":\"{}\",\"reply_to\":{},\"text\":\"{}\",\"media\":{}}}{}\n",
                    spec, json_escape(&chat_name), m.real_id, format_ts(m.date_unix),
                    m.from_id, json_escape(from_name), reply_json(m), json_escape(&m.text), media_json, comma
                ));
            }
            body.push_str("]\n");
        }
        // JSONL: one object per line, for AI/pipes (jq, python readline), no need to parse the whole file.
        "jsonl" => {
            for m in &all {
                let from_name = name_of(&names, "user", m.from_id).unwrap_or("");
                let media_json = if m.media.is_empty() {
                    "null".to_string()
                } else {
                    format!("\"{}\"", json_escape(&m.media))
                };
                body.push_str(&format!(
                    "{{\"peer\":\"{}\",\"chat_name\":\"{}\",\"real_id\":{},\"date\":\"{}\",\"from_id\":{},\"from_name\":\"{}\",\"reply_to\":{},\"text\":\"{}\",\"media\":{}}}\n",
                    spec, json_escape(&chat_name), m.real_id, format_ts(m.date_unix),
                    m.from_id, json_escape(from_name), reply_json(m), json_escape(&m.text), media_json
                ));
            }
        }
        "md" => {
            body.push_str(&format!(
                "# Potato export {} \"{}\"\n\n- range: {} ~ {}\n- count: {}\n\n",
                spec, chat_name, first, last, all.len()
            ));
            for m in &all {
                body.push_str(&format!(
                    "### #{} {} from:{}{}\n\n{}\n\n",
                    m.real_id,
                    format_ts(m.date_unix),
                    human_from_id(&names, m.from_id),
                    reply_disp(m),
                    display_text(m)
                ));
            }
        }
        _ => {
            body.push_str(&format!(
                "=== export {} \"{}\" ===\nrange: {} ~ {}\ncount: {}\n\n",
                spec, chat_name, first, last, all.len()
            ));
            for m in &all {
                body.push_str(&format!(
                    "[{}] {} from:{}{}\n    {}\n\n",
                    m.real_id,
                    format_ts(m.date_unix),
                    human_from_id(&names, m.from_id),
                    reply_disp(m),
                    display_text(m).replace('\n', "\n    ")
                ));
            }
        }
    }
    fs::write(out_path, body.as_bytes()).map_err(|e| format!("failed to write '{}': {}", out_path, e))?;

    if as_json {
        println!(
            "{{\"status\":\"exported\",\"peer\":\"{}\",\"chat_name\":\"{}\",\"count\":{},\"range\":\"{} ~ {}\",\"out\":\"{}\"}}",
            spec, json_escape(&chat_name), all.len(), first, last, json_escape(out_path)
        );
    } else {
        println!("exported {} ({} ~ {}) -> {}", all.len(), first, last, out_path);
    }
    Ok(())
}


// ---------------------------------------------------------------------------
// 13. search — search message text in one chat
// ---------------------------------------------------------------------------
pub fn cmd_search(
    conn: &mut PotatoConnection,
    peer_arg: Option<&str>,
    query: &str,
    limit: i32,
    from_arg: Option<&str>,
    offset_id: i32,
    as_json: bool,
) -> Result<(), String> {
    // With --peer, search that chat (messages.search).
    // Without it, search globally (messages.searchGlobal#9E3CACB0).
    //
    // messages.search's from_id is flags bit0, placed after q and before filter.
    // Local filter: the server does not support from_id, so filter after the
    // results come back (the scope string must live until after parsing).
    // 2026-11-19: --from is resolved before both branches. A global search (no
    // --peer) used to **silently ignore** --from, so the user thought it filtered.
    let mut from_uid: Option<u32> = None;
    if let Some(f) = from_arg {
        let (fspec, _) = resolve_or_name(conn, f)?;
        let id_part = fspec.rsplit('_').next().unwrap_or("");
        from_uid = Some(id_part.parse::<u32>().map_err(|_| {
            format!("--from must resolve to exactly one user; '{}' has no numeric id", fspec)
        })?);
    }
    let (raw, scope) = match peer_arg {
        Some(p) => {
            let (spec, access_hash) = resolve_or_name(conn, p)?;
            // The server ignores from_id on messages.search (different from_id values
            // return the same result), so the request omits from_id and the results
            // are filtered locally. Ask for more (limit*4) to offset what the filter drops.
            let fetch_limit = if from_uid.is_some() {
                // 2026-11-19: this was (limit*4).clamp(limit, 100). clamp panics when
                // min>max (main allows --limit up to 1000, so 200 crashed).
                // Same meaning (fetch 4x to offset the local filter) without the panic.
                (limit.saturating_mul(4)).min(100).max(limit)
            } else {
                limit
            };

            let mut w = TLWriter::new();
            w.ctor(schema::find_ctor("messages.search").unwrap());
            w.int(0);                       // flags (no from_id)
            write_input_peer(&mut w, &spec, access_hash)?;
            w.string(query);                // q
            w.ctor(0x57E2F66C);             // inputMessagesFilterEmpty#57E2F66C
            w.int(0);                       // min_date
            w.int(0);                       // max_date
            w.int(offset_id);               // offset_id (2026-11-19: --offset-id pages backward)
            w.int(0);                       // add_offset
            w.int(fetch_limit);             // limit
            w.int(0);                       // max_id
            w.int(0);                       // min_id
            let scope = match (&from_arg, from_uid) {
                (Some(f), Some(uid)) => format!("{} from {} (uid {}, local filter)", spec, f, uid),
                _ => spec,
            };
            (conn.invoke(&w.build())?, scope)
        }
        None => {
            // messages.searchGlobal#9E3CACB0: q:string | offset_date:int
            //                                | offset_peer:InputPeer | offset_id:int | limit:int
            let mut w = TLWriter::new();
            w.ctor(schema::find_ctor("messages.searchGlobal").unwrap());
            w.string(query);
            w.int(0);                       // offset_date
            w.ctor(0x7DA07EC9);             // offset_peer = inputPeerSelf
            w.int(offset_id);               // offset_id (2026-11-19: --offset-id pages backward)
            w.int(limit);                   // limit
            let scope = if from_uid.is_some() {
                format!("all chats (from {}, local filter)", from_arg.unwrap_or(""))
            } else {
                "all chats".to_string()
            };
            (conn.invoke(&w.build())?, scope)
        }
    };

    let mut msgs = types::parse_messages_container(&raw)?;
    let names = name_map_from_container(&raw);

    // Local filter (the server ignores from_id): truncate to the requested count.
    if let Some(uid) = from_uid {
        msgs.retain(|m| m.from_id == uid);
        msgs.truncate(limit.max(1) as usize);
    }

    if as_json {
        println!("[");
        for (i, m) in msgs.iter().enumerate() {
            let comma = if i + 1 < msgs.len() { "," } else { "" };
            let media_json = if m.media.is_empty() {
                "null".to_string()
            } else {
                format!("\"{}\"", json_escape(&m.media))
            };
            let from_name = name_of(&names, "user", m.from_id).unwrap_or("");
            let chat_name = name_of(&names, m.peer.ptype, m.peer.id).unwrap_or("");
            println!(
                "  {{\"real_id\":{},\"date\":\"{}\",\"peer\":\"{}_{}\",\"chat_name\":\"{}\",\"from_id\":{},\"from_name\":\"{}\",\"reply_to\":{},\"fwd_from\":{},\"text\":\"{}\",\"media\":{}}}{}",
                m.real_id, format_ts(m.date_unix), m.peer.ptype, m.peer.id,
                json_escape(chat_name), m.from_id, json_escape(from_name),
                reply_json(m), fwd_json(m), json_escape(&m.text), media_json, comma
            );
        }
        println!("]");
    } else {
        println!("=== in {} search {:?} — {} hit(s) ===", scope, query, msgs.len());
        if msgs.is_empty() {
            println!("  (no matching messages)");
        }
        for m in &msgs {
            let chat_disp = match name_of(&names, m.peer.ptype, m.peer.id) {
                Some(n) => format!("{}_{} \"{}\"", m.peer.ptype, m.peer.id, n),
                None => format!("{}_{}", m.peer.ptype, m.peer.id),
            };
            println!("[{}] {}  {}  from:{}{}{}", m.real_id, format_ts(m.date_unix),
                     chat_disp, human_from_id(&names, m.from_id), reply_disp(m), fwd_disp(m));
            println!("    {}", display_text(m).replace('\n', "\n    "));
            println!();
        }
        if let Some(oldest) = msgs.last() {
            println!("(search further back: add --offset-id {})", oldest.real_id);
        }
    }
    Ok(())
}


// ---------------------------------------------------------------------------
// 7x. cgm — channels.getMessages diagnostic (raw message object, check whether ah is redacted)
// ---------------------------------------------------------------------------
pub fn cmd_cgm(
    conn: &mut PotatoConnection,
    channel_id: u32,
    channel_ah: u64,
    ids: &[i32],
) -> Result<(), String> {
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("channels.getMessages").unwrap());
    // InputChannel: ctor | id:int | access_hash:long
    w.ctor(0xAFEB712E);
    w.int(channel_id as i32);
    w.ulong(channel_ah);
    // Vector<int>
    w.ctor(types::C_VECTOR);
    w.int(ids.len() as i32);
    for id in ids {
        w.int(*id);
    }
    let raw = conn.invoke(&w.build())?;
    if raw.len() < 4 {
        return Err(format!("channels.getMessages response too short ({} bytes)", raw.len()));
    }
    println!("resp {} bytes, ctor=0x{:08X}", raw.len(),
        u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]]));
    // hex dump of the first 200 bytes
    for chunk_start in (0..raw.len().min(400)).step_by(16) {
        let end = (chunk_start + 16).min(raw.len());
        let hexs: String = raw[chunk_start..end].iter().map(|b| format!("{:02x} ", b)).collect();
        println!("  {:04x}  {}", chunk_start, hexs);
    }
    Ok(())
}

