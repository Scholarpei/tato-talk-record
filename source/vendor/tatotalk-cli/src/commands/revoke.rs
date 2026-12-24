use std::fs;
use std::time::{SystemTime, UNIX_EPOCH};

use crate::schema;
use crate::tl::TLWriter;
use crate::transport::PotatoConnection;
use crate::types;

#[allow(unused_imports)]
use super::*;

// ---------------------------------------------------------------------------
// 10h. revoke — anti-revoke / edit comparison (local log vs server state; see docs/06-msglog-antirevoke.md)
// ---------------------------------------------------------------------------

/// Dialog snapshot (dialogs + access_hash map + name map). Shared by revoke --all, the daemon sweep, and watch --all.
pub fn dialog_snapshot(
    conn: &mut PotatoConnection,
) -> Result<
    (
        Vec<types::DialogItem>,
        std::collections::HashMap<(&'static str, u32), u64>,
        std::collections::HashMap<(&'static str, u32), String>,
    ),
    String,
> {
    let raw = conn.invoke(&build_get_dialogs_req(100))?;
    let (items, entities) = types::parse_dialogs_full(&raw)?;
    let mut ah = std::collections::HashMap::new();
    let mut nm = std::collections::HashMap::new();
    for e in entities {
        ah.insert((e.ptype, e.id), e.access_hash);
        nm.insert((e.ptype, e.id), e.name);
    }
    Ok((items, ah, nm))
}

/// Chats that have a local log (only chats that have been seen can be judged for revoke/edit).
pub fn logged_peers() -> Vec<String> {
    let dir = match msglog_dir() {
        Some(d) => d,
        None => return Vec::new(),
    };
    let mut out: Vec<String> = Vec::new();
    if let Ok(rd) = fs::read_dir(&dir) {
        for e in rd.flatten() {
            let p = e.path();
            if p.extension().map(|x| x == "jsonl").unwrap_or(false) {
                if let Some(stem) = p.file_stem().and_then(|s| s.to_str()) {
                    out.push(stem.to_string());
                }
            }
        }
    }
    out.sort();
    out
}

/// Revoke/edit event (written by the daemon sweep, read by the events command).
#[derive(Debug, Clone)]
pub struct RevokeEvent {
    pub ts: String,
    pub event: String, // revoked | edited
    pub peer: String,
    pub chat: String,
    pub real_id: u32,
    pub from_id: u32,
    pub text: String,
    pub new_text: String,
}

/// Event file path: <data_dir>/events.jsonl
pub fn events_path() -> Option<std::path::PathBuf> {
    crate::config::data_dir().map(|p| p.join("events.jsonl"))
}

/// Read every event (newest last).
pub fn read_events() -> Vec<RevokeEvent> {
    let path = match events_path() {
        Some(p) => p,
        None => return Vec::new(),
    };
    let content = match fs::read_to_string(&path) {
        Ok(c) => c,
        Err(_) => return Vec::new(),
    };
    let mut out = Vec::new();
    for line in content.lines() {
        if line.trim().is_empty() {
            continue;
        }
        let get = |k: &str| -> Option<String> {
            let pat = format!("\"{}\":", k);
            let start = line.find(&pat)? + pat.len();
            let rest = line[start..].trim_start();
            let rest = rest.strip_prefix('"')?;
            let mut esc = false;
            for (i, c) in rest.char_indices() {
                if esc {
                    esc = false;
                    continue;
                }
                match c {
                    '\\' => esc = true,
                    '"' => return Some(rest[..i].to_string()),
                    _ => {}
                }
            }
            None
        };
        let num = |k: &str| -> Option<u32> {
            let pat = format!("\"{}\":", k);
            let start = line.find(&pat)? + pat.len();
            let rest = line[start..].trim_start();
            let end = rest.find(|c: char| !c.is_ascii_digit()).unwrap_or(rest.len());
            rest[..end].parse().ok()
        };
        let event = match get("event") {
            Some(v) => v,
            None => continue,
        };
        out.push(RevokeEvent {
            ts: get("ts").unwrap_or_default(),
            event,
            peer: get("peer").unwrap_or_default(),
            chat: get("chat").unwrap_or_default(),
            real_id: num("real_id").unwrap_or(0),
            from_id: num("from_id").unwrap_or(0),
            text: json_unescape(&get("text").unwrap_or_default()),
            new_text: json_unescape(&get("new_text").unwrap_or_default()),
        });
    }
    out
}

/// Append one event (append-only).
pub fn append_event(ev: &RevokeEvent) -> Result<(), String> {
    let path = events_path().ok_or("cannot locate data directory (set TATOTALK_HOME)")?;
    if let Some(dir) = path.parent() {
        fs::create_dir_all(dir).map_err(|e| format!("failed to create directory: {}", e))?;
    }
    let line = format!(
        "{{\"ts\":\"{}\",\"event\":\"{}\",\"peer\":\"{}\",\"chat\":\"{}\",\"real_id\":{},\"from_id\":{},\"text\":\"{}\",\"new_text\":\"{}\"}}\n",
        ev.ts,
        ev.event,
        json_escape(&ev.peer),
        json_escape(&ev.chat),
        ev.real_id,
        ev.from_id,
        json_escape(&ev.text),
        json_escape(&ev.new_text)
    );
    use std::io::Write as _;
    let mut f = fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(&path)
        .map_err(|e| format!("failed to open event file: {}", e))?;
    f.write_all(line.as_bytes())
        .map_err(|e| format!("failed to write event: {}", e))
}

/// Live feed entry for watched users (appended by the daemon for `--watch-ids`, so a local script can read it immediately).
#[derive(Debug, Clone)]
pub struct FeedEntry {
    pub ts: String,
    pub peer: String,
    pub chat: String,
    pub real_id: u32,
    pub from_id: u32,
    pub from_name: String,
    pub date_unix: u32,
    pub text: String,
    pub media: String,
}

/// <data_dir>/<feed_filename>
pub fn feed_path() -> Option<std::path::PathBuf> {
    crate::config::data_dir().map(|p| p.join(&crate::config::profile().feed_filename))
}

/// Append one watched-user message (append-only).
pub fn append_feed(
    spec: &str,
    chat: &str,
    from_name: &str,
    m: &types::MessageItem,
) -> Result<(), String> {
    let path = feed_path().ok_or("cannot locate data directory (set TATOTALK_HOME)")?;
    if let Some(dir) = path.parent() {
        fs::create_dir_all(dir).map_err(|e| format!("failed to create directory: {}", e))?;
    }
    let line = format!(
        "{{\"ts\":\"{}\",\"peer\":\"{}\",\"chat\":\"{}\",\"real_id\":{},\"from_id\":{},\"from_name\":\"{}\",\"date_unix\":{},\"text\":\"{}\",\"media\":\"{}\"}}\n",
        format_ts(
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_secs() as u32
        ),
        json_escape(spec),
        json_escape(chat),
        m.real_id,
        m.from_id,
        json_escape(from_name),
        m.date_unix,
        json_escape(&m.text),
        json_escape(&m.media)
    );
    use std::io::Write as _;
    let mut f = fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(&path)
        .map_err(|e| format!("failed to open feed: {}", e))?;
    f.write_all(line.as_bytes())
        .map_err(|e| format!("failed to write feed: {}", e))
}

/// Parse one feed JSON line (tolerates a space in `": "`; missing fields return None).
pub fn parse_feed_line(line: &str) -> Option<FeedEntry> {
    let get = |k: &str| -> Option<String> {
        let pat = format!("\"{}\":", k);
        let start = line.find(&pat)? + pat.len();
        let rest = line[start..].trim_start();
        let rest = rest.strip_prefix('"')?;
        let mut esc = false;
        for (i, c) in rest.char_indices() {
            if esc {
                esc = false;
                continue;
            }
            match c {
                '\\' => esc = true,
                '"' => return Some(json_unescape(&rest[..i])),
                _ => {}
            }
        }
        None
    };
    let num = |k: &str| -> Option<u32> {
        let pat = format!("\"{}\":", k);
        let start = line.find(&pat)? + pat.len();
        let rest = line[start..].trim_start();
        let end = rest.find(|c: char| !c.is_ascii_digit()).unwrap_or(rest.len());
        rest[..end].parse().ok()
    };
    if num("real_id").is_none() {
        return None;
    }
    Some(FeedEntry {
        ts: get("ts").unwrap_or_default(),
        peer: get("peer").unwrap_or_default(),
        chat: get("chat").unwrap_or_default(),
        real_id: num("real_id").unwrap_or(0),
        from_id: num("from_id").unwrap_or(0),
        from_name: get("from_name").unwrap_or_default(),
        date_unix: num("date_unix").unwrap_or(0),
        text: get("text").unwrap_or_default(),
        media: get("media").unwrap_or_default(),
    })
}

/// Read every watched-user message (newest last).
pub fn read_feed() -> Vec<FeedEntry> {
    let path = match feed_path() {
        Some(p) => p,
        None => return Vec::new(),
    };
    let content = match fs::read_to_string(&path) {
        Ok(c) => c,
        Err(_) => return Vec::new(),
    };
    content.lines().filter_map(parse_feed_line).collect()
}

/// feed — show messages the daemon captured live for the watched senders (local file, no network).
pub fn cmd_feed(
    last: usize,
    since_ts: Option<u32>,
    as_json: bool,
) -> Result<(), String> {
    let mut evs = read_feed();
    if let Some(t) = since_ts {
        evs.retain(|e| e.date_unix >= t);
    }
    if last > 0 && evs.len() > last {
        evs = evs.split_off(evs.len() - last);
    }
    if as_json {
        println!(
            "{{\"count\":{},\"items\":[{}]}}",
            evs.len(),
            evs.iter()
                .map(|e| format!(
                    "{{\"ts\":\"{}\",\"peer\":\"{}\",\"chat\":\"{}\",\"real_id\":{},\"from_id\":{},\"from_name\":\"{}\",\"date_unix\":{},\"text\":\"{}\",\"media\":\"{}\"}}",
                    json_escape(&e.ts), json_escape(&e.peer), json_escape(&e.chat),
                    e.real_id, e.from_id, json_escape(&e.from_name), e.date_unix,
                    json_escape(&e.text), json_escape(&e.media)
                ))
                .collect::<Vec<_>>()
                .join(",")
        );
    } else if evs.is_empty() {
        println!("live feed is empty (daemon captured no matching messages, or --watch-ids is unset)");
    } else {
        println!("=== live feed {} (captured locally by daemon) ===", evs.len());
        for e in &evs {
            println!(
                "[{}] {} <{}>{}",
                e.real_id,
                format_ts(e.date_unix),
                e.chat,
                if e.media.is_empty() { String::new() } else { e.media.clone() }
            );
            println!("    {}", e.text.replace('\n', "\n    "));
        }
    }
    Ok(())
}

/// Parse a peer spec like "channel_20000001" into (ptype, id).
pub fn parse_peer_spec(spec: &str) -> Option<(&'static str, u32)> {
    let (ptype, id_s) = spec.split_once('_')?;
    let id: u32 = id_s.parse().ok()?;
    let ptype: &'static str = match ptype {
        "channel" => "channel",
        "chat" => "chat",
        "user" => "user",
        _ => return None,
    };
    Some((ptype, id))
}

/// Daemon sweep: detect revokes/edits and append them to events.jsonl (the last step of passive anti-revoke).
/// Only chats with a local log are scanned. Each (peer, real_id, event) is recorded once.
pub(super) fn sweep_revoke_events(conn: &mut PotatoConnection, limit: i32) -> Result<usize, String> {
    let peers = logged_peers();
    if peers.is_empty() {
        return Ok(0);
    }
    let (_items, ah_map, nm_map) = dialog_snapshot(conn)?;
    let mut seen: std::collections::HashSet<String> = read_events()
        .iter()
        .map(|e| format!("{}|{}|{}", e.peer, e.real_id, e.event))
        .collect();
    let now_ts = format_ts(
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_secs() as u32,
    );
    let mut added = 0usize;
    for spec in &peers {
        let (ptype, id) = match parse_peer_spec(spec) {
            Some(v) => v,
            None => continue,
        };
        let a = match ah_map.get(&(ptype, id)).copied() {
            Some(v) if v != 0 || ptype == "chat" => v,
            _ if ptype == "chat" => 0,
            _ => continue,
        };
        let mut w = TLWriter::new();
        w.ctor(schema::find_ctor("messages.getHistory").unwrap());
        if write_input_peer(&mut w, spec, a).is_err() {
            continue;
        }
        w.int(0);
        w.int(0);
        w.int(0);
        w.int(limit);
        w.int(0);
        w.int(0);
        w.int(0);
        let raw = match conn.invoke(&w.build()) {
            Ok(v) => v,
            Err(_) => continue,
        };
        let msgs = match types::parse_messages_container(&raw) {
            Ok(v) => v,
            Err(_) => continue,
        };
        let log = match read_peer_log(spec) {
            Ok(l) => l,
            Err(_) => continue,
        };
        let floor = msgs.iter().map(|m| m.real_id).min().unwrap_or(0);
        let cmp = compare_window(&log, &msgs, floor);
        let chat = nm_map.get(&(ptype, id)).cloned().unwrap_or_default();
        for e in cmp.revoked {
            let key = format!("{}|{}|revoked", spec, e.real_id);
            if seen.insert(key) {
                let _ = append_event(&RevokeEvent {
                    ts: now_ts.clone(),
                    event: "revoked".to_string(),
                    peer: spec.clone(),
                    chat: chat.clone(),
                    real_id: e.real_id,
                    from_id: e.from_id,
                    text: e.text.clone(),
                    new_text: String::new(),
                });
                added += 1;
            }
        }
        for (e, cur) in cmp.edited {
            let key = format!("{}|{}|edited", spec, e.real_id);
            if seen.insert(key) {
                let _ = append_event(&RevokeEvent {
                    ts: now_ts.clone(),
                    event: "edited".to_string(),
                    peer: spec.clone(),
                    chat: chat.clone(),
                    real_id: e.real_id,
                    from_id: e.from_id,
                    text: e.text.clone(),
                    new_text: cur.text.clone(),
                });
                added += 1;
            }
        }
    }
    Ok(added)
}

/// revoke --all: compare revokes/edits across every chat that has a local log.
/// Only logged chats are scanned (ones the daemon has seen). A chat with no log
/// cannot be judged, so the request count tracks the logged-chat count (usually
/// a handful) rather than all 30+ dialogs.
fn cmd_revoke_all(conn: &mut PotatoConnection, limit: i32, as_json: bool) -> Result<(), String> {
    let peers = logged_peers();
    if peers.is_empty() {
        if as_json {
            println!("{{\"status\":\"empty\",\"peers\":0,\"revoked_count\":0,\"edited_count\":0}}");
        } else {
            println!("no local log (daemon has not captured messages yet) — run `{} daemon` first", crate::config::profile().bin_name);
        }
        return Ok(());
    }
    let (_items, ah_map, nm_map) = dialog_snapshot(conn)?;

    struct Hit {
        peer: String,
        chat: String,
        real_id: u32,
        from_id: u32,
        date: String,
        versions: usize,
        text: String,
        new_text: String,
    }
    let mut revoked: Vec<Hit> = Vec::new();
    let mut edited: Vec<Hit> = Vec::new();
    let mut healed_total = 0usize;
    let mut scanned = 0usize;
    let mut skipped: Vec<String> = Vec::new();

    for spec in &peers {
        // spec looks like channel_20000001 / user_10000001 / chat_123
        let (ptype, id_s) = match spec.split_once('_') {
            Some(v) => v,
            None => {
                skipped.push(format!("{}: malformed name", spec));
                continue;
            }
        };
        let id: u32 = match id_s.parse() {
            Ok(v) => v,
            Err(_) => {
                skipped.push(format!("{}: failed to parse id", spec));
                continue;
            }
        };
        let ptype: &'static str = match ptype {
            "channel" => "channel",
            "chat" => "chat",
            "user" => "user",
            _ => {
                skipped.push(format!("{}: unknown peer type", spec));
                continue;
            }
        };
        let a = match ah_map.get(&(ptype, id)).copied() {
            Some(v) if v != 0 || ptype == "chat" => v,
            _ if ptype == "chat" => 0,
            _ => {
                skipped.push(format!("{}: no access_hash (chat is no longer visible)", spec));
                continue;
            }
        };
        let mut w = TLWriter::new();
        w.ctor(schema::find_ctor("messages.getHistory").unwrap());
        if write_input_peer(&mut w, spec, a).is_err() {
            skipped.push(format!("{}: failed to write peer", spec));
            continue;
        }
        w.int(0);
        w.int(0);
        w.int(0);
        w.int(limit);
        w.int(0);
        w.int(0);
        w.int(0);
        let raw = match conn.invoke(&w.build()) {
            Ok(v) => v,
            Err(e) => {
                skipped.push(format!("{}: {}", spec, e));
                continue;
            }
        };
        let msgs = match types::parse_messages_container(&raw) {
            Ok(v) => v,
            Err(e) => {
                skipped.push(format!("{}: parse failed {}", spec, e));
                continue;
            }
        };
        scanned += 1;
        let log = match read_peer_log(spec) {
            Ok(l) => l,
            Err(_) => continue,
        };
        for m in &msgs {
            if !log.contains_key(&m.real_id) && log_message(spec, m).is_ok() {
                healed_total += 1;
            }
        }
        let floor = msgs.iter().map(|m| m.real_id).min().unwrap_or(0);
        let cmp = compare_window(&log, &msgs, floor);
        let chat = nm_map.get(&(ptype, id)).cloned().unwrap_or_default();
        for e in cmp.revoked {
            revoked.push(Hit {
                peer: spec.clone(),
                chat: chat.clone(),
                real_id: e.real_id,
                from_id: e.from_id,
                date: format_ts(e.date),
                versions: e.versions,
                text: e.text.clone(),
                new_text: String::new(),
            });
        }
        for (e, cur) in cmp.edited {
            edited.push(Hit {
                peer: spec.clone(),
                chat: chat.clone(),
                real_id: e.real_id,
                from_id: e.from_id,
                date: format_ts(e.date),
                versions: e.versions,
                text: e.text.clone(),
                new_text: cur.text.clone(),
            });
        }
    }

    let hit_json = |h: &Hit| {
        format!(
            "{{\"peer\":\"{}\",\"chat\":\"{}\",\"real_id\":{},\"from_id\":{},\"date\":\"{}\",\"versions\":{},\"text\":\"{}\",\"new_text\":\"{}\"}}",
            json_escape(&h.peer),
            json_escape(&h.chat),
            h.real_id,
            h.from_id,
            h.date,
            h.versions,
            json_escape(&h.text),
            json_escape(&h.new_text)
        )
    };
    if as_json {
        println!(
            "{{\"peers_scanned\":{},\"healed\":{},\"revoked_count\":{},\"edited_count\":{},\"skipped\":[{}],\"revoked\":[{}],\"edited\":[{}]}}",
            scanned,
            healed_total,
            revoked.len(),
            edited.len(),
            skipped.iter().map(|s| format!("\"{}\"", json_escape(s))).collect::<Vec<_>>().join(","),
            revoked.iter().map(&hit_json).collect::<Vec<_>>().join(","),
            edited.iter().map(&hit_json).collect::<Vec<_>>().join(",")
        );
    } else {
        println!(
            "=== anti-revoke across chats (scanned {} logged chats, healed {} this run) ===",
            scanned, healed_total
        );
        if revoked.is_empty() && edited.is_empty() {
            println!("no revokes, no edits");
        }
        for h in &revoked {
            println!(
                "  [revoked] {} #{} {} from:{} {}",
                h.chat, h.real_id, h.date, h.from_id, h.text.replace('\n', " / ")
            );
        }
        for h in &edited {
            println!(
                "  [edited] {} #{} {} from:{}",
                h.chat, h.real_id, h.date, h.from_id
            );
            println!("     original: {}", h.text.replace('\n', " / "));
            println!("     current: {}", h.new_text.replace('\n', " / "));
        }
        if !skipped.is_empty() {
            println!("(skipped {} chats: {})", skipped.len(), skipped.join("; "));
        }
    }
    Ok(())
}

