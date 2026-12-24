use crate::schema;
use crate::tl::{TLReader, TLWriter};
use crate::transport::PotatoConnection;
use crate::types;

#[allow(unused_imports)]
use super::*;

pub fn write_input_peer(w: &mut TLWriter, peer_spec: &str, access_hash: u64) -> Result<(), String> {
    let s = peer_spec.trim().to_lowercase();
    if s == "self" || s == "me" || s == "saved" {
        w.ctor(0x7DA07EC9); // inputPeerSelf
    } else if s.starts_with("channel_") {
        let id: u32 = s[8..].parse().map_err(|e| format!("invalid channel id: {}", e))?;
        w.ctor(0x20ADAEF8); // inputPeerChannel
        w.int(id as i32);
        w.ulong(access_hash);
    } else if s.starts_with("user_") {
        let id: u32 = s[5..].parse().map_err(|e| format!("invalid user id: {}", e))?;
        w.ctor(0x7B8E7DE6); // inputPeerUser
        w.int(id as i32);
        w.ulong(access_hash);
    } else if s.starts_with("chat_") {
        let id: u32 = s[5..].parse().map_err(|e| format!("invalid chat id: {}", e))?;
        w.ctor(0x179BE863); // inputPeerChat
        w.int(id as i32);
    } else {
        return Err(format!("unrecognized peer format: {} (use self / channel_<id> / user_<id> / chat_<id>)", peer_spec));
    }
    Ok(())
}

/// Build a `messages.getDialogs#A0EE3B73` request matching the Potato Desktop 2.22.0.0 (`0x4ceb70`) disassembly:
/// `flags(0) + offset_date(0) + offset_id(0) + offset_peer(inputPeerEmpty#7F3B18EA) + limit + hash(0)`.
/// Since 2026-11-28 the server checks field completeness strictly. The old form (missing flags/hash, writing int(0)) gets a raw -404 and a disconnect.
pub fn build_get_dialogs_req(limit: i32) -> Vec<u8> {
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.getDialogs").unwrap());
    w.int(0);           // flags (bit 0: exclude_pinned, bit 1: folder_id)
    w.int(0);           // offset_date
    w.int(0);           // offset_id
    w.ctor(0x7F3B18EA); // offset_peer = inputPeerEmpty
    w.int(limit);       // limit
    w.int(0);           // hash
    w.build()
}

pub fn resolve_or_name(conn: &mut PotatoConnection, target: &str) -> Result<(String, u64), String> {
    let s = target.trim();
    if s.is_empty() || s.eq_ignore_ascii_case("self") || s.eq_ignore_ascii_case("me") {
        return Ok(("self".to_string(), 0));
    }
    if s.starts_with("channel_") || s.starts_with("user_") || s.starts_with("chat_") {
        // ID was given directly: access_hash is still required, so look it up in dialogs.
        return Ok((s.to_string(), lookup_access_hash(conn, s).unwrap_or(0)));
    }
    // Previously only prefixed specs were accepted, so a bare `--from 10000001`
    // was treated as a name, sent to contacts.search, and after a garbage hit
    // reported "unrecognized peer format: peer_0".
    // Bare numbers are now looked up by id in the dialog entity table. If the
    // type is not unique, the error asks for a prefix.
    if let Ok(num) = s.parse::<u32>() {
        let (spec, ah) = id_lookup_in_dialogs(conn, num)?;
        return Ok((spec, ah));
    }

    // 1. Look up the name in the dialog entity table first. That also yields
    //    access_hash, and it is more reliable than contacts.search (which
    //    covers contacts only, not groups).
    if let Some((spec, ah)) = find_in_dialogs(conn, s)? {
        return Ok((spec, ah));
    }

    // 2. Fall back to contacts.search.
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("contacts.search").unwrap());
    w.string(s);
    w.int(20);
    let raw = conn.invoke(&w.build())?;
    let found = types::parse_contacts_found(&raw)?;
    if found.is_empty() {
        return Err(format!(
            "no chat or contact named '{}'. Run `{} dialogs` to list chats.",
            s, crate::config::profile().bin_name
        ));
    }

    let pick = found.iter().find(|c| c.name == s).unwrap_or(&found[0]);
    // 2026-11-18: parse results were not checked. A garbage contacts.search hit
    // (ptype="peer", id=0) was forwarded as "peer_0" into write_input_peer and
    // reported "unrecognized peer format: peer_0", which hid the real cause:
    // the chat was not found.
    if !matches!(pick.ptype, "user" | "chat" | "channel") || pick.peer_id == 0 {
        return Err(format!(
            "no chat or contact named '{}' (invalid parse result: {}_{}). Run `{} dialogs` to list chats.",
            s, pick.ptype, pick.peer_id, crate::config::profile().bin_name
        ));
    }
    let spec = format!("{}_{}", pick.ptype, pick.peer_id);
    let ah = types::parse_container_entities(&raw)
        .into_iter()
        .find(|e| e.ptype == pick.ptype && e.id == pick.peer_id && e.access_hash != 0)
        .map(|e| e.access_hash)
        .unwrap_or_else(|| lookup_access_hash(conn, &spec).unwrap_or(0));
    Ok((spec, ah))
}

