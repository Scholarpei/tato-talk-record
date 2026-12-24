use crate::tl::TLReader;

#[allow(unused_imports)]
use super::*;

pub fn parse_container_entities(raw: &[u8]) -> Vec<EntityName> {
    let pat_user_std = C_USER.to_le_bytes();
    let pat_user_old = C_USER_POTATO.to_le_bytes();
    let pat_chat = C_CHAT.to_le_bytes();
    let pat_channel = C_CHANNEL.to_le_bytes();
    let mut out: Vec<EntityName> = Vec::new();
    let mut pos = 0usize;
    while pos + 20 <= raw.len() {
        let four = &raw[pos..pos + 4];
        let is_user = four == &pat_user_std || four == &pat_user_old;
        let is_chat = four == &pat_chat || four == &pat_channel;
        if is_user || is_chat {
            let mut r = TLReader::new(&raw[pos..]);
            let ent = if is_user {
                read_user_entity_strict(&mut r)
            } else {
                read_chat_entity_strict(&mut r)
            };
            if let Some(e) = ent {
                if !e.name.is_empty() && e.id > 0 && e.access_hash != 0
                    && !out.iter().any(|x| x.ptype == e.ptype && x.id == e.id)
                {
                    out.push(e);
                }
            }
        }
        pos += 4;
    }
    out
}

/// Scan every valid user in any container response (accepts 0x2E13F4C3 and 0xBCB626C1), for commands such as members that only need (id, name).
pub fn parse_users_from_raw(raw: &[u8]) -> Vec<(u32, String)> {
    let pat_std = C_USER.to_le_bytes();
    let pat_old = C_USER_POTATO.to_le_bytes();
    let mut out: Vec<(u32, String)> = Vec::new();
    let mut pos = 0usize;
    while pos + 16 <= raw.len() {
        let four = &raw[pos..pos + 4];
        if four == &pat_std || four == &pat_old {
            let mut r = TLReader::new(&raw[pos..]);
            if let Some(e) = read_user_entity_inner(&mut r, true, false) {
                if !e.name.is_empty() && !out.iter().any(|(id, _)| *id == e.id) {
                    out.push((e.id, e.name));
                }
            }
        }
        pos += 4;
    }
    out
}

fn read_opt_tl_string(r: &mut TLReader, present: bool, strict_utf8: bool) -> Option<String> {
    if !present {
        return Some(String::new());
    }
    if strict_utf8 {
        let raw_s = r.bytes().ok()?;
        String::from_utf8(raw_s).ok()
    } else {
        Some(r.string().unwrap_or_default())
    }
}

/// Shared core for user#2E13F4C3 / user#BCB626C1 / userEmpty#200250BA.
fn read_user_entity_inner(
    r: &mut TLReader,
    strict: bool,
    allow_empty_ctor: bool,
) -> Option<EntityName> {
    let pos0 = r.pos;
    let c = r.ctor().ok()?;
    if c == C_USER_EMPTY {
        if allow_empty_ctor {
            let id = r.uint().ok()?;
            return Some(EntityName { ptype: "user", id, access_hash: 0, name: String::new() });
        }
        r.pos = pos0;
        return None;
    }
    if c == C_USER_POTATO {
        let _flags = r.int().ok()?;
        let _f_04 = r.int().ok()?;
        let id = r.uint().ok()?;
        let access_hash = r.ulong().ok()?;
        let name = read_opt_tl_string(r, true, strict)?;
        let trimmed = name.trim().to_string();
        if strict && (trimmed.is_empty() || id == 0 || access_hash == 0) {
            return None;
        }
        return Some(EntityName { ptype: "user", id, access_hash, name: trimmed });
    }
    if c == C_USER {
        let flags = r.uint().ok()?;
        let id = r.uint().ok()?;
        if id == 0 {
            return None;
        }
        let has_hash = (flags & 0x1) != 0;
        let access_hash = if has_hash { r.ulong().ok()? } else { 0 };
        if strict && has_hash && access_hash == 0 {
            return None;
        }
        let first = read_opt_tl_string(r, (flags & 0x2) != 0, strict)?;
        let last = read_opt_tl_string(r, (flags & 0x4) != 0, strict)?;
        let username = read_opt_tl_string(r, (flags & 0x8) != 0, strict)?;
        let display = [first.trim(), username.trim(), last.trim()]
            .into_iter()
            .find(|s| !s.is_empty())
            .unwrap_or("")
            .to_string();
        if strict && display.is_empty() {
            return None;
        }
        return Some(EntityName { ptype: "user", id, access_hash, name: display });
    }
    r.pos = pos0;
    None
}

