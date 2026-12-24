use crate::schema;
use crate::tl::{TLReader, TLWriter};
use crate::transport::PotatoConnection;
use crate::types;

#[allow(unused_imports)]
use super::*;

// ---------------------------------------------------------------------------
// 8a. members — group member list (channels.getParticipants)
// ---------------------------------------------------------------------------
pub fn cmd_members(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    limit: i32,
    as_json: bool,
) -> Result<(), String> {
    let (spec, ah) = resolve_or_name(conn, peer_arg)?;
    if spec == "self" || spec.starts_with("user_") {
        return Err(format!("'{}' is a private chat and has no member list", peer_arg));
    }
    let chat_id: i64 = spec
        .rsplit('_')
        .next()
        .and_then(|s| s.parse::<i64>().ok())
        .ok_or_else(|| format!("cannot parse an id from '{}'", spec))?;

    if spec.starts_with("chat_") {
        let mut w = TLWriter::new();
        w.ctor(schema::find_ctor("messages.getFullChat").unwrap());
        w.int(chat_id as i32);
        let raw = conn.invoke(&w.build())?;
        if raw.len() >= 4
            && u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]]) == 0x2144CA19
        {
            return Err(format!("failed to fetch the member list: {}", types::rpc_error_message(&raw)));
        }
        let users = parse_user_dict(&raw);
        let count = users.len();
        let ret = count.min(limit as usize);
        if as_json {
            println!("{{\"total\":{},\"returned\":{},\"members\":[", count, ret);
            for (i, (uid, uname)) in users.iter().take(limit as usize).enumerate() {
                let comma = if i + 1 < ret { "," } else { "" };
                println!(
                    "  {{\"user_id\":{},\"name\":\"{}\"}}{}",
                    uid, json_escape(uname), comma
                );
            }
            println!("]}}");
        } else {
            println!("=== {} members (total {}, returned {}) ===", peer_arg, count, ret);
            for (uid, uname) in users.iter().take(limit as usize) {
                println!("  {:<11} {}", uid, uname);
            }
        }
        return Ok(());
    }

    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("channels.getParticipants").unwrap());
    // InputChannel#AFEB712E = ctor(4) + channel_id:int(4) + access_hash:long(8)
    // (byte-level verification is in docs/03-tl-wire-format.md)
    w.ctor(0xAFEB712E);
    w.int(chat_id as i32);
    w.ulong(ah);
    w.ctor(0xDE3F3C79);   // channelParticipantsRecent
    w.int(0);             // offset
    w.int(limit);         // limit
    w.long(0);            // hash
    let raw = conn.invoke(&w.build())?;

    let ctor = if raw.len() >= 4 {
        u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]])
    } else { 0 };

    if ctor == 0xF0173FE9 {
        // channels.channelParticipantsNotModified
        if as_json { println!("{{\"not_modified\":true}}"); }
        else { println!("member list unchanged (server returned channelParticipantsNotModified)"); }
        return Ok(());
    }
    if ctor != 0xF56EE2A8 {
        // Use the shared judge for a readable error (CHANNEL_PRIVATE / CHAT_ADMIN_REQUIRED, and so on)
        let msg = types::judge_response(&raw, "fetch member list")
            .unwrap_or_else(|e| e);
        return Err(msg);
    }

    // channels.channelParticipants#F56EE2A8 { count:int, participants:Vector<ChannelParticipant>, users:Vector<User> }
    let mut r = TLReader::new(&raw);
    r.ctor().ok();
    let count = r.int().unwrap_or(0);
    // Parse the users vector for display names
    let users = parse_user_dict(&raw);

    if as_json {
        println!("{{\"total\":{},\"returned\":{},\"members\":[", count,
                 users.len().min(limit as usize));
        for (i, (uid, uname)) in users.iter().take(limit as usize).enumerate() {
            let comma = if i + 1 < users.len().min(limit as usize) { "," } else { "" };
            println!(
                "  {{\"user_id\":{},\"name\":\"{}\"}}{}",
                uid, json_escape(uname), comma
            );
        }
        println!("]}}");
    } else {
        println!("=== {} members (total {}, returned {}) ===", peer_arg, count, users.len());
        for (uid, uname) in users.iter().take(limit as usize) {
            println!("  {:<11} {}", uid, uname);
        }
    }
    Ok(())
}

