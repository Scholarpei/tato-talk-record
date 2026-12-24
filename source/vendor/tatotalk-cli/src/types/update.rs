#[allow(unused_imports)]
use super::*;

// ---- "new message" updates inside an updates container ----
// ---- "new message" updates inside an updates container ----
//   updateNewMessage        = 0x1F2B0AFD  ✓ (original value was correct)
//   updateNewChannelMessage = **0x62BA04D9** (was written 0x9E84BC99, which does not exist in the schema)
//   updateNewMessages(0x4E5D4E35) / updateNewChannelMessages — neither exists in the schema; removed
//   0x62D6B459 is **msgs_ack**; it was treated as a "channel new message" → false positive
pub const C_UPDATE_NEW_MESSAGE: u32 = 0x1F2B0AFD;
pub const C_UPDATE_NEW_CHANNEL_MESSAGE: u32 = 0x62BA04D9;

// ---- live status (peer is typing / uploading a file), 2026-11-19 ----
pub const C_UPDATE_USER_TYPING: u32 = 0x5C486927; // {user_id:int, action:SendMessageAction}
pub const C_UPDATE_CHAT_USER_TYPING: u32 = 0x9A65EA1F; // {chat_id:int, user_id:int, action}

/// One live activity event (typing / upload_*).
#[derive(Debug, Clone)]
pub struct Activity {
    pub kind: String,
    pub user_id: u32,
    pub chat_id: u32, // 0 = unknown (private typing has no chat_id)
}

/// Draft sync: text the peer typed in the composer (updateDraftMessage; the Potato server does push this).
#[derive(Debug, Clone)]
pub struct DraftInfo {
    pub peer_id: u32,
    /// Peer type: user / chat / channel (from the peer ctor; distinguishes user_123 from channel_123)
    pub ptype: &'static str,
    pub text: String,
}

/// Join peer type + id into a spec matching the msglog filename (channel_20000001 / user_10000001).
pub fn peer_spec(ptype: &str, id: u32) -> String {
    format!("{}_{}", ptype, id)
}

pub const C_UPDATE_DRAFT: u32 = 0xEE2BB969;
const C_DRAFT_MESSAGE: u32 = 0xFD8E711F; // has text
const C_DRAFT_EMPTY: u32 = 0xBA4BAEC5; // cleared

/// Parse updateDraftMessage into the text the peer is typing.
/// Observed layout (group channel):
///   updates#74AE4240 { Vector(1){ updateDraftMessage#EE2BB969 { peer{ctor,id}, draft{ctor,flags?,string}, date } }, ... }
///   draft ctor 0xFD8E711F = has text (a TL string follows when flags=0); 0xBA4BAEC5 = cleared.
pub fn parse_draft(body: &[u8]) -> Option<DraftInfo> {
    let needle = C_UPDATE_DRAFT.to_le_bytes();
    let pos = body.windows(4).position(|w| w == needle)?;
    let mut p = pos + 4;
    let peer_ctor = rd_u32(body, p)?;
    let peer_id = rd_u32(body, p + 4)?;
    // Peer type: distinguish user_123 from channel_123 (only the numeric id was stored before, so private and group chats collided)
    let ptype = match peer_ctor {
        C_PEER_USER => "user",
        C_PEER_CHANNEL => "channel",
        C_PEER_CHAT => "chat",
        _ => "unknown",
    };
    p += 8;
    let draft_ctor = rd_u32(body, p)?;
    p += 4;
    if draft_ctor == C_DRAFT_EMPTY {
        return Some(DraftInfo {
            peer_id,
            ptype,
            text: String::new(),
        });
    }
    if draft_ctor != C_DRAFT_MESSAGE {
        return None;
    }
    let flags = rd_u32(body, p)?;
    p += 4;
    if flags & 1 != 0 {
        p += 4; // reply_to_msg_id
    }
    if p >= body.len() {
        return None;
    }
    let lb = body[p] as usize;
    let (start, n) = if lb < 254 {
        (p + 1, lb)
    } else if body.len() >= p + 4 {
        (
            p + 4,
            (body[p + 1] as usize) | ((body[p + 2] as usize) << 8) | ((body[p + 3] as usize) << 16),
        )
    } else {
        return None;
    };
    let end = (start + n).min(body.len());
    Some(DraftInfo {
        peer_id,
        ptype,
        text: String::from_utf8_lossy(&body[start..end]).to_string(),
    })
}


