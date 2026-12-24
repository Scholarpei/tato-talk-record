use std::time::{SystemTime, UNIX_EPOCH};

use crate::schema;
use crate::tl::TLWriter;
use crate::transport::PotatoConnection;
use crate::types;

#[allow(unused_imports)]
use super::*;

// ---------------------------------------------------------------------------
// 11. watch — poll for new messages
// ---------------------------------------------------------------------------
pub fn cmd_watch(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    limit: i32,
    interval_secs: f64,
    timeout_secs: f64,
    from_filter: Option<u32>,
    watch_all: bool,
    log_enabled: bool,
    as_json: bool,
) -> Result<(), String> {
    if watch_all {
        return cmd_watch_all(conn, limit, interval_secs, timeout_secs, from_filter, log_enabled, as_json);
    }
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;

    fn fetch(
        conn: &mut PotatoConnection,
        spec: &str,
        ah: u64,
        limit: i32,
    ) -> Result<(Vec<types::MessageItem>, NameMap), String> {
        let mut w = TLWriter::new();
        w.ctor(schema::find_ctor("messages.getHistory").unwrap());
        write_input_peer(&mut w, spec, ah)?;
        w.int(0); w.int(0); w.int(0); w.int(limit);
        w.int(0); w.int(0); w.int(0);
        let raw = conn.invoke(&w.build())?;
        let names = name_map_from_container(&raw);
        let msgs = types::parse_messages_container(&raw)?;
        Ok((msgs, names))
    }

    // Anti-revoke / edit tracking; design in docs/06-msglog-antirevoke.md:
    // The old composite key (id,date,text64,len) treated an edit as a new message and hid the original text.
    // Aggregate by real_id: a new id is a new message; the same id with changed text is an edit (old -> new);
    // present in the previous window but missing from this one is a suspected revoke (with the last known content).
    // --log: a new message writes version 1; an edit appends a new version (append-only history).
    let mut known_ids: std::collections::HashMap<u32, String> = std::collections::HashMap::new();
    let mut prev_window: Option<(
        std::collections::HashSet<u32>,
        std::collections::HashMap<u32, types::MessageItem>,
    )> = None;
    let mut seeded = false;
    let mut first_seed = true;
    match fetch(conn, &spec, access_hash, limit) {
        Ok((msgs, _)) => {
            for m in &msgs {
                known_ids.insert(m.real_id, m.text.clone());
                if log_enabled && first_seed {
                    let _ = log_message(&spec, m);
                }
            }
            first_seed = false;
            seeded = true;
        }
        Err(e) => {
            if !as_json {
                eprintln!("seed failed: {} (will retry inside the loop)", e);
            }
        }
    }

    // JSON mode still needs a startup header — otherwise a caller cannot tell that watching has started
    // and may treat the blank output as a command that never ran.
    if as_json {
        println!(
            "{{\"event\":\"watching\",\"peer\":\"{}\",\"seeded\":{},\"interval\":{},\"timeout\":{},\"from\":{}}}",
            spec,
            known_ids.len(),
            interval_secs,
            timeout_secs,
            from_filter.map(|v| v.to_string()).unwrap_or_else(|| "null".into())
        );
    } else {
        println!(
            "=== watching {} (seen {}, interval {}s, timeout {}s) ===",
            spec,
            known_ids.len(),
            interval_secs,
            timeout_secs
        );
    }

    let start = SystemTime::now();
    while SystemTime::now().duration_since(start).unwrap().as_secs_f64() < timeout_secs {
        std::thread::sleep(std::time::Duration::from_millis((interval_secs * 1000.0) as u64));
        // If seeding failed, seed again before treating history as new messages
        if !seeded {
            match fetch(conn, &spec, access_hash, limit) {
                Ok((msgs, _)) => {
                    for m in &msgs {
                        known_ids.insert(m.real_id, m.text.clone());
                        if log_enabled && first_seed {
                            let _ = log_message(&spec, m);
                        }
                    }
                    first_seed = false;
                    seeded = true;
                }
                Err(_) => continue,
            }
        }
        match fetch(conn, &spec, access_hash, limit) {
            Ok((msgs, names)) => {
                let cur_ids: std::collections::HashSet<u32> =
                    msgs.iter().map(|m| m.real_id).collect();
                let cur_floor = msgs.iter().map(|m| m.real_id).min().unwrap_or(0);

                // Classify: new message / edit (an edit is the same id with changed text); --log also persists it
                let mut fresh: Vec<&types::MessageItem> = Vec::new();
                let mut edited: Vec<(String, &types::MessageItem)> = Vec::new();
                for m in &msgs {
                    match known_ids.get(&m.real_id) {
                        Some(old) if old.trim() != m.text.trim() => {
                            if log_enabled {
                                let _ = log_message(&spec, m); // an edit appends a new version
                            }
                            edited.push((old.clone(), m));
                        }
                        Some(_) => {}
                        None => {
                            if log_enabled {
                                let _ = log_message(&spec, m); // a new message writes version 1
                            }
                            fresh.push(m);
                        }
                    }
                }
                // Revoke inference: in the previous window but missing from this one (no judgment on the first round, which has no baseline)
                let mut deleted: Vec<types::MessageItem> = Vec::new();
                if let Some((prev_ids, prev_msgs)) = &prev_window {
                    for id in prev_ids {
                        if *id >= cur_floor && !cur_ids.contains(id) {
                            if let Some(pm) = prev_msgs.get(id) {
                                deleted.push(pm.clone());
                            }
                        }
                    }
                }
                deleted.sort_by_key(|m| std::cmp::Reverse(m.real_id));
                // Update the baseline
                for m in &msgs {
                    known_ids.insert(m.real_id, m.text.clone());
                }
                prev_window = Some((
                    cur_ids,
                    msgs.iter().map(|m| (m.real_id, m.clone())).collect(),
                ));

                // --from filter: report events only from the given sender
                if let Some(f) = from_filter {
                    fresh.retain(|m| m.from_id == f);
                    edited.retain(|(_, m)| m.from_id == f);
                    deleted.retain(|m| m.from_id == f);
                }
                if !fresh.is_empty() {
                    if as_json {
                        for m in &fresh {
                            let media_json = if m.media.is_empty() {
                                "null".to_string()
                            } else {
                                format!("\"{}\"", json_escape(&m.media))
                            };
                            let from_name = name_of(&names, "user", m.from_id).unwrap_or("");
                            println!(
                                "{{\"event\":\"new_message\",\"real_id\":{},\"date\":\"{}\",\"peer\":\"{}_{}\",\"from_id\":{},\"from_name\":\"{}\",\"reply_to\":{},\"text\":\"{}\",\"media\":{}}}",
                                m.real_id, format_ts(m.date_unix), m.peer.ptype, m.peer.id,
                                m.from_id, json_escape(from_name), reply_json(m),
                                json_escape(&m.text), media_json
                            );
                        }
                    } else {
                        println!("=== {} new message(s) ===", fresh.len());
                        for m in &fresh {
                            println!(
                                "[{}] {}  {}_{}  from:{}{}",
                                m.real_id,
                                format_ts(m.date_unix),
                                m.peer.ptype,
                                m.peer.id,
                                human_from_id(&names, m.from_id),
                                reply_disp(m)
                            );
                            println!("    {}", display_text(m).replace('\n', "\n    "));
                            println!();
                        }
                        println!(
                            "(new at {})",
                            format_ts(
                                SystemTime::now()
                                    .duration_since(UNIX_EPOCH)
                                    .unwrap()
                                    .as_secs() as u32
                            )
                        );
                    }
                }
                if !edited.is_empty() {
                    if as_json {
                        for (old, m) in &edited {
                            println!(
                                "{{\"event\":\"edited\",\"real_id\":{},\"from_id\":{},\"old_text\":\"{}\",\"new_text\":\"{}\"}}",
                                m.real_id,
                                m.from_id,
                                json_escape(old),
                                json_escape(&m.text)
                            );
                        }
                    } else {
                        println!("=== {} edited ===", edited.len());
                        for (old, m) in &edited {
                            println!("[{}] edited from:{}", m.real_id, human_from_id(&names, m.from_id));
                            println!("    old: {}", old.replace('\n', " / "));
                            println!("    new: {}", m.text.replace('\n', " / "));
                        }
                    }
                }
                if !deleted.is_empty() {
                    if as_json {
                        for m in &deleted {
                            println!(
                                "{{\"event\":\"deleted\",\"real_id\":{},\"from_id\":{},\"date\":\"{}\",\"text\":\"{}\"}}",
                                m.real_id,
                                m.from_id,
                                format_ts(m.date_unix),
                                json_escape(&m.text)
                            );
                        }
                    } else {
                        println!("=== {} deleted (suspected revoke; content is the last known version) ===", deleted.len());
                        for m in &deleted {
                            println!(
                                "[{}] suspected revoke from:{} {}",
                                m.real_id,
                                human_from_id(&names, m.from_id),
                                format_ts(m.date_unix)
                            );
                            println!("    {}", display_text(m).replace('\n', " / "));
                        }
                    }
                }
            }
            Err(e) => {
                if !as_json {
                    eprintln!("poll error: {}", e);
                }
            }
        }
    }
    Ok(())
}


