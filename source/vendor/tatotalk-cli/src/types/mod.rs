// Potato data-type parser

use crate::tl::TLReader;

pub const C_MESSAGE: u32 = 0x81FF9C4A;
pub const C_MESSAGE_V2: u32 = 0x44F9B43D;
pub const C_MESSAGE_SERVICE: u32 = 0x44F9B43D;

#[inline]
fn is_message_ctor(c: u32) -> bool {
    c == C_MESSAGE || c == C_MESSAGE_V2
}
pub const C_MESSAGE_EMPTY: u32 = 0x83E5DE54;
pub const C_MESSAGES_MESSAGES: u32 = 0x8C718E87;
pub const C_MESSAGES_SLICE: u32 = 0x0B446AE3;
pub const C_MESSAGES_CHANNEL_HISTORY: u32 = 0xF6777771;
pub const C_MESSAGES_DIALOGS: u32 = 0xB1636607;
pub const C_MESSAGES_DIALOGS_SLICE: u32 = 0xF177E11A;
pub const C_VECTOR: u32 = 0x1CB5C415;

pub const C_PEER_USER: u32 = 0x9DB1BC6D;
pub const C_PEER_CHAT: u32 = 0xBAD0E5BB;
pub const C_PEER_CHANNEL: u32 = 0xBDDDE532;
pub const C_CONTACTS_FOUND: u32 = 0x1AA1F784;

pub const C_DIALOG: u32 = 0x73ABB983;
pub const C_DIALOG_V2: u32 = 0x2C171F72;

#[inline]
fn is_dialog_ctor(c: u32) -> bool {
    c == C_DIALOG || c == C_DIALOG_V2
}

// ---- response-result constructors (decide whether the server accepted the call) ----
pub const C_RPC_ERROR: u32 = 0x2144CA19;
pub const C_BOOL_TRUE: u32 = 0x997275B5;
pub const C_BOOL_FALSE: u32 = 0xBC799737;
pub const C_UPDATES: u32 = 0x74AE4240;
pub const C_UPDATE_SHORT: u32 = 0x78D4DEC1;
pub const C_UPDATE_SHORT_SENT: u32 = 0x9015E101;
pub const C_UPDATES_COMBINED: u32 = 0x725B04C3;
pub const C_MESSAGES_AFFECTED_MESSAGES: u32 = 0x84D19185;
pub const C_MESSAGES_AFFECTED_HISTORY: u32 = 0xB45C69D1;

// ---- chat / user structs (names inside dialogs) ----
pub const C_CHANNEL: u32 = 0x450B7115;
/// Newer channel layout; the leading flags/id/access_hash/title fields match C_CHANNEL
pub const C_CHANNEL_V2: u32 = 0xD31A961E;
pub const C_CHANNEL_FORBIDDEN: u32 = 0x289DA732;
pub const C_CHAT: u32 = 0xB7E37196;
pub const C_CHAT_FORBIDDEN: u32 = 0x07328BDB;
pub const C_CHAT_EMPTY: u32 = 0x9BA2D800;
/// Legacy Potato user constructor (used before 2026-11-28; includes the f_04 field)
pub const C_USER_POTATO: u32 = 0xBCB626C1;
/// Standard MTProto user constructor (server switched to this after the 2026-11-28 upgrade)
pub const C_USER: u32 = 0x2E13F4C3;
pub const C_USER_EMPTY: u32 = 0x200250BA;

/// Chat and channel constructors may share one chats vector, so every
/// location check must accept the full set.
pub const fn is_chat_ctor(c: u32) -> bool {
    matches!(
        c,
        C_CHANNEL | C_CHANNEL_V2 | C_CHANNEL_FORBIDDEN | C_CHAT | C_CHAT_FORBIDDEN | C_CHAT_EMPTY
    )
}

// ---- media types ----
pub const C_MEDIA_PHOTO: u32 = 0xB5223B0F;
pub const C_MEDIA_DOCUMENT: u32 = 0x7C4414D3;
pub const C_MEDIA_EMPTY: u32 = 0x3DED6320;
pub const C_MEDIA_WEBPAGE: u32 = 0xA32DD600;
pub const C_MEDIA_GEO: u32 = 0x56E0D474;
pub const C_MEDIA_GEO_LIVE: u32 = 0x7C3C2609;
pub const C_MEDIA_CONTACT: u32 = 0x5E7D2F39;
pub const C_MEDIA_VENUE: u32 = 0x2EC0533F;
pub const C_MEDIA_DICE: u32 = 0x3F7EE58B;
pub const C_MEDIA_GAME: u32 = 0xFDB19008;
pub const C_MEDIA_INVOICE: u32 = 0x84551347;
pub const C_MEDIA_UNSUPPORTED: u32 = 0x9F84F49E;

/// Parse the message field of `rpc_error#2144CA19` (length-prefixed TL string).
/// 2026-11-19 fix: `from_utf8_lossy(&raw[8..])` treated the 1-byte length prefix
/// as body text (a leading control character). A 4-byte prefix added three garbage bytes.
pub fn rpc_error_message(raw: &[u8]) -> String {
    if raw.len() < 9 {
        return String::new();
    }
    let first = raw[8] as usize;
    if first < 254 {
        let end = (9 + first).min(raw.len());
        String::from_utf8_lossy(&raw[9..end]).trim_end_matches('\0').to_string()
    } else if raw.len() >= 12 {
        let n = ((raw[11] as usize) << 16) | ((raw[10] as usize) << 8) | (raw[9] as usize);
        let end = (12 + n).min(raw.len());
        String::from_utf8_lossy(&raw[12..end]).trim_end_matches('\0').to_string()
    } else {
        String::new()
    }
}