fn rd_u32(b: &[u8], off: usize) -> Option<u32> {
    if b.len() < off + 4 {
        return None;
    }
    Some(u32::from_le_bytes([b[off], b[off + 1], b[off + 2], b[off + 3]]))
}

fn action_kind(c: u32) -> Option<&'static str> {
    match c {
        0x16BF744E => Some("typing"),          // sendMessageTypingAction
        0xAA0CD9E4 => Some("upload_document"), // sendMessageUploadDocumentAction (uploading document)
        0xD1D34A26 => Some("upload_photo"),
        0xE9763AEC => Some("upload_video"),
        0xF351D7AB => Some("upload_audio"),
        0x243E1C66 => Some("upload_round"),
        0xFD5EC8F5 => Some("cancel"), // sendMessageCancelAction
        _ => None,
    }
}

/// Extract typing / upload status from a server-pushed updates packet.
/// Supports: an updates container (first update only), updateShort, and bare updateUserTyping / updateChatUserTyping.
/// Unknown update types cannot be skipped safely, so a mixed container parses only the first update: under-report rather than mis-report.
pub fn parse_activities(body: &[u8]) -> Vec<Activity> {
    let mut out = Vec::new();
    let ctor = match rd_u32(body, 0) {
        Some(c) => c,
        None => return out,
    };
    match ctor {
        C_UPDATE_USER_TYPING => {
            if let (Some(uid), Some(act)) = (rd_u32(body, 4), rd_u32(body, 8)) {
                if let Some(k) = action_kind(act) {
                    out.push(Activity { kind: k.to_string(), user_id: uid, chat_id: 0 });
                }
            }
        }
        C_UPDATE_CHAT_USER_TYPING => {
            if let (Some(chat), Some(uid), Some(act)) =
                (rd_u32(body, 4), rd_u32(body, 8), rd_u32(body, 12))
            {
                if let Some(k) = action_kind(act) {
                    out.push(Activity { kind: k.to_string(), user_id: uid, chat_id: chat });
                }
            }
        }
        C_UPDATE_SHORT => {
            // {update:Update, date:int}
            if body.len() > 4 {
                out.extend(parse_activities(&body[4..]));
            }
        }
        C_UPDATES => {
            // {updates:Vector<Update>, users, chats, date, seq} — parse only the first update
            if rd_u32(body, 4) == Some(C_VECTOR) {
                if let Some(n) = rd_u32(body, 8) {
                    if n > 0 && body.len() > 12 {
                        out.extend(parse_activities(&body[12..]));
                    }
                }
            }
        }
        _ => {}
    }
    out
}

pub fn is_message_update(c: u32) -> bool {
    matches!(c, C_UPDATE_NEW_MESSAGE | C_UPDATE_NEW_CHANNEL_MESSAGE)
}

/// Count how many "new message" updates are inside an updates container.
///
/// Layout: ctor | updates:Vector<Update> | users:Vector<User> | chats:Vector<Chat> | date | seq
/// Only the updates vector matters; skip users/chats (variable-length, and they do not affect the check).
pub fn count_message_updates(raw: &[u8]) -> usize {
    if raw.len() < 12 {
        return 0;
    }
    // vec ctor
    if raw[4..8] != C_VECTOR.to_le_bytes() {
        return 0;
    }
    let n = i32::from_le_bytes([raw[8], raw[9], raw[10], raw[11]]);
    if n <= 0 {
        return 0;
    }
    // Count message-class constructors in the updates region.
    // The updates region starts at offset 12, and the users vector follows it. To be safe,
    // scan only up to the first users/chats vector, but that offset depends on skipping
    // each update. Relaxed here to: scan the whole packet, but only accept the first few
    // hits that sit immediately after the Vector.
    // Simplified rule: a message-class ctor appearing anywhere in the packet means it was stored.
    // 2026-11-18 fix: stepping through the whole packet 4 bytes at a time was fooled by
    // msgs_ack (0x62D6B459) and by bytes that happened to appear in the body.
    // A hit now counts only when the next ctor is message#81FF9C4A (the first field of
    // both updateNewMessage and updateNewChannelMessage is message:Message).
    let mut cnt = 0usize;
    let mut pos = 0usize;
    while pos + 8 <= raw.len() {
        let c = u32::from_le_bytes([raw[pos], raw[pos + 1], raw[pos + 2], raw[pos + 3]]);
        if is_message_update(c) {
            let next = u32::from_le_bytes([raw[pos + 4], raw[pos + 5], raw[pos + 6], raw[pos + 7]]);
            if is_message_ctor(next) {
                cnt += 1;
            }
        }
        pos += 4;
    }
    cnt
}
