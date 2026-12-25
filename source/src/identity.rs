use super::{connect, current_client, invoke_tato, write_private_file, AUTH_AUTHORIZATION};
use sha2::{Digest, Sha256};
use std::{fs, path::Path};
use tatotalk_cli::{
    schema,
    tl::{TLReader, TLWriter},
    types,
};

fn scope_from_user(reader: &mut TLReader<'_>) -> Option<String> {
    let constructor = reader.ctor().ok()?;
    let flags = reader.uint().ok()?;
    if flags & 1024 == 0 {
        return None;
    }
    match constructor {
        types::C_USER_POTATO | 0x4E52_8244 => {
            reader.uint().ok()?;
        } // flags2
        types::C_USER | 0xD10D_979A | 0x22E4_9072 => {}
        _ => return None,
    }
    let id = reader.uint().ok()?;
    if id == 0 {
        return None;
    }
    let mut sha = Sha256::new();
    sha.update(b"tatorecord/tato-account/v1\0");
    sha.update(id.to_le_bytes());
    Some(format!("tato:{:x}", sha.finalize()))
}

pub(super) fn login_scope(response: &[u8]) -> Option<String> {
    let mut reader = TLReader::new(response);
    if reader.ctor().ok()? != AUTH_AUTHORIZATION {
        return None;
    }
    if reader.uint().ok()? & 1 != 0 {
        reader.int().ok()?; // tmp_sessions
    }
    scope_from_user(&mut reader)
}

fn authkey_fingerprint(dir: &Path) -> Option<String> {
    let key = fs::read(dir.join("authkey.bin")).ok()?;
    Some(format!("{:x}", Sha256::digest(key)))
}

pub(super) fn stored_scope(dir: &Path) -> Option<String> {
    let scope = fs::read_to_string(dir.join("account.id")).ok()?;
    let id = scope.strip_prefix("tato:")?;
    if !(id.len() == 64 && id.bytes().all(|b| b.is_ascii_hexdigit())) {
        return None;
    }
    // A copied account.id must not authorize media from a different session.
    // The fingerprint ties the scope to the authkey that discovered it.
    let fingerprint = authkey_fingerprint(dir)?;
    let stored = fs::read_to_string(dir.join("account.key")).ok()?;
    (stored.trim() == fingerprint).then_some(scope)
}

pub(super) fn write_scope(dir: &Path, scope: &str) -> Result<(), String> {
    let fingerprint = authkey_fingerprint(dir).ok_or("SESSION_MISSING")?;
    write_private_file(&dir.join("account.id"), scope.as_bytes())?;
    write_private_file(&dir.join("account.key"), fingerprint.as_bytes())
}

pub(super) fn require_scope(dir: &Path, expected: &str) -> Result<(), String> {
    if stored_scope(dir).as_deref() != Some(expected) {
        return Err("ACCOUNT_MISMATCH".into());
    }
    Ok(())
}

// Only accept a typed singleton response to inputUserSelf. Never scan arbitrary
// user strings or avatar bytes for a constructor that looks like a user.
fn self_response(raw: &[u8]) -> Result<String, String> {
    let mut reader = TLReader::new(raw);
    if reader.ctor()? != types::C_VECTOR || reader.uint()? != 1 {
        return Err("SELF_VECTOR".into());
    }
    scope_from_user(&mut reader).ok_or_else(|| "SELF_UNAVAILABLE".into())
}

// Called under SERIAL. The existing session is bound only after an explicit
// self lookup. A failed lookup must not authorize a shared namespace.
pub(super) fn account_scope(dir: &Path, endpoint: &str) -> Result<String, String> {
    if !dir.join("authkey.bin").is_file() {
        return Err("SESSION_MISSING".into());
    }
    if let Some(scope) = stored_scope(dir) {
        return Ok(scope);
    }
    let mut connection = connect(dir, endpoint)?;
    let mut request = TLWriter::new();
    request.ctor(schema::find_ctor("users.getUsers").ok_or("SELF_UNAVAILABLE")?);
    request.ctor(types::C_VECTOR).int(1).ctor(0xF7C1_B13F); // inputUserSelf
    let raw = invoke_tato(&mut connection, request.build(), &current_client())?;
    let scope = self_response(&raw)?;
    write_scope(dir, &scope)?;
    Ok(scope)
}