/// Strict read_user_entity: the name must be valid non-empty UTF-8 (guards against scan false positives).
pub(super) fn read_user_entity_strict(r: &mut TLReader) -> Option<EntityName> {
    let e = read_user_entity_inner(r, true, false)?;
    if e.access_hash == 0 {
        return None;
    }
    Some(e)
}

/// Strict read_chat_entity.
pub(super) fn read_chat_entity_strict(r: &mut TLReader) -> Option<EntityName> {
    let c = r.ctor().ok()?;
    let ptype = if c == C_CHANNEL { "channel" } else if c == C_CHAT { "chat" } else { return None; };
    let _flags = r.int().ok()?;
    let id = r.uint().ok()?;
    let access_hash = r.ulong().ok()?;
    let raw_title = r.bytes().ok()?;
    let title = String::from_utf8(raw_title).ok()?;
    if title.trim().is_empty() || id == 0 || access_hash == 0 {
        return None;
    }
    Some(EntityName { ptype, id, access_hash, name: title.trim().to_string() })
}

/// Extract a caption from a media record: find the first tail sentinel 0x4F2B9479,
/// then take the TL string packed against it (skip ≤3 bytes of alignment padding; 1- or 4-byte length prefix).
/// The content must fill exactly up to the sentinel and be valid UTF-8, otherwise return None (miss rather than misread).

pub struct ResolvedContact {
    pub name: String,
    pub ptype: &'static str,
    pub peer_id: u32,
    pub user_id: u32,
}

pub fn parse_contacts_found(raw: &[u8]) -> Result<Vec<ResolvedContact>, String> {
    let mut r = TLReader::new(raw);
    let ctor = r.ctor().map_err(|e| e.to_string())?;
    if ctor != C_CONTACTS_FOUND {
        return Err(format!("not contacts.found: 0x{:08X}", ctor));
    }

    let mut peers = Vec::new();
    if r.ctor().ok() == Some(C_VECTOR) {
        let n = r.int().unwrap_or(0) as usize;
        for _ in 0..n {
            let pos = r.pos;
            if r.ctor().ok() != Some(C_PEER_USER) { r.pos = pos; break; }
            let user_id = r.uint().unwrap_or(0);
            let peer_ctor = r.uint().unwrap_or(0);
            let peer_id = r.uint().unwrap_or(0);
            let ptype = match peer_ctor {
                C_PEER_CHANNEL => "channel",
                C_PEER_CHAT => "chat",
                C_PEER_USER => "user",
                _ => "peer",
            };
            peers.push((user_id, ptype, peer_id));
        }
    }

    let mut names = Vec::new();
    if r.remaining() >= 8 && r.peek_uint() == Some(C_VECTOR) {
        r.ctor().ok();
        let n = r.int().unwrap_or(0) as usize;
        for _ in 0..n {
            let pos = r.pos;
            if r.uint().unwrap_or(0) != 0x450B7115 { let _ = pos; break; }
            r.uint().ok(); // flags
            let peer_id = r.uint().unwrap_or(0);
            r.uint().ok();
            r.uint().ok();
            let name = r.string().unwrap_or_default();
            names.push((peer_id, name));
        }
    }

    let mut out = Vec::new();
    for (user_id, ptype, peer_id) in peers {
        let name = names.iter().find(|(pid, _)| *pid == peer_id)
            .map(|(_, n)| n.clone())
            .unwrap_or_default();
        out.push(ResolvedContact {
            name,
            ptype,
            peer_id,
            user_id,
        });
    }

    Ok(out)
}

