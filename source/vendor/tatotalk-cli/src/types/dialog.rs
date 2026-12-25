use crate::tl::TLReader;

#[allow(unused_imports)]
use super::*;

pub fn parse_dialogs_scan(raw: &[u8]) -> Result<(Vec<DialogItem>, Vec<EntityName>), String> {
    let pat1 = C_DIALOG.to_le_bytes();
    let pat2 = C_DIALOG_V2.to_le_bytes();
    let mut items: Vec<DialogItem> = Vec::new();
    let mut pos = 0usize;
    while pos + 8 <= raw.len() {
        if raw[pos..pos + 4] == pat1 || raw[pos..pos + 4] == pat2 {
            let mut d = TLReader::new(raw);
            d.pos = pos;
            if d.ctor().ok().map(is_dialog_ctor).unwrap_or(false) {
                let _flags = d.int().ok();
                if let Ok(pctor) = d.ctor() {
                    if let Ok(peer_id) = d.uint() {
                        let ptype = match pctor {
                            C_PEER_USER => "user",
                            C_PEER_CHAT => "chat",
                            C_PEER_CHANNEL => "channel",
                            _ => "peer",
                        };
                        let top_message = d.int().unwrap_or(0) as u32;
                        let _ri = d.int().unwrap_or(0);
                        let _ro = d.int().unwrap_or(0);
                        let unread = d.int().unwrap_or(0) as u32;
                        let mentions = d.int().unwrap_or(0) as u32;
                        if peer_id > 0 || top_message > 0 {
                            if !items.iter().any(|x| x.peer_id == peer_id && x.ptype == ptype) {
                                items.push(DialogItem { ptype, peer_id, top_message, unread, mentions });
                            }
                        }
                    }
                }
            }
            pos += 4;
        } else {
            pos += 4;
        }
    }
    let entities = parse_container_entities(raw);
    Ok((items, entities))
}