/// events — show revoke/edit events the daemon sweep found.
pub fn cmd_events(peer_filter: Option<&str>, last: usize, as_json: bool) -> Result<(), String> {
    let mut evs = read_events();
    if let Some(p) = peer_filter {
        evs.retain(|e| e.peer == p || e.chat == p);
    }
    if last > 0 && evs.len() > last {
        evs = evs.split_off(evs.len() - last);
    }
    if as_json {
        println!(
            "{{\"count\":{},\"events\":[{}]}}",
            evs.len(),
            evs.iter()
                .map(|e| format!(
                    "{{\"ts\":\"{}\",\"event\":\"{}\",\"peer\":\"{}\",\"chat\":\"{}\",\"real_id\":{},\"from_id\":{},\"text\":\"{}\",\"new_text\":\"{}\"}}",
                    json_escape(&e.ts), json_escape(&e.event), json_escape(&e.peer), json_escape(&e.chat),
                    e.real_id, e.from_id, json_escape(&e.text), json_escape(&e.new_text)
                ))
                .collect::<Vec<_>>()
                .join(",")
        );
    } else if evs.is_empty() {
        println!("no revoke/edit events (daemon sweep found none, or it has not been running)");
    } else {
        println!("=== revoke/edit events ({}) ===", evs.len());
        for e in &evs {
            let kind = if e.event == "revoked" { "revoked" } else { "edited" };
            println!(
                "  [{}] {} {} #{} from:{}",
                kind, e.ts, e.chat, e.real_id, e.from_id
            );
            println!("     {}", e.text.replace('\n', " / "));
            if e.event == "edited" && !e.new_text.is_empty() {
                println!("     current: {}", e.new_text.replace('\n', " / "));
            }
        }
    }
    Ok(())
}