/// Daemon main-loop progress (unix seconds). The watchdog uses this to detect a stall and exit.
pub static DAEMON_PROGRESS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

/// Daemon startup phase log: shows which step hung during startup.
/// Truncated and rewritten on each start; once the main loop is running only 4-5 lines remain.
fn phase_path() -> Option<std::path::PathBuf> {
    let p = crate::config::data_dir()?;
    std::fs::create_dir_all(&p).ok()?;
    Some(p.join("daemon-phase.log"))
}

pub fn daemon_phase_start() {
    if let Some(p) = phase_path() {
        let _ = std::fs::write(&p, "");
    }
}

pub fn daemon_phase(msg: &str) {
    let Some(p) = phase_path() else { return };
    use std::io::Write;
    let line = format!("{} pid={} {}
", format_ts(epoch_now() as u32), std::process::id(), msg);
    if let Ok(mut f) = std::fs::OpenOptions::new().create(true).append(true).open(&p) {
        let _ = f.write_all(line.as_bytes());
    }
}

pub(super) fn epoch_now() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Daemon watchdog: if the main loop makes no progress for 180 seconds, exit (code 2) so an external supervisor can restart it.
#[allow(dead_code)]
pub fn arm_daemon_watchdog() {
    spawn_daemon_watchdog();
}

fn spawn_daemon_watchdog() {
    use std::sync::atomic::{AtomicBool, Ordering};
    static ARMED: AtomicBool = AtomicBool::new(false);
    if ARMED.swap(true, Ordering::SeqCst) {
        return; // already armed; do not spawn a second thread
    }
    DAEMON_PROGRESS.store(epoch_now(), Ordering::Relaxed);
    std::thread::spawn(|| loop {
        std::thread::sleep(std::time::Duration::from_secs(30));
        let last = DAEMON_PROGRESS.load(Ordering::Relaxed);
        if epoch_now().saturating_sub(last) > 180 {
            eprintln!("[daemon] main loop made no progress for 180s (suspected stall); exiting so it can recover");
            std::process::exit(2);
        }
    });
}

fn drain_daemon_rpc(
    conn: &mut PotatoConnection,
    rpc_rx: Option<&std::sync::mpsc::Receiver<crate::daemon_rpc::PendingRpc>>,
) {
    let Some(rx) = rpc_rx else { return };
    while let Ok(job) = rx.try_recv() {
        DAEMON_PROGRESS.store(epoch_now(), std::sync::atomic::Ordering::Relaxed);
        let op = job.req.get("op").and_then(|v| v.as_str()).unwrap_or("");
        let resp = match op {
            "send" => {
                let peer = job.req.get("peer").and_then(|v| v.as_str()).unwrap_or("");
                let text = job.req.get("text").and_then(|v| v.as_str()).unwrap_or("");
                let reply_to = job
                    .req
                    .get("reply_to")
                    .and_then(|v| v.as_i64())
                    .map(|v| v as i32);
                match send_message_inner(conn, peer, text, reply_to) {
                    Ok((spec, real_id, verdict)) => serde_json::json!({
                        "ok": true,
                        "status": "sent",
                        "target": spec,
                        "real_id": real_id,
                        "reply_to": reply_to,
                        "response": verdict,
                    }),
                    Err(e) => serde_json::json!({"ok": false, "error": e}),
                }
            }
            "edit" => {
                let peer = job.req.get("peer").and_then(|v| v.as_str()).unwrap_or("");
                let msg_id = job.req.get("msg_id").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
                let text = job.req.get("text").and_then(|v| v.as_str()).unwrap_or("");
                match edit_message_inner(conn, peer, msg_id, text) {
                    Ok((spec, verdict)) => serde_json::json!({
                        "ok": true,
                        "status": "edited",
                        "target": spec,
                        "msg_id": msg_id,
                        "response": verdict,
                    }),
                    Err(e) => serde_json::json!({"ok": false, "error": e}),
                }
            }
            "history" => {
                let peer = job.req.get("peer").and_then(|v| v.as_str()).unwrap_or("self");
                let limit = job.req.get("limit").and_then(|v| v.as_i64()).unwrap_or(20) as i32;
                let offset_id = job.req.get("offset_id").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
                let from_id = job.req.get("from_id").and_then(|v| v.as_u64()).map(|v| v as u32);
                let since = job.req.get("since").and_then(|v| v.as_u64()).map(|v| v as u32);
                let until = job.req.get("until").and_then(|v| v.as_u64()).map(|v| v as u32);
                match fetch_history_json(conn, peer, limit, offset_id, from_id, since, until) {
                    Ok(s) => serde_json::json!({"ok": true, "json": s}),
                    Err(e) => serde_json::json!({"ok": false, "error": e}),
                }
            }
            _ => serde_json::json!({"ok": false, "error": format!("unknown op: {}", op)}),
        };
        let _ = job.reply.send(resp);
    }
}

/// Wall-clock wait loop:
/// 1) Measure the remaining wait with `Instant::now()`. If `poll_updates` returns an error in microseconds
///    on disconnect (10053/10054), sleep the rest of the slice so a 100% CPU spin cannot happen.
/// 2) About every 150ms, drain the local `daemon_rpc` queue so short commands reuse the daemon's single connection (<100ms, no session kick).
fn sleep_with_activities(
    conn: &mut PotatoConnection,
    secs: f64,
    rpc_rx: Option<&std::sync::mpsc::Receiver<crate::daemon_rpc::PendingRpc>>,
) {
    let total = std::time::Duration::from_secs_f64(secs.max(0.0));
    let start = std::time::Instant::now();
    while start.elapsed() < total {
        drain_daemon_rpc(conn, rpc_rx);
        let rem = total.saturating_sub(start.elapsed());
        if rem.is_zero() {
            break;
        }
        let slice = rem.min(std::time::Duration::from_millis(200));
        let t0 = std::time::Instant::now();
        let poll_res = conn.poll_updates(slice.as_millis().max(1) as u64);
        let raws = conn.drain_updates();
        if !raws.is_empty() {
            record_update_raws(&raws);
            let mut acts = Vec::new();
            for raw in &raws {
                acts.extend(types::parse_activities(raw));
                if let Some(d) = types::parse_draft(raw) {
                    let spec = types::peer_spec(d.ptype, d.peer_id);
                    let _ = record_draft(&spec, d.peer_id, &d.text);
                }
            }
            if !acts.is_empty() {
                let _ = record_activities(&acts);
            }
        }
        // If a socket error makes poll_updates return Err immediately, sleep the rest of the slice to avoid a 100% CPU spin
        if poll_res.is_err() {
            let spent = t0.elapsed();
            if spent < slice {
                std::thread::sleep(slice - spent);
            }
        }
    }
    drain_daemon_rpc(conn, rpc_rx);
}


/// For dialogs that changed, fetch the latest messages, dedupe, and print (supports --from).
/// Shared poll core for watch --all and the daemon (one implementation, two entry points).
/// deadline=None runs forever; daemon_mode=true does not print messages and writes daemon.json each round.
fn watch_all_core(
    conn: &mut PotatoConnection,
    limit: i32,
    interval_secs: f64,
    from_filter: Option<u32>,
    log_enabled: bool,
    deadline: Option<f64>,
    as_json: bool,
    daemon_mode: bool,
    sweep_every: u32,
    boss_ids: &[u32],
) -> Result<(), String> {
    // Top-level dialog_snapshot (shared by revoke --all, the daemon sweep, and watch --all)

    // The dedup key must include the peer — real_id collides across dialogs
    fn key_all(ptype: &str, id: u32, m: &types::MessageItem) -> (String, u32, u32, u32, usize) {
        (ptype.to_string(), id, m.real_id, m.date_unix, m.text.len())
    }

    let mut seen: std::collections::HashSet<(String, u32, u32, u32, usize)> =
        std::collections::HashSet::new();
    // Per-dialog message watermark: after a daemon/watch restart the first round used to
    // treat the whole window as new, which false-posted the feed and inflated msglog versions. u32::MAX = not initialized.
    // Watermark = (date, real_id): comparing date alone drops a second message sent in the same second (seen in practice)
    let mut watermarks: std::collections::HashMap<String, (u32, u32)> = std::collections::HashMap::new();
    let mut ah_map: std::collections::HashMap<(&'static str, u32), u64> =
        std::collections::HashMap::new();
    let mut nm_map: std::collections::HashMap<(&'static str, u32), String> =
        std::collections::HashMap::new();
    let mut tops: std::collections::HashMap<(String, u32), u32> = std::collections::HashMap::new();
    // 2026-11-19: a failed seed left tops empty, so the first poll saw every dialog top as changed
    // and dumped the whole history as new messages. Retry seeding inside the loop after a failure.
    let mut seeded = false;

    // Startup seed: if --log is on and a local msglog exists, seed tops from the max msglog real_id
    // instead of the server's current top_message. Otherwise messages that arrived while stopped
    // are skipped forever once `d.top_message == old_top`, until that chat sends one more message (2026-11-27 incident).
    let seed_top_for = |d: &types::DialogItem| -> u32 {
        if log_enabled {
            let spec = format!("{}_{}", d.ptype, d.peer_id);
            if let Ok(l) = read_peer_log(&spec) {
                if let Some(max_rid) = l.values().map(|e| e.real_id).max() {
                    return max_rid;
                }
            }
        }
        d.top_message
    };

    match dialog_snapshot(conn) {
        Ok((items, ah, nm)) => {
            ah_map = ah;
            nm_map = nm;
            for d in &items {
                tops.insert((d.ptype.to_string(), d.peer_id), seed_top_for(d));
            }
            seeded = true;
        }
        Err(e) => {
            if !as_json {
                eprintln!("seed failed: {} (will retry inside the loop)", e);
            }
        }
    }

    if daemon_mode {
        // The daemon starts quietly: status lives in daemon.json, not stdout (nothing reads a hidden window)
    } else if as_json {
        println!(
            "{{\"event\":\"watching_all\",\"dialogs\":{},\"interval\":{},\"timeout\":{},\"from\":{}}}",
            tops.len(),
            interval_secs,
            deadline.unwrap_or(0.0),
            from_filter.map(|v| v.to_string()).unwrap_or_else(|| "null".into())
        );
    } else {
        println!(
            "=== watching all dialogs ({} dialogs, interval {}s, timeout {}s) ===",
            tops.len(),
            interval_secs,
            deadline.unwrap_or(0.0)
        );
    }

    let start = SystemTime::now();
    let mut logged_total = 0usize;
    let mut sweep_counter = 0u32;
    // Periodic peers.json (dialog name map) refresh: once at daemon start, then every 30 minutes,
    // so a new group or friend gets a readable name promptly
    let mut last_peers_write = if daemon_mode { epoch_now() } else { 0 };
    const PEERS_REFRESH_SECS: u64 = 1800;
    // Connection recovery: after N consecutive snapshot failures, reconnect. The old connection
    // may have been half-closed by the server or proxy, which shows up as a CPU spin and a stale daemon.json.
    let mut snap_fails: u32 = 0;
    const SNAP_FAIL_RECONNECT: u32 = 4;
    let status_path = crate::config::data_dir().map(|p| p.join("daemon.json"));
    // Daemon mode serves local 127.0.0.1 single-connection RPC so send/history reuse the resident connection with no session kick
    let rpc_rx = if daemon_mode {
        crate::daemon_rpc::start_server()
    } else {
        None
    };

    while match deadline {
        Some(t) => SystemTime::now().duration_since(start).unwrap().as_secs_f64() < t,
        None => true,
    } {
        DAEMON_PROGRESS.store(epoch_now(), std::sync::atomic::Ordering::Relaxed);
        drain_daemon_rpc(conn, rpc_rx.as_ref());
        if daemon_mode && epoch_now().saturating_sub(last_peers_write) >= PEERS_REFRESH_SECS {
            last_peers_write = epoch_now();
            match write_peers_json(conn) {
                Ok(n) => println!("[daemon] peers.json periodic refresh: {} dialogs", n),
                Err(e) => eprintln!("[daemon] peers.json refresh failed: {}", e),
            }
        }
        // Wait for the next round; meanwhile accept server typing/upload pushes and serve local single-connection RPC
        sleep_with_activities(conn, interval_secs, rpc_rx.as_ref());
        // If seeding failed, seed again (per-dialog top baseline) before reporting new messages
        if !seeded {
            match dialog_snapshot(conn) {
                Ok((items, ah, nm)) => {
                    ah_map = ah;
                    nm_map = nm;
                    for d in &items {
                        tops.insert((d.ptype.to_string(), d.peer_id), seed_top_for(d));
                    }
                    seeded = true;
                }
                Err(_) => continue,
            }
        }
        let (items, ah, nm) = match dialog_snapshot(conn) {
            Ok(v) => {
                snap_fails = 0;
                v
            }
            Err(e) => {
                snap_fails += 1;
                if !as_json || daemon_mode {
                    eprintln!(
                        "[daemon] snapshot failed {}/{}: {}",
                        snap_fails, SNAP_FAIL_RECONNECT, e
                    );
                }
                if snap_fails >= SNAP_FAIL_RECONNECT {
                    snap_fails = 0;
                    eprintln!("[daemon] consecutive snapshot failures; reconnecting to the DC and retrying");
                    if let Err(re) = conn.reconnect_full(15) {
                        eprintln!("[daemon] reconnect failed (will retry next round): {}", re);
                        std::thread::sleep(std::time::Duration::from_secs(5));
                    }
                }
                continue;
            }
        };
        for (k, v) in ah {
            ah_map.insert(k, v);
        }
        for (k, v) in nm {
            nm_map.insert(k, v);
        }

        for d in &items {
            let ktop = (d.ptype.to_string(), d.peer_id);
            let old_top = tops.get(&ktop).copied().unwrap_or(0);
            if d.top_message == old_top {
                continue;
            }
            tops.insert(ktop.clone(), d.top_message);
            let spec = format!("{}_{}", d.ptype, d.peer_id);
            let a = ah_map.get(&(d.ptype, d.peer_id)).copied().unwrap_or(0);
            let chat_name = nm_map.get(&(d.ptype, d.peer_id)).cloned().unwrap_or_default();
            let mut fresh: Vec<types::MessageItem> = Vec::new();
            let mut names: std::collections::HashMap<(&str, u32), String> = std::collections::HashMap::new();
            // First time seeing this dialog: the watermark comes from the latest msglog (date, real_id), which survives a process restart.
            // No log means a first run: the watermark is the max of the current window (history is baseline and is not reported).
            let wm = watermarks.entry(spec.clone()).or_insert((u32::MAX, 0));
            let first_run = *wm == (u32::MAX, 0);
            if first_run {
                // Restore from msglog first; if that fails, set (0,0) and let the first page max be the baseline (history is baseline; see the loop)
                *wm = read_peer_log(&spec)
                    .ok()
                    .and_then(|l| l.values().map(|e| (e.date, e.real_id)).max())
                    .unwrap_or((0, 0));
            }
            let mut wm_date = wm.0;
            let mut wm_rid = wm.1;
            // Read back every message after the watermark (paged, stop at the watermark, cap 100 pages = 2000 messages) so downtime backlog is not dropped
            {
                let mut page_offset = 0i32;
                let mut pages = 0u32;
                loop {
                    // Report progress on every page: a heavy backlog (36 dialogs x 10 pages) can approach the 180s watchdog,
                    // and without a refresh it is treated as "no progress", exits, and restart-loops
                    DAEMON_PROGRESS.store(epoch_now(), std::sync::atomic::Ordering::Relaxed);
                    let mut w2 = TLWriter::new();
                    w2.ctor(schema::find_ctor("messages.getHistory").unwrap());
                    if write_input_peer(&mut w2, &spec, a).is_err() {
                        break;
                    }
                    w2.int(page_offset);
                    w2.int(0); // offset_date
                    w2.int(0); // add_offset
                    w2.int(limit.max(5));
                    w2.int(0);
                    w2.int(0);
                    w2.int(0);
                    let raw2 = match conn.invoke(&w2.build()) {
                        Ok(v) => v,
                        Err(_) => break,
                    };
                    let page = match types::parse_messages_container(&raw2) {
                        Ok(v) => v,
                        Err(_) => break,
                    };
                    if page.is_empty() {
                        // First run with no log: restore the (MAX, 0) sentinel so the next round is judged as a first run again
                        if first_run && *wm == (0, 0) {
                            *wm = (u32::MAX, 0);
                        }
                        break;
                    }
                    for (k, v) in name_map_from_container(&raw2) {
                        names.insert(k, v);
                    }
                    if first_run && *wm == (0, 0) {
                        // First run with no msglog: the baseline is the first page max (date, real_id) (history is not reported)
                        if let Some(mx) = page.iter().map(|m| (m.date_unix, m.real_id)).max() {
                            *wm = mx;
                            wm_date = mx.0;
                            wm_rid = mx.1;
                        }
                    }
                    let mut oldest_date = u32::MAX;
                    for m in &page {
                        if !seen.insert(key_all(d.ptype, d.peer_id, m)) {
                            continue;
                        }
                        if (m.date_unix, m.real_id) <= (wm_date, wm_rid) {
                            continue; // history/baseline: do not report, log, or feed
                        }
                        fresh.push(m.clone());
                    }
                    if let Some(oldest) = page.iter().min_by_key(|m| m.real_id) {
                        oldest_date = oldest.date_unix;
                        page_offset = oldest.real_id as i32;
                    }
                    pages += 1;
                    if pages >= 100 || oldest_date <= wm_date || page_offset <= 0 {
                        break;
                    }
                }
            }
            // Consume in time order: pages arrive newest-first; sorting restores natural order in msglog and the feed
            fresh.sort_by_key(|m| (m.date_unix, m.real_id));
            // Advance the watermark to the max reported (date, real_id)
            if let Some(mx) = fresh.iter().map(|m| (m.date_unix, m.real_id)).max() {
                if mx > *wm {
                    *wm = mx;
                }
            }
            // --log: persist new messages (watch --all does not detect events; see docs/06-msglog-antirevoke.md)
            if log_enabled {
                for m in &fresh {
                    if log_message(&spec, m).is_ok() {
                        logged_total += 1;
                    }
                    // Watched-sender live feed: appended while the daemon collects (local append, no network)
                    if boss_ids.contains(&m.from_id) {
                        let from_name = name_of(&names, "user", m.from_id).unwrap_or("");
                        let _ = append_feed(&spec, &chat_name, from_name, m);
                    }
                }
            }
            if let Some(f) = from_filter {
                fresh.retain(|m| m.from_id == f);
            }
            if fresh.is_empty() {
                continue;
            }
            if daemon_mode {
                continue; // the daemon does not print; it only writes the log
            }
            if as_json {
                for m in &fresh {
                    let media_json = if m.media.is_empty() {
                        "null".to_string()
                    } else {
                        format!("\"{}\"", json_escape(&m.media))
                    };
                    let from_name = name_of(&names, "user", m.from_id).unwrap_or("");
                    println!(
                        "{{\"event\":\"new_message\",\"chat\":\"{}\",\"peer\":\"{}\",\"from_id\":{},\"from_name\":\"{}\",\"real_id\":{},\"date\":\"{}\",\"text\":\"{}\",\"media\":{}}}",
                        json_escape(&chat_name), spec, m.from_id, json_escape(from_name),
                        m.real_id, format_ts(m.date_unix), json_escape(&m.text), media_json
                    );
                }
            } else {
                println!("=== [{}] {} new message(s) ===", chat_name, fresh.len());
                for m in &fresh {
                    println!(
                        "[{}] {}  {}  from:{}",
                        m.real_id,
                        format_ts(m.date_unix),
                        spec,
                        human_from_id(&names, m.from_id)
                    );
                    println!("    {}", display_text(m).replace('\n', "\n    "));
                    println!();
                }
            }
        }
        // Daemon mode: write the status file each round (proves the process is alive and collection is advancing)
        if daemon_mode {
            if let Some(p) = &status_path {
                let status = format!(
                    "{{\"pid\":{},\"last_run\":\"{}\",\"dialogs\":{},\"logged_total\":{},\"interval\":{}}}",
                    std::process::id(),
                    format_ts(
                        SystemTime::now()
                            .duration_since(UNIX_EPOCH)
                            .unwrap()
                            .as_secs() as u32
                    ),
                    items.len(),
                    logged_total,
                    interval_secs
                );
                let _ = std::fs::write(p, status);
            }
            // Periodic sweep: detect revokes and edits into events.jsonl (the last step of passive discovery).
            // Window of 100: an earlier revoke outside the window is invisible; a larger window covers a longer span.
            sweep_counter += 1;
            if sweep_every > 0 && sweep_counter >= sweep_every {
                sweep_counter = 0;
                match sweep_revoke_events(conn, 100) {
                    Ok(n) if n > 0 => {
                        eprintln!("sweep: found {} new revoke/edit event(s) (see events.jsonl)", n)
                    }
                    Ok(_) => {}
                    Err(e) => eprintln!("sweep error: {}", e),
                }
            }
        }
    }
    Ok(())
}

/// watch --all: poll getDialogs and watch top_message changes across every dialog (temporary manual watch).
pub fn cmd_watch_all(
    conn: &mut PotatoConnection,
    limit: i32,
    interval_secs: f64,
    timeout_secs: f64,
    from_filter: Option<u32>,
    log_enabled: bool,
    as_json: bool,
) -> Result<(), String> {
    watch_all_core(
        conn,
        limit,
        interval_secs,
        from_filter,
        log_enabled,
        Some(timeout_secs),
        as_json,
        false,
        0,
        &[],
    )
}

/// daemon — resident collector for passive anti-revoke (design in docs/06-msglog-antirevoke.md):
/// Polls every dialog forever and writes every new message to the local log (the anti-revoke baseline); it does not print messages.
/// Each round writes status to <data_dir>/daemon.json.
/// Every sweep_every rounds it scans for revokes and edits and appends findings to events.jsonl.
/// Safe to kill at any time (an append-only log survives a crash); a restart resumes collection.
/// Single-instance guard: if the pid in daemon.json is still alive, exit immediately. Two MTProto
/// instances sharing one authkey kick each other and polling errors, so boot autostart plus a manual start must be blocked.
pub fn cmd_daemon(
    conn: &mut PotatoConnection,
    interval_secs: f64,
    sweep_every: u32,
    watch_ids: &[u32],
) -> Result<(), String> {
    let status_path = crate::config::data_dir().map(|p| p.join("daemon.json"));
    if let Some(p) = &status_path {
        if let Ok(content) = std::fs::read_to_string(p) {
            // Minimal extraction of "pid":N
            if let Some(pos) = content.find("\"pid\":") {
                let rest = &content[pos + 6..];
                let end = rest.find(|c: char| !c.is_ascii_digit()).unwrap_or(rest.len());
                if let Ok(old_pid) = rest[..end].parse::<u32>() {
                    if old_pid != std::process::id() && process_alive(old_pid) {
                        return Err(format!(
                            "a daemon is already running (pid {}, see daemon.json). Stop the old process before starting another.",
                            old_pid
                        ));
                    }
                }
            }
        }
    }
    daemon_phase("cmd_daemon: instance guard passed");
    spawn_daemon_watchdog();
    // Dialog name map: write peers.json once at daemon start so external tools can show readable names
    match write_peers_json(conn) {
        Ok(n) => println!("[daemon] dialog name map refreshed: {} dialogs -> peers.json", n),
        Err(e) => eprintln!("[daemon] failed to write peers.json (collection continues): {}", e),
    }
    daemon_phase("cmd_daemon: peers.json written, entering main loop");
    watch_all_core(conn, 20, interval_secs, None, true, None, false, true, sweep_every, watch_ids)
}

/// Cross-platform check that a process is still alive.
fn process_alive(pid: u32) -> bool {
    #[cfg(windows)]
    {
        let out = std::process::Command::new("tasklist")
            .args(["/FI", &format!("PID eq {}", pid), "/FO", "CSV", "/NH"])
            .output();
        match out {
            // Match both the image name and the pid: pid alone can be fooled by an unrelated process that reused the id
            Ok(o) => {
                let text = String::from_utf8_lossy(&o.stdout).to_lowercase();
                let exe_name = std::env::current_exe()
                    .ok()
                    .and_then(|p| p.file_name().map(|n| n.to_string_lossy().to_lowercase()))
                    .unwrap_or_default();
                let matched_name = text.contains("tatotalk.exe")
                    || text.contains("potato.exe")
                    || (!exe_name.is_empty() && text.contains(&exe_name));
                matched_name && text.contains(&format!("\",\"{}\"", pid))
            }
            Err(_) => false,
        }
    }
    #[cfg(not(windows))]
    {
        if std::path::Path::new(&format!("/proc/{}", pid)).exists() {
            return true;
        }
        std::process::Command::new("kill")
            .args(["-0", &pid.to_string()])
            .status()
            .map(|s| s.success())
            .unwrap_or(false)
    }
}