pub fn parse_dialogs_full(raw: &[u8]) -> Result<(Vec<DialogItem>, Vec<EntityName>), String> {
    let mut r = TLReader::new(raw);
    let ctor = r.ctor().map_err(|e| e.to_string())?;
    if ctor == C_MESSAGES_DIALOGS_SLICE {
        let _total_count = r.int().map_err(|e| e.to_string())?;
    } else if ctor != C_MESSAGES_DIALOGS {
        return Err(format!("not messages.dialogs: 0x{:08X}", ctor));
    }

    // ---- ① dialogs ----
    // Dialog is variable-length (observed 52 or 56 bytes; the tail changes with flags),
    // so it cannot be walked at a fixed stride. Instead:
    //   1. scan the dialogs region for every dialog constructor and use those offsets as bounds
    //   2. parse the first 7 fixed-length fields of each dialog from its own start
    // Region end = the offset after counting n constructors from the start (the messages vector).
    if r.ctor().map_err(|e| e.to_string())? != C_VECTOR {
        return Err("expected dialogs vector".to_string());
    }
    let n = r.int().map_err(|e| e.to_string())? as usize;
    let region_start = r.pos;

    let pat1 = C_DIALOG.to_le_bytes();
    let pat2 = C_DIALOG_V2.to_le_bytes();
    let mut starts = Vec::new();
    let mut probe = region_start;
    while probe + 4 <= raw.len() && starts.len() < n {
        if raw[probe..probe + 4] == pat1 || raw[probe..probe + 4] == pat2 {
            starts.push(probe);
            probe += 4;
        } else {
            probe += 4;
        }
    }
    if starts.len() != n {
        return Err(format!(
            "dialogs parse failed: expected {} dialogs, found {} constructors",
            n,
            starts.len()
        ));
    }

    let mut dialogs = Vec::with_capacity(n);
    for &s in &starts {
        let mut d = TLReader::new(raw);
        d.pos = s;
        if !d.ctor().ok().map(is_dialog_ctor).unwrap_or(false) {
            continue;
        }
        let _flags = d.int().map_err(|e| e.to_string())?;
        let pctor = d.ctor().map_err(|e| e.to_string())?;
        let peer_id = d.uint().map_err(|e| e.to_string())?;
        let ptype = match pctor {
            C_PEER_USER => "user",
            C_PEER_CHAT => "chat",
            C_PEER_CHANNEL => "channel",
            _ => "peer",
        };
        let top_message = d.int().unwrap_or(0) as u32;
        let _read_inbox = d.int().unwrap_or(0);
        let _read_outbox = d.int().unwrap_or(0);
        let unread = d.int().unwrap_or(0) as u32;
        let mentions = d.int().unwrap_or(0) as u32;
        dialogs.push(DialogItem { ptype, peer_id, top_message, unread, mentions });
    }

    // Skip the dialog region and land on the messages vector
    r.pos = *starts.last().unwrap_or(&region_start);
    // From the last dialog start, search forward for the messages vector
    let vpat = C_VECTOR.to_le_bytes();
    let mut p2 = r.pos;
    while p2 + 8 <= raw.len() {
        if raw[p2..p2 + 4] == vpat {
            break;
        }
        p2 += 4;
    }
    r.pos = p2;

    // ---- messages: skip ----
    // The server ignores limit and returns every dialog at once.
    // The end of the messages region cannot be found by counting n_msg constructors:
    // message bodies can also contain the 0x81FF9C4A bytes. Use a stabler check:
    // the chats vector count equals the number of unique channel+chat peers in dialogs,
    // and that count locates the vector.
    if r.ctor().map_err(|e| e.to_string())? != C_VECTOR {
        return Err("expected messages vector".to_string());
    }
    let _n_msg = r.int().map_err(|e| e.to_string())?;
    let msg_region_start = r.pos;

    // Count unique channel/chat peers in dialogs; that is the expected chats length
    let mut expect_chats: Vec<u32> = dialogs
        .iter()
        .filter(|d| d.ptype == "channel" || d.ptype == "chat")
        .map(|d| d.peer_id)
        .collect();
    expect_chats.sort_unstable();
    expect_chats.dedup();
    let expect_chat_count = expect_chats.len();

    // After the messages region, find a vector whose count == expect_chat_count and whose next ctor is a valid chat
    let vpat = C_VECTOR.to_le_bytes();
    let mut located = None;
    let mut fallback = None;
    let mut p = msg_region_start;
    while p + 12 <= raw.len() {
        if raw[p..p + 4] == vpat {
            let cnt = u32::from_le_bytes([raw[p + 4], raw[p + 5], raw[p + 6], raw[p + 7]]) as usize;
            // The next ctor (or nothing, when count=0) must be a valid chat ctor
            let chat_head = if cnt == 0 {
                true
            } else if p + 12 <= raw.len() {
                let c = u32::from_le_bytes([raw[p + 8], raw[p + 9], raw[p + 10], raw[p + 11]]);
                is_chat_ctor(c)
            } else {
                false
            };
            if chat_head && fallback.is_none() {
                // A dialog may reference a chat the server omits, so the count
                // is a hint. The first chat-headed vector after the messages
                // region is still the chats vector; entity ctors do not occur
                // inside message bodies.
                fallback = Some(p);
            }
            if chat_head && cnt == expect_chat_count {
                located = Some(p);
                break;
                }
            }
        p += 4;
    }
    let found = located.or(fallback);
    match found {
        Some(pos) => r.pos = pos,
        None => {
            return Err(format!(
                "failed to locate chats vector (expected {} chat/channel, response {} bytes)",
                expect_chat_count,
                raw.len()
            ))
        }
    }

    // ---- ③ chats ----
    // After a chat/channel title there is a variable-length tail (photo/date/username/...),
    // which cannot be skipped field by field. Read only the first 5 fields for the name;
    // the next record starts at the next valid entity constructor.
    let mut entities = Vec::new();
    if r.remaining() >= 8 && r.peek_uint() == Some(C_VECTOR) {
        r.ctor().ok();
        let n_chat = r.int().unwrap_or(0) as usize;
        let region_start = r.pos;
        let mut starts = scan_entity_starts(raw, region_start, n_chat, true);
        starts.sort_unstable();
        starts.truncate(n_chat);
        for &s in &starts {
            let mut rr = TLReader::new(raw);
            rr.pos = s;
            if let Some(e) = read_chat_entity(&mut rr) {
                entities.push(e);
            }
        }
        // Advance past the end of the chats region
        if let Some(&last) = starts.last() {
            r.pos = last;
            // From the last chat start, search forward for the users vector
            let vpat = C_VECTOR.to_le_bytes();
            let mut p = r.pos;
            while p + 8 <= raw.len() {
                if raw[p..p + 4] == vpat {
                    break;
                }
                p += 4;
            }
            r.pos = p;
        }
    }

    // ---- ④ users ----
    if r.remaining() >= 8 && r.peek_uint() == Some(C_VECTOR) {
        r.ctor().ok();
        let n_user = r.int().unwrap_or(0) as usize;
        let region_start = r.pos;
        let mut starts = scan_entity_starts(raw, region_start, n_user, false);
        starts.sort_unstable();
        starts.truncate(n_user);
        for &s in &starts {
            let mut rr = TLReader::new(raw);
            rr.pos = s;
            if let Some(e) = read_user_entity(&mut rr) {
                entities.push(e);
            }
        }
    }

    Ok((dialogs, entities))
}