/// Window comparison result (the `revoke` command and the daemon sweep share one implementation).
pub struct CompareResult<'a> {
    pub revoked: Vec<&'a LogEntry>,
    pub edited: Vec<(&'a LogEntry, &'a types::MessageItem)>,
}

/// Compare the local log with the server window (**one implementation**; both revoke and the daemon sweep use it).
/// Only log entries with `real_id >= window_floor` are judged. Outside the window a
/// revoke cannot be told apart from aging out of the window, so those entries are skipped.
pub fn compare_window<'a>(
    log: &'a std::collections::HashMap<u32, LogEntry>,
    msgs: &'a [types::MessageItem],
    window_floor: u32,
) -> CompareResult<'a> {
    let mut revoked: Vec<&LogEntry> = Vec::new();
    let mut edited: Vec<(&LogEntry, &types::MessageItem)> = Vec::new();
    for (id, entry) in log {
        if *id < window_floor {
            continue;
        }
        match msgs.iter().find(|m| m.real_id == *id) {
            None => revoked.push(entry),
            Some(cur) => {
                if cur.text.trim() != entry.text.trim() {
                    edited.push((entry, cur));
                }
            }
        }
    }
    revoked.sort_by_key(|e| std::cmp::Reverse(e.real_id));
    edited.sort_by_key(|(e, _)| std::cmp::Reverse(e.real_id));
    CompareResult { revoked, edited }
}