/// Name entry for one chat, channel, or user
#[derive(Debug, Clone)]
pub struct EntityName {
    pub ptype: &'static str,
    pub id: u32,
    pub access_hash: u64,
    pub name: String,
}

/// Sequentially parse `messages.dialogs#B1636607`:
///   dialogs:vector<Dialog> | messages:vector<Message> | chats:vector<Chat> | users:vector<User>
///
/// Byte-level check (2026-11-13, limit=6, real response of 13676 bytes):
///   0x0000 messages.dialogs / 0x0004 vector(34) / 0x000c first dialog
///   0x0768 messages vector(34) / 0x2944 chats vector(26) / 0x3554 users vector(0)
///
/// Brute-force constructor scanning used to treat bytes inside a message body as a chat start,
/// so the entity tables must advance by count, not by scanning.
/// Fallback dialogs parser: the container does not have to be messages.dialogs.
/// Used for similarly laid-out containers such as messages.peerDialogs#3371C354 (the getPinnedDialogs response):
/// scan dialog#D58A08C6 constructors one by one, then scan the entity tables.

pub(super) fn scan_entity_starts(raw: &[u8], from: usize, want: usize, chats: bool) -> Vec<usize> {
    let mut out = Vec::new();
    let mut pos = from;
    while pos + 4 <= raw.len() && out.len() < want {
        let c = u32::from_le_bytes([raw[pos], raw[pos + 1], raw[pos + 2], raw[pos + 3]]);
        let ok = if chats {
            matches!(
                c,
                C_CHANNEL | C_CHANNEL_FORBIDDEN | C_CHAT | C_CHAT_FORBIDDEN | C_CHAT_EMPTY
            )
        } else {
            matches!(c, C_USER | C_USER_POTATO | C_USER_EMPTY)
        };
        if ok {
            out.push(pos);
            pos += 4;
        } else {
            pos += 4;
        }
    }
    out
}

/// `channel#450B7115` / `chat#B7E37196`.
///
/// The first 5 fields are fixed-length and verified (2026-11-13, chats vector @0x2944):
///   ctor(4) | flags:int(4) | id:int(4) | access_hash:long(8) | title:string
///   Example: ctor=0x450B7115 flags=0x22500 id=20000001
///       access_hash=0x1122334455667788 title="Demo Group"
///
/// After title there is a variable-length tail (photo / date / username / restriction_reason, ...).
/// Read only through title; the caller skips the tail by scanning for the next entity constructor.
pub(super) fn read_chat_entity(r: &mut TLReader) -> Option<EntityName> {
    let pos0 = r.pos;
    let c = r.ctor().ok()?;
    let ptype = match c {
        C_CHANNEL | C_CHANNEL_FORBIDDEN => "channel",
        C_CHAT | C_CHAT_FORBIDDEN => "chat",
        C_CHAT_EMPTY => {
            let id = r.uint().ok()?;
            return Some(EntityName { ptype: "chat", id, access_hash: 0, name: String::new() });
        }
        _ => {
            r.pos = pos0;
            return None;
        }
    };
    let _flags = r.int().ok()?;
    let id = r.uint().ok()?;
    let access_hash = r.ulong().ok()?;
    let name = r.string().ok()?;
    Some(EntityName { ptype, id, access_hash, name: name.trim().to_string() })
}

/// Accepts `user#2E13F4C3` (current standard layout) and `user#BCB626C1` (legacy, includes `f_04`).
pub(super) fn read_user_entity(r: &mut TLReader) -> Option<EntityName> {
    read_user_entity_inner(r, false, true)
}