/// Turn a response constructor into success or failure.
/// Returns Ok(description) or Err(reason).
pub fn judge_response(raw: &[u8], what: &str) -> Result<String, String> {
    if raw.len() < 4 {
        return Err(format!("{}: response too short ({} bytes), cannot confirm result", what, raw.len()));
    }
    let c = u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]]);
    match c {
        C_BOOL_TRUE => Ok("boolTrue".to_string()),
        C_BOOL_FALSE => Err(format!("{} rejected by server (boolFalse)", what)),
        // updates#74AE4240 { updates:Vector<Update>, users, chats, date, seq }
        //
        // Seeing the updates constructor alone is not success. Observed (2026-11-13):
        //   send-photo upload returned boolTrue and send returned updates;
        //   both were judged successful, but the message never landed in the group.
        // Parse further and require a real "new message" update such as
        // updateNewMessage / updateNewChannelMessage / updateShortSentMessage.
        C_UPDATES | C_UPDATES_COMBINED => {
            let n = count_message_updates(raw);
            if n == 0 {
                // Observed (group chat): send-photo updates may omit updateNewChannelMessage
                // even though the message was stored. Do not fail here; downgrade to
                // "needs a read-back check" and let the caller decide.
                return Ok("updates(no new-message update, needs read-back)".to_string());
            }
            Ok(format!("updates({} new messages)", n))
        }
        C_UPDATE_SHORT => {
            // updateShort { update:Update, date:int } — also confirm it is a message update
            if raw.len() >= 8 {
                let inner = u32::from_le_bytes([raw[4], raw[5], raw[6], raw[7]]);
                if is_message_update(inner) {
                    return Ok("updateShort(contains new message)".to_string());
                }
            }
            Err(format!("{} did not apply: updateShort is not a message update", what))
        }
        C_UPDATE_SHORT_SENT => Ok("updateShortSentMessage(stored)".to_string()),
        C_MESSAGES_AFFECTED_MESSAGES => {
            // messages.affectedMessages { pts:int, pts_count:int }
            // The second field is how many messages were actually affected.
            // Revoking an existing message → count=1; revoking a missing one → count=0.
            // This used to always count as success, so "nothing deleted" was reported as "revoked".
            if raw.len() >= 12 {
                let pts = i32::from_le_bytes([raw[4], raw[5], raw[6], raw[7]]);
                let cnt = i32::from_le_bytes([raw[8], raw[9], raw[10], raw[11]]);
                if cnt <= 0 {
                    return Err(format!(
                        "{} did not apply: server returned affectedMessages(pts={}, count={}), 0 messages changed",
                        what, pts, cnt
                    ));
                }
                Ok(format!("affectedMessages(pts={}, count={})", pts, cnt))
            } else {
                Ok("affectedMessages".to_string())
            }
        }
        C_MESSAGES_AFFECTED_HISTORY => Ok("affectedHistory".to_string()),
        C_RPC_ERROR => {
            let code = if raw.len() >= 8 {
                format!("{}", i32::from_le_bytes([raw[4], raw[5], raw[6], raw[7]]))
            } else { "?".to_string() };
            let msg = rpc_error_message(raw);
            Err(format!("{} failed: RPC error {}: {}", what, code, msg))
        }
        other => Err(format!("{}: unexpected response constructor 0x{:08X}", what, other)),
    }
}



#[derive(Debug, Clone)]
pub struct Peer {
    pub ptype: &'static str,
    pub id: u32,
}

/// One dialog-list entry (the peer field of Dialog#73ABB983)
#[derive(Debug, Clone)]
pub struct DialogItem {
    pub ptype: &'static str,
    pub peer_id: u32,
    pub top_message: u32,
    pub unread: u32,
    pub mentions: u32,
}

#[derive(Debug, Clone)]
pub struct MessageItem {
    pub id: u32,
    pub real_id: u32,
    pub date_unix: u32,
    pub text: String,
    pub peer: Peer,
    /// Media placeholder, e.g. "[photo]"; empty for plain text.
    /// The media flag used to be ignored, so 22 photo messages rendered as empty
    /// strings and looked like empty messages.
    pub media: String,
    /// Raw media constructor (0 = no media), used by download to pick a type
    pub media_ctor: u32,
    /// Sender user_id (f_10 field, inferred from a capture on 2026-11-14)
    pub from_id: u32,
    /// Replied-to message real_id (first int after peer when flags bit11 is set;
    /// 2026-11-18 byte check: a message with --reply-to 40 stores 40 here, one-to-one.
    /// Previously swallowed as an unnamed f_24, so reply links were dropped from output)
    pub reply_to: Option<u32>,
    /// Forward source user_id (from_id when fwd_header flags bit0 is set; 0 = not a forward).
    /// 2026-11-19: fwd_header used to be skipped, so forwards hid their source.
    pub fwd_from: u32,
}

pub fn read_peer(r: &mut TLReader) -> Result<Peer, &'static str> {
    let c = r.ctor()?;
    let ptype = match c {
        C_PEER_USER => "user",
        C_PEER_CHAT => "chat",
        C_PEER_CHANNEL => "channel",
        _ => "unknown",
    };
    let id = r.uint()?;
    Ok(Peer { ptype, id })
}


mod dialog;
mod entity;
mod media;
mod message;
mod update;

#[cfg(test)]
mod tests;

pub use dialog::*;
pub use entity::*;
pub use media::*;
pub use message::*;
pub use update::*;