pub(super) struct Header<'a> {
    pub flags: u32,
    pub from: Option<u32>,
    pub message: u32,
    pub sent: u32,
    pub peer: types::Peer,
    pub text: String,
    pub media: &'a [u8],
}

impl Header<'_> {
    pub fn belongs_to(&self, kind: &str, peer: u32) -> bool {
        if self.peer.ptype != kind {
            return false;
        }
        if kind == "user" && self.flags & 2 == 0 {
            // An incoming private message is addressed to the logged-in user.
            return self.from == Some(peer);
        }
        self.peer.id == peer
    }
}

// Read the message header in order. In particular a forwarded channel post
// may have no from_id, and post_author is a TL string, not a fixed-width int.
fn header(raw: &[u8]) -> Option<Header<'_>> {
    let mut reader = TLReader::new(raw);
    let constructor = reader.ctor().ok()?;
    if !matches!(constructor, types::C_MESSAGE | types::C_MESSAGE_V2) {
        return None;
    }
    let flags = reader.uint().ok()?;
    if flags & 512 == 0 {
        return None;
    }
    if constructor == types::C_MESSAGE {
        reader.uint().ok()?; // flags2
    }
    let message = reader.uint().ok()?;
    let from = if flags & 256 != 0 {
        Some(reader.uint().ok()?)
    } else {
        None
    };
    if !matches!(
        reader.peek_uint()?,
        types::C_PEER_USER | types::C_PEER_CHAT | types::C_PEER_CHANNEL
    ) {
        return None;
    }
    let peer = types::read_peer(&mut reader).ok()?;
    if flags & 4 != 0 {
        if !matches!(reader.int().ok()?, -947462709 | -85986132 | 1436466797) {
            return None;
        }
        let forward = reader.uint().ok()?;
        if forward & 1 != 0 {
            reader.int().ok()?;
        }
        reader.uint().ok()?; // forwarded message date
        if forward & 2 != 0 {
            reader.int().ok()?;
        }
        if forward & 4 != 0 {
            reader.int().ok()?;
        }
        if forward & 8 != 0 {
            reader.string().ok()?;
        }
        if forward & 16 != 0 {
            types::read_peer(&mut reader).ok()?;
            reader.int().ok()?;
        }
    }
    if flags & 2048 != 0 {
        reader.int().ok()?;
    }
    if flags & 8 != 0 {
        reader.int().ok()?;
    }
    let sent = reader.uint().ok()?;
    let text = reader.string().ok()?;
    if reader.peek_uint()? != types::C_MEDIA_DOCUMENT || message == 0 || sent == 0 {
        return None;
    }
    Some(Header {
        flags,
        from,
        message,
        sent,
        peer,
        text,
        media: &raw[reader.pos..],
    })
}

pub(super) fn headers(raw: &[u8]) -> std::collections::HashMap<u32, Header<'_>> {
    let mut offsets = raw
        .chunks_exact(4)
        .enumerate()
        .filter_map(|(i, word)| {
            let constructor = u32::from_le_bytes(word.try_into().ok()?);
            matches!(constructor, types::C_MESSAGE | types::C_MESSAGE_V2).then_some(i * 4)
        })
        .collect::<Vec<_>>();
    offsets.push(raw.len());
    offsets
        .windows(2)
        .filter_map(|range| header(&raw[range[0]..range[1]]))
        .map(|row| (row.message, row))
        .collect()
}

#[derive(Default)]
pub(super) struct Details {
    pub version: Option<i32>,
    pub caption: Option<String>,
    pub edited: Option<u32>,
    pub video: Option<(i32, i32, i32)>,
}

fn document_version(reader: &mut TLReader<'_>) -> Option<(u32, i32)> {
    if reader.ctor().ok()? != types::C_MEDIA_DOCUMENT {
        return None;
    }
    let flags = reader.uint().ok()?;
    let ctor = reader.ctor().ok()?;
    if flags & 1 == 0 || !matches!(ctor, 0x8723_2BC7 | 0xF9A3_9F4F) {
        return None;
    }
    reader.ulong().ok()?; // document.id
    reader.ulong().ok()?; // access_hash
    reader.uint().ok()?; // document.date
    reader.string().ok()?;
    reader.uint().ok()?;
    let thumb = reader.ctor().ok()?;
    reader.string().ok()?;
    match thumb {
        0x0E17_E23C => {} // photoSizeEmpty
        0x77BF_B61B | 0xE9A7_34FA => {
            match reader.ctor().ok()? {
                0x4407_1204 => {
                    reader.uint().ok()?;
                    reader.int().ok()?;
                }
                0x53D6_9076 => {
                    reader.int().ok()?;
                }
                0x7C59_6B46 => {}
                _ => return None,
            }
            reader.long().ok()?;
            reader.int().ok()?;
            reader.long().ok()?;
            reader.int().ok()?;
            reader.int().ok()?;
            if thumb == 0x77BF_B61B {
                reader.int().ok()?;
            } else {
                reader.bytes().ok()?;
            }
        }
        _ => return None,
    }
    reader.int().ok()?; // dc_id
    let version = if ctor == 0x8723_2BC7 {
        reader.int().ok()?
    } else {
        0
    };
    if reader.ctor().ok()? != types::C_VECTOR {
        return None;
    }
    Some((flags, version))
}