/// Scan forward from `from` and collect at most `want` offsets of valid entity constructors.
/// `chats=true` accepts channel/chat; otherwise accept user.

pub fn parse_dialogs(raw: &[u8]) -> Result<Vec<DialogItem>, String> {
    let mut r = TLReader::new(raw);
    let ctor = r.ctor().map_err(|e| e.to_string())?;
    if ctor == C_MESSAGES_DIALOGS_SLICE {
        let _total_count = r.int().map_err(|e| e.to_string())?;
    } else if ctor != C_MESSAGES_DIALOGS {
        return Err(format!("not messages.dialogs: 0x{:08X}", ctor));
    }

    let vec_ctor = r.ctor().map_err(|e| e.to_string())?;
    if vec_ctor != C_VECTOR {
        return Err(format!("expected dialogs vector, got 0x{:08X}", vec_ctor));
    }
    let n = r.int().map_err(|e| e.to_string())? as usize;

    let out = Vec::with_capacity(n);
    // Dialog has a variable-length tail and cannot be skipped field by field; scan for ctor offsets instead.
    let pat1 = C_DIALOG.to_le_bytes();
    let pat2 = C_DIALOG_V2.to_le_bytes();
    let mut starts = Vec::new();
    let mut pos = r.pos;
    while pos + 12 <= raw.len() {
        if raw[pos..pos + 4] == pat1 || raw[pos..pos + 4] == pat2 {
            starts.push(pos);
            pos += 4;
        } else {
            pos += 4;
        }
    }
    starts.truncate(n);

    let mut items = out;
    for &s in &starts {
        let mut d = TLReader::new(raw);
        d.pos = s;
        if d.ctor().ok() != Some(C_DIALOG) {
            continue;
        }
        let _flags = match d.int() { Ok(v) => v, Err(_) => continue };
        let pctor = match d.ctor() { Ok(v) => v, Err(_) => continue };
        let peer_id = match d.uint() { Ok(v) => v, Err(_) => continue };
        let ptype = match pctor {
            C_PEER_USER => "user",
            C_PEER_CHAT => "chat",
            C_PEER_CHANNEL => "channel",
            _ => "peer",
        };
        let top_message = d.int().unwrap_or(0) as u32;
        let _read_inbox = d.int().unwrap_or(0);
        let _read_outbox = d.int().unwrap_or(0);
        let unread = d.int().unwrap_or(0) as u32;
        let mentions = d.int().unwrap_or(0) as u32;

        items.push(DialogItem {
            ptype,
            peer_id,
            top_message,
            unread,
            mentions,
        });
    }

    Ok(items)
}