/// Locate a bare numeric id in the dialog entity table (for `--from 10000001`).
/// Returns only a unique hit. If a user and a group share the id, the caller must add a user_/channel_ prefix.
fn id_lookup_in_dialogs(conn: &mut PotatoConnection, id: u32) -> Result<(String, u64), String> {
    let raw = conn.invoke(&build_get_dialogs_req(200))?;
    let (_, entities) = types::parse_dialogs_full(&raw)?;
    let hits: Vec<&types::EntityName> = entities.iter().filter(|e| e.id == id).collect();
    match hits.len() {
        1 => Ok((format!("{}_{}", hits[0].ptype, hits[0].id), hits[0].access_hash)),
        0 => Err(format!(
            "no entity with id={} in the dialog list; if it is a user or group, write user_{} / channel_{} / chat_{}",
            id, id, id, id
        )),
        _ => {
            let list: Vec<String> = hits.iter().take(6)
                .map(|e| format!("{}_{} ({})", e.ptype, e.id, e.name)).collect();
            Err(format!("id={} matched {} entities, add a prefix:
  {}", id, hits.len(), list.join("
  ")))
        }
    }
}

/// Look up a display name in dialogs and return (spec, access_hash).
/// Exact match, plus a unique substring match so a keyword is enough.
fn find_in_dialogs(
    conn: &mut PotatoConnection,
    name: &str,
) -> Result<Option<(String, u64)>, String> {
    let raw = match conn.invoke(&build_get_dialogs_req(200)) {
        Ok(r) => r,
        Err(_) => return Ok(None),
    };
    let (_, entities) = match types::parse_dialogs_full(&raw) {
        Ok(v) => v,
        Err(_) => return Ok(None),
    };

    let lower = name.to_lowercase();

    // exact match first
    if let Some(e) = entities.iter().find(|e| e.name == name) {
        return Ok(Some((format!("{}_{}", e.ptype, e.id), e.access_hash)));
    }
    // case-insensitive
    if let Some(e) = entities.iter().find(|e| e.name.to_lowercase() == lower) {
        return Ok(Some((format!("{}_{}", e.ptype, e.id), e.access_hash)));
    }
    // unique substring match
    let hits: Vec<&types::EntityName> = entities
        .iter()
        .filter(|e| !e.name.is_empty() && e.name.to_lowercase().contains(&lower))
        .collect();
    if hits.len() == 1 {
        let e = hits[0];
        return Ok(Some((format!("{}_{}", e.ptype, e.id), e.access_hash)));
    }
    if hits.len() > 1 {
        let list: Vec<String> = hits
            .iter()
            .take(8)
            .map(|e| format!("{}_{} ({})", e.ptype, e.id, e.name))
            .collect();
        return Err(format!(
            "'{}' matched {} chats, be more specific:\n  {}",
            name,
            hits.len(),
            list.join("\n  ")
        ));
    }
    Ok(None)
}

fn lookup_access_hash(conn: &mut PotatoConnection, spec: &str) -> Option<u64> {
    let (ptype, id_str) = spec.split_once('_')?;
    let id: u32 = id_str.parse().ok()?;
    let raw = conn.invoke(&build_get_dialogs_req(200)).ok()?;
    let (_, entities) = types::parse_dialogs_full(&raw).ok()?;
    entities
        .iter()
        .find(|e| e.ptype == ptype && e.id == id)
        .map(|e| e.access_hash)
}

// ---------------------------------------------------------------------------
// 1. status
// ---------------------------------------------------------------------------
pub fn cmd_status(conn: &mut PotatoConnection, as_json: bool) -> Result<(), String> {
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("updates.getState").unwrap());
    let raw = conn.invoke(&w.build())?;
    let mut r = TLReader::new(&raw);
    let _ctor = r.ctor().unwrap_or(0);
    let pts = r.int().unwrap_or(0);
    let qts = r.int().unwrap_or(0);
    let date_unix = r.uint().unwrap_or(0);
    let seq = r.int().unwrap_or(0);
    let unread_count = r.int().unwrap_or(0);

    let date_str = format_ts(date_unix);
    let proxy_display = conn
        .proxy_str
        .clone()
        .unwrap_or_else(|| "none (direct)".to_string());

    // whoami: users.getUsers + inputUserSelf. status used to report only
    // auth_key_id, which did not identify the account during multi-account debugging.
    let self_info: Option<String> = {
        let mut w2 = TLWriter::new();
        w2.ctor(schema::find_ctor("users.getUsers").unwrap());
        w2.ctor(types::C_VECTOR).int(1).ctor(0xF7C1B13F); // inputUserSelf
        match conn.invoke(&w2.build()) {
            Ok(raw2) => {
                let ents = types::parse_container_entities(&raw2);
                ents.first().map(|e| format!("user_{} ({})", e.id, e.name))
            }
            Err(_) => None,
        }
    };
    let self_str = self_info.unwrap_or_else(|| "unknown".to_string());

    if as_json {
        println!(
            "{{\n  \"status\": \"online\",\n  \"protocol\": \"MTProto 2.0 (obfuscated2 TCP)\",\n  \"endpoint\": \"{}:{}\",\n  \"proxy\": \"{}\",\n  \"self\": \"{}\",\n  \"auth_key_id\": \"0x{:016X}\",\n  \"server_salt\": \"0x{:016X}\",\n  \"pts\": {},\n  \"qts\": {},\n  \"seq\": {},\n  \"unread_count\": {},\n  \"date\": \"{}\"\n}}",
            conn.host, conn.port, &proxy_display, &self_str, conn.key_id, conn.server_salt, pts, qts, seq, unread_count, date_str
        );
    } else {
        println!("=== TatoTalk Protocol Status ===");
        println!("  status        : online");
        println!("  protocol      : MTProto 2.0 (obfuscated2 TCP)");
        println!("  endpoint      : {}:{}", conn.host, conn.port);
        println!("  proxy         : {}", proxy_display);
        println!("  self          : {}", self_str);
        println!("  auth_key_id   : 0x{:016X}", conn.key_id);
        println!("  server_salt   : 0x{:016X}", conn.server_salt);
        println!("  pts           : {}", pts);
        println!("  date          : {}", date_str);
        println!("  unread_count  : {}", unread_count);
    }
    Ok(())
}


// ---------------------------------------------------------------------------
// 3. resolve
// ---------------------------------------------------------------------------
pub fn cmd_resolve(conn: &mut PotatoConnection, name: &str, as_json: bool) -> Result<(), String> {
    // 2026-11-19: this used to call only contacts.search (no groups), so a name
    // that `history --peer` could resolve failed here. It now goes through
    // resolve_or_name (dialog entities first) and also returns access_hash,
    // which `rpc` / `cgm` can copy when they have to assemble ah by hand.
    let (spec, ah) = resolve_or_name(conn, name)?;
    let (ptype, pid) = if spec == "self" {
        ("user".to_string(), 0u32)
    } else {
        let (t, i) = spec
            .split_once('_')
            .ok_or_else(|| format!("invalid resolve result: {}", spec))?;
        (t.to_string(), i.parse::<u32>().map_err(|_| format!("invalid resolve result: {}", spec))?)
    };
    // Display name: fall back to the dialog entity table (contacts.search does not return a name).
    let mut display = String::new();
    if spec != "self" {
        if let Ok(raw) = conn.invoke(&build_get_dialogs_req(100)) {
            if let Ok((_, entities)) = types::parse_dialogs_full(&raw) {
                if let Some(e) = entities.iter().find(|e| e.ptype == ptype && e.id == pid) {
                    display = e.name.clone();
                }
            }
        }
    }

    if as_json {
        println!(
            "{{\n  \"name\": \"{}\",\n  \"spec\": \"{}\",\n  \"type\": \"{}\",\n  \"peer_id\": {},\n  \"access_hash\": \"{}\"\n}}",
            json_escape(&display),
            spec,
            ptype,
            pid,
            ah
        );
    } else {
        println!("=== Resolved Peer ===");
        println!("  name        : {}", if display.is_empty() { "-" } else { &display });
        println!("  spec        : {}", spec);
        println!("  type        : {}", ptype);
        println!("  peer_id     : {}", pid);
        println!("  access_hash : {}", ah);
    }
    Ok(())
}