fn document_tail(
    reader: &mut TLReader<'_>,
    media_flags: u32,
    flags: u32,
    details: &mut Details,
) -> Option<()> {
    let count = reader.uint().ok()?;
    if count > 64 {
        return None;
    }
    for _ in 0..count {
        match reader.ctor().ok()? {
            0x0EF0_2CE6 => {
                reader.uint().ok()?;
                let duration = reader.int().ok()?.max(0);
                let width = reader.int().ok()?.max(0);
                let height = reader.int().ok()?.max(0);
                if width > 0 && height > 0 {
                    details.video = Some((duration, width, height));
                }
            }
            0x6C37_C15C => {
                reader.int().ok()?;
                reader.int().ok()?;
            }
            0x1559_0068 => {
                reader.string().ok()?;
            }
            0x11B5_8939 | 0x9801_D2F7 => {}
            _ => return None,
        }
    }
    if media_flags & 2 != 0 {
        details.caption = Some(reader.string().ok()?);
    }
    if media_flags & 4 != 0 {
        reader.int().ok()?;
    }
    if flags & 32768 == 0 || flags & 64 != 0 {
        return None;
    } // unknown reply markup
    if flags & 128 != 0 {
        if reader.ctor().ok()? != types::C_VECTOR {
            return None;
        }
        let count = reader.uint().ok()?;
        if count > 4096 {
            return None;
        }
        for _ in 0..count {
            let entity = reader.int().ok()?;
            reader.int().ok()?; // offset
            reader.int().ok()?; // length
            match entity {
                1938967520 | 1990644519 => {
                    reader.string().ok()?;
                }
                892193368 => {
                    reader.int().ok()?;
                }
                -2106619040 | -1148011883 | -1117713463 | -100378723 | 681706865 | 1692693954
                | 1827637959 | 1859134776 | 1868782349 => {}
                _ => return None,
            }
        }
    }
    if flags & 1024 != 0 {
        reader.int().ok()?;
    } // views
    details.edited = Some(reader.uint().ok()?);
    Some(())
}

pub(super) fn document_details(media: &[u8], flags: u32) -> Details {
    let mut reader = TLReader::new(media);
    let mut details = Details::default();
    if let Some((media_flags, version)) = document_version(&mut reader) {
        details.version = Some(version);
        document_tail(&mut reader, media_flags, flags, &mut details);
    }
    details
}

// This is an origin check, not an upload.getFile probe. One forwarded
// message can disappear while the document remains readable elsewhere.
pub(super) fn message_status(
    raw: &[u8],
    kind: &str,
    peer: u32,
    message: u32,
) -> Option<&'static str> {
    let mut reader = TLReader::new(raw);
    match reader.ctor().ok()? {
        types::C_MESSAGES_MESSAGES => {}
        types::C_MESSAGES_SLICE => {
            reader.int().ok()?;
        }
        types::C_MESSAGES_CHANNEL_HISTORY if kind == "channel" => {
            for _ in 0..3 {
                reader.int().ok()?;
            }
        }
        _ => return None,
    }
    if reader.ctor().ok()? != types::C_VECTOR {
        return None;
    }
    match reader.uint().ok()? {
        0 => return Some("empty"),
        1 => {}
        _ => return None,
    }
    if reader.peek_uint()? == types::C_MESSAGE_EMPTY {
        reader.ctor().ok()?;
        return (reader.uint().ok()? == message).then_some("missing");
    }
    if !matches!(reader.peek_uint()?, types::C_MESSAGE | types::C_MESSAGE_V2) {
        return Some("unsupported");
    }
    let mut record = TLReader::new(&raw[reader.pos..]);
    let ctor = record.ctor().ok()?;
    let flags = record.uint().ok()?;
    if ctor == types::C_MESSAGE {
        record.uint().ok()?;
    }
    if record.uint().ok()? != message {
        return Some("other");
    }
    let Some(row) = header(&raw[reader.pos..]) else {
        return Some("no_document");
    };
    if row.message != message || !row.belongs_to(kind, peer) {
        return None;
    }
    if flags & 0xC000_0000 != 0 {
        return Some("missing");
    }
    Some("present")
}