pub fn cmd_revoke(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    limit: i32,
    all_peers: bool,
    as_json: bool,
) -> Result<(), String> {
    if all_peers {
        return cmd_revoke_all(conn, limit, as_json);
    }
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;

    // 1. Server state (latest `limit` messages).
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.getHistory").unwrap());
    write_input_peer(&mut w, &spec, access_hash)?;
    w.int(0); w.int(0); w.int(0); w.int(limit);
    w.int(0); w.int(0); w.int(0);
    let raw = conn.invoke(&w.build())?;
    let msgs = types::parse_messages_container(&raw)?;
    let names = name_map_from_container(&raw);
    let window_floor = msgs.iter().map(|m| m.real_id).min().unwrap_or(0);

    // 2. Local log (aggregated by real_id; the latest version wins).
    let log = read_peer_log(&spec)?;

    // 3. Heal: in the window but missing from the log -> append it (the next compare then has a baseline).
    let mut healed = 0usize;
    for m in &msgs {
        if !log.contains_key(&m.real_id) {
            if log_message(&spec, m).is_ok() {
                healed += 1;
            }
        }
    }

    // 4. Compare via the shared judge (same implementation as the daemon sweep).
    let cmp = compare_window(&log, &msgs, window_floor);
    let revoked = cmp.revoked;
    let edited = cmp.edited;

    // 5. Output.
    if as_json {
        println!(
            "{{\"peer\":\"{}\",\"window_floor\":{},\"log_entries\":{},\"healed\":{},\"revoked_count\":{},\"edited_count\":{},\"revoked\":[{}],\"edited\":[{}]}}",
            spec,
            window_floor,
            log.len(),
            healed,
            revoked.len(),
            edited.len(),
            revoked
                .iter()
                .map(|e| format!(
                    "{{\"real_id\":{},\"date\":\"{}\",\"from_id\":{},\"versions\":{},\"text\":\"{}\"}}",
                    e.real_id, format_ts(e.date), e.from_id, e.versions, json_escape(&e.text)
                ))
                .collect::<Vec<_>>()
                .join(","),
            edited
                .iter()
                .map(|(e, cur)| format!(
                    "{{\"real_id\":{},\"from_id\":{},\"versions\":{},\"old_text\":\"{}\",\"new_text\":\"{}\"}}",
                    e.real_id, e.from_id, e.versions, json_escape(&e.text), json_escape(&cur.text)
                ))
                .collect::<Vec<_>>()
                .join(",")
        );
    } else {
        println!(
            "=== anti-revoke {} (local log {} / server latest {}) ===",
            spec,
            log.len(),
            msgs.len()
        );
        println!(
            "window: real_id >= {} (entries outside the window are not judged; a revoke cannot be told from aging out); healed {} this run",
            window_floor, healed
        );
        if revoked.is_empty() && edited.is_empty() {
            println!("no revokes, no edits (inside the compared window)");
        }
        if !revoked.is_empty() {
            println!("revoked {} (text is from the local cache; the server no longer has it):", revoked.len());
            for e in &revoked {
                let edited_note = if e.versions > 1 {
                    format!(", edited {} time(s) before", e.versions - 1)
                } else {
                    String::new()
                };
                println!(
                    "  [{}] {} from:{}{}  {}",
                    e.real_id,
                    format_ts(e.date),
                    human_from_id(&names, e.from_id),
                    edited_note,
                    e.text.replace('\n', " / ")
                );
            }
        }
        if !edited.is_empty() {
            println!("edited {} (original text is from the local cache):", edited.len());
            for (e, cur) in &edited {
                println!("  [{}] from:{}", e.real_id, human_from_id(&names, e.from_id));
                println!("    original: {}", e.text.replace('\n', " / "));
                println!("    current: {}", cur.text.replace('\n', " / "));
            }
        }
        println!("(limit: a message that was never logged cannot be recovered after revoke — the server keeps no body)");
    }
    Ok(())
}