/// Scan a container response for users (0x2E13F4C3 and 0xBCB626C1) as (id, display_name).
fn parse_user_dict(raw: &[u8]) -> Vec<(u32, String)> {
    types::parse_users_from_raw(raw)
}

// ---------------------------------------------------------------------------
// 8b. pinned — pinned dialogs (messages.getPinnedDialogs)
// ---------------------------------------------------------------------------
pub fn cmd_pinned(conn: &mut PotatoConnection, as_json: bool) -> Result<(), String> {
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.getPinnedDialogs").unwrap());
    w.int(0);   // folder_id
    let raw = conn.invoke(&w.build())?;
    // 2026-11-18: messages.getPinnedDialogs returns **messages.peerDialogs#3371C354**
    // (peers + dialogs + messages + chats + users), not messages.dialogs.
    // Passing it straight to parse_dialogs_full always reported "not messages.dialogs: 0x910F5B85",
    // so this command never actually worked. Fall back to scanning dialog constructors for peerDialogs.
    let (items, entities) = match types::parse_dialogs_full(&raw) {
        Ok(v) => v,
        Err(_) => types::parse_dialogs_scan(&raw)?,
    };
    // Build names and access_hash once (avoid refetching getDialogs per dialog — that was the old 45s)
    let lookup: std::collections::HashMap<(&str, u32), &str> = entities
        .iter()
        .map(|e| ((e.ptype, e.id), e.name.as_str()))
        .collect();

    if as_json {
        println!("[");
        for (i, d) in items.iter().enumerate() {
            let comma = if i + 1 < items.len() { "," } else { "" };
            let name = lookup.get(&(d.ptype, d.peer_id)).copied().unwrap_or("");
            println!(
                "  {{\"type\":\"{}\",\"peer_id\":{},\"name\":\"{}\",\"unread\":{}}}{}",
                d.ptype, d.peer_id, json_escape(name), d.unread, comma
            );
        }
        println!("]");
    } else {
        println!("=== pinned dialogs ({}) ===", items.len());
        for d in &items {
            let name = lookup.get(&(d.ptype, d.peer_id)).copied().unwrap_or("(no name)");
            println!("  {:<11} {}", d.peer_id, name);
        }
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// 8c. mentions — messages that mention me (messages.getUnreadMentions)
// ---------------------------------------------------------------------------
pub fn cmd_mentions(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    limit: i32,
    as_json: bool,
) -> Result<(), String> {
    let (spec, ah) = resolve_or_name(conn, peer_arg)?;
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("messages.getUnreadMentions").unwrap());
    write_input_peer(&mut w, &spec, ah)?;
    w.int(0);        // offset_id
    w.int(0);        // add_offset
    w.int(limit);    // limit
    w.int(0);        // max_id
    w.int(0);        // min_id
    let raw = conn.invoke(&w.build())?;
    let msgs = types::parse_messages_container(&raw)?;
    let names = name_map_from_container(&raw);

    if as_json {
        println!("[");
        for (i, m) in msgs.iter().enumerate() {
            let comma = if i + 1 < msgs.len() { "," } else { "" };
            let from_name = name_of(&names, "user", m.from_id).unwrap_or("");
            println!(
                "  {{\"real_id\":{},\"date\":\"{}\",\"from_id\":{},\"from_name\":\"{}\",\"text\":\"{}\"}}{}",
                m.real_id,
                format_ts(m.date_unix),
                m.from_id,
                json_escape(from_name),
                json_escape(&display_text(m)),
                comma
            );
        }
        println!("]");
    } else if msgs.is_empty() {
        println!("{} has no unread mentions", peer_arg);
    } else {
        println!("=== mentions in {} ({} messages) ===", peer_arg, msgs.len());
        for m in &msgs {
            println!(
                "  #{}  {}  from:{}  {}",
                m.real_id,
                format_ts(m.date_unix),
                human_from_id(&names, m.from_id),
                display_text(m)
            );
        }
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// 8d. unread — unread summary (computed from dialogs; lighter than querying each chat)
// ---------------------------------------------------------------------------
pub fn cmd_unread(conn: &mut PotatoConnection, as_json: bool) -> Result<(), String> {
    let raw = conn.invoke(&build_get_dialogs_req(100))?;
    let (items, entities) = types::parse_dialogs_full(&raw)?;
    let lookup: std::collections::HashMap<(&str, u32), &str> = entities
        .iter()
        .map(|e| ((e.ptype, e.id), e.name.as_str()))
        .collect();

    let unread: Vec<_> = items.iter().filter(|d| d.unread > 0 || d.mentions > 0).collect();
    let total_unread: u32 = unread.iter().map(|d| d.unread).sum();
    let total_mentions: u32 = unread.iter().map(|d| d.mentions).sum();

    if as_json {
        println!("{{\"conversations\":{},\"unread_total\":{},\"mentions_total\":{},\"items\":[",
                 unread.len(), total_unread, total_mentions);
        for (i, d) in unread.iter().enumerate() {
            let comma = if i + 1 < unread.len() { "," } else { "" };
            let name = lookup.get(&(d.ptype, d.peer_id)).copied().unwrap_or("");
            println!(
                "  {{\"type\":\"{}\",\"peer_id\":{},\"name\":\"{}\",\"unread\":{},\"mentions\":{}}}{}",
                d.ptype, d.peer_id, json_escape(name), d.unread, d.mentions, comma
            );
        }
        println!("]}}");
    } else if unread.is_empty() {
        println!("all caught up; no unread dialogs");
    } else {
        println!("=== unread ({} dialogs, {} messages, {} mentions) ===",
                 unread.len(), total_unread, total_mentions);
        for d in &unread {
            let name = lookup.get(&(d.ptype, d.peer_id)).copied().unwrap_or("(no name)");
            let m = if d.mentions > 0 { format!("  ({} @)", d.mentions) } else { String::new() };
            println!("  {:<11} {:>4} msgs  {}{}", d.peer_id, d.unread, name, m);
        }
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// 8e. read — mark as read (messages.readHistory / channels.readHistory)
// ---------------------------------------------------------------------------
pub fn cmd_read(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    max_id: i32,
    as_json: bool,
) -> Result<(), String> {
    let (spec, ah) = resolve_or_name(conn, peer_arg)?;
    // Channels use channels.readHistory#CC104937 { channel:InputChannel, max_id:int }
    // Everything else uses messages.readHistory#0E306D3A { peer:InputPeer, max_id:int }
    let mut w = TLWriter::new();
    if spec.starts_with("channel_") {
        let cid: i32 = spec
            .rsplit('_')
            .next()
            .and_then(|s| s.parse().ok())
            .unwrap_or(0);
        w.ctor(schema::find_ctor("channels.readHistory").unwrap());
        // InputChannel = ctor + id:int + access_hash:long (same fix as cmd_members)
        w.ctor(0xAFEB712E).int(cid).ulong(ah);
        w.int(max_id);
    } else {
        w.ctor(schema::find_ctor("messages.readHistory").unwrap());
        write_input_peer(&mut w, &spec, ah)?;
        w.int(max_id);
    }
    let raw = conn.invoke(&w.build())?;
    let verdict = types::judge_response(&raw, "mark as read")?;
    if as_json {
        println!("{{\"status\":\"read\",\"target\":\"{}\",\"max_id\":{},\"response\":\"{}\"}}",
                 spec, max_id, verdict);
    } else if max_id == 0 {
        println!("{} marked fully read ({})", peer_arg, verdict);
    } else {
        println!("{} marked read through #{} ({})", peer_arg, max_id, verdict);
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// 8. groups
// ---------------------------------------------------------------------------
pub fn cmd_groups(conn: &mut PotatoConnection, as_json: bool) -> Result<(), String> {
    // The old implementation only scanned peerChannel inside getDialogs and missed two kinds:
    //   - chat (small group, peerChat#BAD0E5BB)
    //   - user (private chat, not a group, but counted separately so the stats stay clear)
    // Use the precise dialogs parse (including names) and group by type.
    let raw = conn.invoke(&build_get_dialogs_req(100))?;
    let (dialogs, entities) = types::parse_dialogs_full(&raw)?;

    // Group by type: channel (channel/supergroup), chat (small group), user (private chat)
    let mut channels: Vec<(u32, String)> = Vec::new();
    let mut chats: Vec<(u32, String)> = Vec::new();
    let mut users: Vec<(u32, String)> = Vec::new();

    let name_of = |ptype: &str, id: u32| -> String {
        entities
            .iter()
            .find(|e| e.ptype == ptype && e.id == id)
            .map(|e| e.name.clone())
            .unwrap_or_default()
    };

    for d in &dialogs {
        match d.ptype {
            "channel" => {
                if !channels.iter().any(|(id, _)| *id == d.peer_id) {
                    channels.push((d.peer_id, name_of("channel", d.peer_id)));
                }
            }
            "chat" => {
                if !chats.iter().any(|(id, _)| *id == d.peer_id) {
                    chats.push((d.peer_id, name_of("chat", d.peer_id)));
                }
            }
            "user" => {
                if !users.iter().any(|(id, _)| *id == d.peer_id) {
                    users.push((d.peer_id, name_of("user", d.peer_id)));
                }
            }
            _ => {}
        }
    }

    let total_groups = channels.len() + chats.len();
    let chan_ids: Vec<u32> = channels.iter().map(|(id, _)| *id).collect();
    let chat_ids: Vec<u32> = chats.iter().map(|(id, _)| *id).collect();

    if as_json {
        println!(
            "{{\"total_groups\":{},\"channels\":{},\"chats\":{},\"users\":{},\
             \"channel_ids\":{:?},\"chat_ids\":{:?},\
             \"channel_names\":[{}],\"chat_names\":[{}]}}",
            total_groups,
            channels.len(),
            chats.len(),
            users.len(),
            chan_ids,
            chat_ids,
            channels.iter().map(|(id, n)| format!("{{\"id\":{},\"name\":\"{}\"}}", id, json_escape(n))).collect::<Vec<_>>().join(","),
            chats.iter().map(|(id, n)| format!("{{\"id\":{},\"name\":\"{}\"}}", id, json_escape(n))).collect::<Vec<_>>().join(","),
        );
    } else {
        println!("=== groups and channels ===");
        println!("  groups total : {} (channels/supergroups {} + small groups {})",
                 total_groups, channels.len(), chats.len());
        println!("  private chats: {}", users.len());
        if !channels.is_empty() {
            println!("\n  --- channels / supergroups ({}) ---", channels.len());
            for (id, n) in &channels {
                println!("    {:<11} {}", id, if n.is_empty() { "(no name)" } else { n });
            }
        }
        if !chats.is_empty() {
            println!("\n  --- small groups ({}) ---", chats.len());
            for (id, n) in &chats {
                println!("    {:<11} {}", id, if n.is_empty() { "(no name)" } else { n });
            }
        }
    }
    Ok(())
}


// ---------------------------------------------------------------------------
// 10. dialogs — the real dialog list (parsed Dialog structs)
// ---------------------------------------------------------------------------
pub fn cmd_dialogs(conn: &mut PotatoConnection, limit: i32, as_json: bool) -> Result<(), String> {
    let raw = conn.invoke(&build_get_dialogs_req(limit))?;
    let (items, entities) = types::parse_dialogs_full(&raw)?;

    // Item 14: Potato's messages.getDialogs **ignores limit entirely**
    // (passing 12 still returned 34; changing offset_id returned the same batch; the server has no cursor paging).
    // The server cannot be changed, so the client honors the --limit contract here:
    // accept whatever the server returns, but print only as many rows as the caller asked for.
    let server_total = items.len();
    let items: Vec<_> = if limit > 0 && (limit as usize) < items.len() {
        items.into_iter().take(limit as usize).collect()
    } else {
        items
    };

    // (type, id) -> display name
    let lookup: std::collections::HashMap<(&str, u32), &str> = entities
        .iter()
        .map(|e| ((e.ptype, e.id), e.name.as_str()))
        .collect();

    if as_json {
        println!("[");
        for (i, d) in items.iter().enumerate() {
            let comma = if i + 1 < items.len() { "," } else { "" };
            let name = lookup.get(&(d.ptype, d.peer_id)).copied().unwrap_or("");
            println!(
                "  {{\"type\":\"{}\",\"peer_id\":{},\"name\":\"{}\",\"top_message\":{},\"unread\":{},\"mentions\":{}}}{}",
                d.ptype, d.peer_id, json_escape(name), d.top_message, d.unread, d.mentions, comma
            );
        }
        println!("]");
    } else {
        if server_total > items.len() {
            println!(
                "=== Dialogs (showing {} / server returned {} dialogs) ===",
                items.len(),
                server_total
            );
        } else {
            println!("=== Dialogs ({} dialogs) ===", items.len());
        }
        println!();
        for d in &items {
            let name = lookup.get(&(d.ptype, d.peer_id)).copied().unwrap_or("(no name)");
            let unread_mark = if d.unread > 0 {
                format!(" [unread {}]", d.unread)
            } else {
                String::new()
            };
            println!("  {:<8} {:<10} {}{}", d.ptype, d.peer_id, name, unread_mark);
            println!(
                "           top={} mentions={}",
                d.top_message, d.mentions
            );
        }
    }
    Ok(())
}



// ---------------------------------------------------------------------------
// 10f. chatinfo — dialog details
// ---------------------------------------------------------------------------
/// Find a constructor offset inside raw bytes (for tolerant parsing).
fn find_ctor_pos(raw: &[u8], want: u32) -> Option<usize> {
    let pat = want.to_le_bytes();
    (0..raw.len().saturating_sub(3)).find(|&p| &raw[p..p + 4] == &pat)
}

pub fn cmd_chatinfo(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    as_json: bool,
) -> Result<(), String> {
    let (spec, ah) = resolve_or_name(conn, peer_arg)?;
    let (mut ptype, mut pid) = if spec == "self" {
        ("user".to_string(), 0u32)
    } else {
        (
            spec.split_once('_').map(|(t, _)| t).unwrap_or("").to_string(),
            spec.rsplit_once('_').and_then(|(_, i)| i.parse::<u32>().ok()).unwrap_or(0),
        )
    };

    // ① Name: self via users.getUsers([inputUserSelf]); everyone else via the getDialogs entity table
    let mut name = String::new();
    if spec == "self" {
        let mut w2 = TLWriter::new();
        w2.ctor(schema::find_ctor("users.getUsers").unwrap());
        w2.ctor(types::C_VECTOR).int(1).ctor(0xF7C1B13F); // inputUserSelf
        if let Ok(raw2) = conn.invoke(&w2.build()) {
            let ents = types::parse_container_entities(&raw2);
            if let Some(e) = ents.first() {
                pid = e.id;
                name = e.name.clone();
            }
        }
        if name.is_empty() {
            name = "Saved Messages".to_string();
        }
    } else {
        let raw = conn.invoke(&build_get_dialogs_req(100))?;
        let (_, entities) = types::parse_dialogs_full(&raw)?;
        if let Some(e) = entities.iter().find(|e| e.ptype == ptype && e.id == pid) {
            name = e.name.clone();
        }
    }

    // ② Latest activity (getHistory limit=1; container entities fill in a missing name)
    let (last_date, last_text, last_from) = {
        let mut w = TLWriter::new();
        w.ctor(schema::find_ctor("messages.getHistory").unwrap());
        write_input_peer(&mut w, &spec, ah)?;
        w.int(0); w.int(0); w.int(0); w.int(1); w.int(0); w.int(0); w.int(0);
        let raw = conn.invoke(&w.build())?;
        let ent_names = name_map_from_container(&raw);
        if name.is_empty() {
            if let Some(n) = ent_names.get(&(ptype.as_str(), pid)) {
                name = n.clone();
            }
        }
        let msgs = types::parse_messages_container(&raw)?;
        match msgs.first() {
            Some(m) => (
                format_ts(m.date_unix),
                display_text(m).chars().take(120).collect::<String>(),
                human_from_id(&ent_names, m.from_id),
            ),
            None => ("-".to_string(), String::new(), "-".to_string()),
        }
    };

    // ③ Member count (channels use getParticipants; chats use getFullChat)
    let mut members: Option<i32> = None;
    if ptype == "channel" {
        let mut w = TLWriter::new();
        w.ctor(schema::find_ctor("channels.getParticipants").unwrap());
        w.ctor(0xAFEB712E);
        w.int(pid as i32);
        w.ulong(ah);
        w.ctor(0xDE3F3C79); // channelParticipantsRecent
        w.int(0);
        w.int(1); // fetch 1 member; the count field is the total
        w.long(0);
        if let Ok(raw) = conn.invoke(&w.build()) {
            if raw.len() >= 4
                && u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]]) == 0xF56EE2A8
            {
                let mut r = TLReader::new(&raw);
                r.ctor().ok();
                members = r.int().ok();
            }
        }
    } else if ptype == "chat" {
        let mut w = TLWriter::new();
        w.ctor(schema::find_ctor("messages.getFullChat").unwrap());
        w.int(pid as i32);
        if let Ok(raw) = conn.invoke(&w.build()) {
            if raw.len() >= 4
                && u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]]) != 0x2144CA19
            {
                members = Some(parse_user_dict(&raw).len() as i32);
            }
        }
    }
    let _ = &mut ptype;

    // ④ about (channels.getFullChannel -> tolerant parse of chatFull#1AFC49A4; failure is non-fatal)
    let mut about = String::new();
    if ptype == "channel" {
        let mut w = TLWriter::new();
        w.ctor(schema::find_ctor("channels.getFullChannel").unwrap());
        w.ctor(0xAFEB712E);
        w.int(pid as i32);
        w.ulong(ah);
        if let Ok(raw) = conn.invoke(&w.build()) {
            if let Some(pos) = find_ctor_pos(&raw, 0x1AFC49A4) {
                let mut r = TLReader::new(&raw[pos..]);
                r.ctor().ok();
                let _flags = r.int().ok();
                let _id = r.int().ok();
                if let Ok(a) = r.string() {
                    about = a;
                }
            }
        }
    }

    let members_disp = members.map(|v| v.to_string()).unwrap_or_else(|| "n/a".to_string());
    if as_json {
        println!(
            "{{\"peer\":\"{}\",\"name\":\"{}\",\"type\":\"{}\",\"members\":\"{}\",\"about\":\"{}\",\"last_date\":\"{}\",\"last_from\":\"{}\",\"last_text\":\"{}\"}}",
            spec,
            json_escape(&name),
            ptype,
            members_disp,
            json_escape(&about),
            last_date,
            json_escape(&last_from),
            json_escape(&last_text)
        );
    } else {
        println!("=== chat info {} \"{}\" ===", spec, name);
        println!("  type        : {}", ptype);
        println!("  members     : {}", members_disp);
        println!("  about       : {}", if about.is_empty() { "-" } else { &about });
        println!("  last        : {} from:{}", last_date, last_from);
        println!("  last text   : {}", if last_text.is_empty() { "-" } else { &last_text });
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// 10g. readall — mark every unread dialog as read
// ---------------------------------------------------------------------------
pub fn cmd_readall(conn: &mut PotatoConnection, as_json: bool) -> Result<(), String> {
    let raw = conn.invoke(&build_get_dialogs_req(100))?;
    let (items, entities) = types::parse_dialogs_full(&raw)?;
    let mut ah_map: std::collections::HashMap<(&str, u32), u64> = std::collections::HashMap::new();
    let mut name_map: std::collections::HashMap<(&str, u32), &str> = std::collections::HashMap::new();
    for e in &entities {
        ah_map.insert((e.ptype, e.id), e.access_hash);
        name_map.insert((e.ptype, e.id), e.name.as_str());
    }

    let targets: Vec<_> = items
        .iter()
        .filter(|d| d.unread > 0 || d.mentions > 0)
        .collect();
    let total_unread: u32 = targets.iter().map(|d| d.unread).sum();
    let mut done = 0usize;
    let mut fails: Vec<String> = Vec::new();

    for d in &targets {
        let spec = format!("{}_{}", d.ptype, d.peer_id);
        let a = ah_map.get(&(d.ptype, d.peer_id)).copied().unwrap_or(0);
        let mut w2 = TLWriter::new();
        if d.ptype == "channel" {
            w2.ctor(schema::find_ctor("channels.readHistory").unwrap());
            // InputChannel = ctor + id:int + access_hash:long (same fix as cmd_read)
            w2.ctor(0xAFEB712E).int(d.peer_id as i32).ulong(a);
            w2.int(0);
        } else {
            w2.ctor(schema::find_ctor("messages.readHistory").unwrap());
            write_input_peer(&mut w2, &spec, a)?;
            w2.int(0);
        }
        match conn.invoke(&w2.build()) {
            Ok(_) => done += 1,
            Err(e) => fails.push(format!("{}: {}", spec, e)),
        }
        if d.mentions > 0 {
            let mut w3 = TLWriter::new();
            w3.ctor(schema::find_ctor("messages.readMentions").unwrap());
            write_input_peer(&mut w3, &spec, a)?;
            let _ = conn.invoke(&w3.build());
        }
    }

    if as_json {
        println!(
            "{{\"status\":\"readall\",\"targets\":{},\"done\":{},\"total_unread\":{},\"failed\":[{}]}}",
            targets.len(),
            done,
            total_unread,
            fails.iter().map(|s| format!("\"{}\"", json_escape(s))).collect::<Vec<_>>().join(",")
        );
    } else if fails.is_empty() {
        println!("marked {} dialogs read ({} unread messages)", done, total_unread);
    } else {
        println!("marked {} / {} dialogs read; failed: {}", done, targets.len(), fails.join("; "));
    }
    Ok(())
}