pub(super) fn verify_message(
    dir: &Path,
    endpoint: &str,
    account: &str,
    chat: &str,
    message: u32,
) -> Result<&'static str, String> {
    require_scope(dir, account)?;
    let (kind, id) = chat.split_once('_').ok_or("PEER_INVALID")?;
    let peer: u32 = id.parse().map_err(|_| "PEER_INVALID")?;
    if peer == 0 || message == 0 {
        return Err("PEER_INVALID".into());
    }
    let mut request = TLWriter::new();
    match kind {
        "channel" => {
            let dialogs = super::DIALOGS.lock().unwrap_or_else(|e| e.into_inner());
            let dialog = dialogs
                .get(&format!("{account}:{kind}:{peer}"))
                .ok_or("DIALOG_NOT_LOADED")?;
            request.ctor(schema::find_ctor("channels.getMessages").ok_or("MESSAGE_UNAVAILABLE")?);
            request
                .ctor(0xAFEB_712E)
                .uint(peer)
                .ulong(dialog.access_hash);
        }
        "chat" | "user" => {
            request.ctor(schema::find_ctor("messages.getMessages").ok_or("MESSAGE_UNAVAILABLE")?);
        }
        _ => return Err("PEER_INVALID".into()),
    }
    request.ctor(types::C_VECTOR).int(1).uint(message);
    // Point checks run up to eight times after a page; borrow the warm link
    // the history scan uses instead of shaking hands for every lookup.
    let body = request.build();
    let session = super::history_session(dir, endpoint)?;
    let mut link = super::HistoryLink::open(dir, endpoint, &session)?;
    let (raw, _) = link.call(dir, endpoint, || Ok(body.clone()), &current_client())?;
    link.park(&session);
    Ok(message_status(&raw, kind, peer, message).unwrap_or("unknown"))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn self_reply(ctor: u32, id: u32, count: u32, flags: u32) -> Vec<u8> {
        let mut reply = TLWriter::new();
        reply
            .ctor(types::C_VECTOR)
            .uint(count)
            .ctor(ctor)
            .uint(flags);
        if matches!(ctor, types::C_USER_POTATO | 0x4E52_8244) {
            reply.uint(9);
        }
        reply.uint(id);
        reply.build()
    }

    #[test]
    fn login_and_self_lookup_share_a_stable_scope_only_for_the_authenticated_user() {
        let mut login = TLWriter::new();
        login
            .ctor(AUTH_AUTHORIZATION)
            .uint(1)
            .int(3)
            .ctor(types::C_USER)
            .uint(1024)
            .uint(101);
        let account = login_scope(&login.build()).unwrap();
        assert!(account.starts_with("tato:") && account.len() == 69);
        for ctor in [
            types::C_USER,
            types::C_USER_POTATO,
            0x4E52_8244,
            0xD10D_979A,
            0x22E4_9072,
        ] {
            assert_eq!(
                self_response(&self_reply(ctor, 101, 1, 1024)).unwrap(),
                account
            );
            assert_ne!(
                self_response(&self_reply(ctor, 102, 1, 1024)).unwrap(),
                account
            );
        }
        for invalid in [
            self_reply(types::C_USER, 101, 0, 1024),
            self_reply(types::C_USER, 101, 2, 1024),
            self_reply(types::C_USER, 101, 1, 0),
            self_reply(types::C_USER, 0, 1, 1024),
            self_reply(0, 101, 1, 1024),
        ] {
            assert!(self_response(&invalid).is_err());
            assert!(login_scope(&invalid).is_none());
        }
    }

    fn message(writer: &mut TLWriter, ctor: u32, extra: u32) {
        writer.ctor(ctor).uint(512 | 4 | 32768 | 1024 | 128 | extra);
        if ctor == types::C_MESSAGE {
            writer.uint(0);
        }
        writer.uint(7).ctor(types::C_PEER_CHAT).uint(88);
        writer
            .int(-947462709)
            .uint(15)
            .int(77)
            .uint(123)
            .int(6)
            .int(9)
            .string("author");
        writer.uint(400).string("forward");
        writer
            .ctor(types::C_MEDIA_DOCUMENT)
            .uint(3)
            .ctor(0x8723_2BC7);
        writer
            .ulong(10)
            .ulong(19)
            .uint(200)
            .string("video/mp4")
            .int(12000);
        writer.ctor(0x0E17_E23C).string("s").int(1).int(42);
        writer
            .ctor(types::C_VECTOR)
            .uint(2)
            .ctor(0x0EF0_2CE6)
            .uint(0)
            .int(31)
            .int(640)
            .int(480);
        writer
            .ctor(0x1559_0068)
            .string("video.mp4")
            .string("edited caption");
        writer
            .ctor(types::C_VECTOR)
            .int(1)
            .int(1938967520)
            .int(0)
            .int(3)
            .string("link");
        writer.int(25).uint(500);
    }

    #[test]
    fn separates_forward_date_sent_edit_document_date_and_read_version() {
        for ctor in [types::C_MESSAGE, types::C_MESSAGE_V2] {
            let mut writer = TLWriter::new();
            message(&mut writer, ctor, 0);
            let bytes = writer.build();
            let row = header(&bytes).unwrap();
            assert_eq!(row.sent, 400);
            assert_eq!(row.message, 7);
            assert_eq!(row.text, "forward");
            assert_eq!(
                super::super::document_identity(row.media),
                Some((10, 19, 200))
            );
            let details = document_details(row.media, row.flags);
            assert_eq!(details.version, Some(42));
            assert_eq!(details.video, Some((31, 640, 480)));
            assert_eq!(details.edited, Some(500));
            assert_eq!(details.caption.as_deref(), Some("edited caption"));
            let truncated = document_details(&row.media[..row.media.len() - 4], row.flags);
            assert_eq!(truncated.edited, None);
            assert_eq!(truncated.version, Some(42));
            assert_eq!(document_details(row.media, 0).edited, None);
        }
    }

    #[test]
    fn withdrawal_lookup_distinguishes_empty_control_foreign_and_malformed_replies() {
        let envelope = |count| {
            let mut writer = TLWriter::new();
            writer
                .ctor(types::C_MESSAGES_MESSAGES)
                .ctor(types::C_VECTOR)
                .uint(count);
            writer
        };
        let status = |bytes: &[u8]| message_status(bytes, "chat", 88, 7);
        assert_eq!(status(&envelope(0).build()), Some("empty"));
        assert_eq!(status(&envelope(2).build()), None);
        assert_eq!(status(&envelope(1).build()), None);
        let mut missing = envelope(1);
        missing.ctor(types::C_MESSAGE_EMPTY).uint(7);
        let empty = missing.build();
        assert_eq!(status(&empty), Some("missing"));
        assert_eq!(message_status(&empty, "chat", 88, 8), None);
        for flags in [0, 0x4000_0000, 0x8000_0000] {
            let mut reply = envelope(1);
            message(&mut reply, types::C_MESSAGE, flags);
            let raw = reply.build();
            assert_eq!(
                status(&raw),
                Some(if flags == 0 { "present" } else { "missing" })
            );
            assert_eq!(message_status(&raw, "chat", 89, 7), None);
            assert_eq!(message_status(&raw, "channel", 88, 7), None);
            assert_eq!(message_status(&raw, "chat", 88, 8), Some("other"));
            assert_eq!(status(&raw[4..]), None);
        }
    }

    #[test]
    fn stored_scope_is_bound_to_the_authkey() {
        let dir = std::env::temp_dir().join(format!("tato-scope-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let scope = format!("tato:{}", "a".repeat(64));
        fs::write(dir.join("authkey.bin"), b"first-key").unwrap();
        write_scope(&dir, &scope).unwrap();
        assert_eq!(stored_scope(&dir).as_deref(), Some(scope.as_str()));
        // A different session must not inherit the old account scope.
        fs::write(dir.join("authkey.bin"), b"second-key").unwrap();
        assert_eq!(stored_scope(&dir), None);
        write_scope(&dir, &scope).unwrap();
        assert_eq!(stored_scope(&dir).as_deref(), Some(scope.as_str()));
        let _ = fs::remove_dir_all(&dir);
    }
}
