use crate::tl::TLReader;

#[allow(unused_imports)]
use super::*;

pub fn parse_messages_container(raw: &[u8]) -> Result<Vec<MessageItem>, String> {
    let mut r = TLReader::new(raw);
    let ctor = r.ctor().map_err(|e| e.to_string())?;

    if ctor != C_MESSAGES_MESSAGES && ctor != C_MESSAGES_SLICE && ctor != C_MESSAGES_CHANNEL_HISTORY {
        return Err(format!("not a valid messages container: 0x{:08X}", ctor));
    }

    if ctor == C_MESSAGES_SLICE {
        r.int().ok(); // total count
    } else if ctor == C_MESSAGES_CHANNEL_HISTORY {
        r.int().ok(); // flags
        r.int().ok(); // total
        r.int().ok(); // limit
    }

    let vec_ctor = r.ctor().map_err(|e| e.to_string())?;
    if vec_ctor != C_VECTOR {
        return Err(format!("expected vector 0x1CB5C415, got 0x{:08X}", vec_ctor));
    }

    let _count = r.int().map_err(|e| e.to_string())? as usize;
    let body_start = r.pos;

    // Split message records on constructors 0x81FF9C4A / 0x44F9B43D
    let ctor_b1 = C_MESSAGE.to_le_bytes();
    let ctor_b2 = C_MESSAGE_V2.to_le_bytes();
    let mut starts = Vec::new();
    let mut pos = body_start;
    while pos + 4 <= raw.len() {
        if raw[pos..pos+4] == ctor_b1 || raw[pos..pos+4] == ctor_b2 {
            starts.push(pos);
            pos += 4;
        } else {
            pos += 4;
        }
    }

    let mut out = Vec::new();
    for i in 0..starts.len() {
        let s = starts[i];
        let end = if i + 1 < starts.len() { starts[i+1] } else { raw.len() };
        if let Ok(msg) = parse_single_message(&raw[s..end]) {
            out.push(msg);
        }
    }

    Ok(out)
}

/// Pull entities (name + access_hash) from the trailing chats + users vectors
/// of a messages container (messages.messages / slice / channelHistory).
///
/// Layout per docs/03-tl-wire-format.md §7:
///   messages.messages#8C718E87 = messages:vector + chats + users
/// Message records are variable-length, so exact walking is impossible. Use the
/// repo's verified "scan constructors + strict read check" path (same as parse_user_dict / scan_entity_starts):
///   · user#2E13F4C3:      ctor | flags | id | [flags.0:access_hash] | [flags.1:first_name] | [flags.2:last_name] | [flags.3:username]
///   · user#BCB626C1:      ctor | flags | f_04 | id | access_hash | first_name
///   · channel#450B7115:   ctor | flags | id | access_hash | title
/// False-positive guard: the fields must parse, id>0, access_hash>0, and the name must be strict non-empty UTF-8.
/// Message body / media bytes almost never form that shape by chance.

    fn extract_media_caption(record: &[u8], from: usize) -> Option<String> {
    let tail = 0x4F2B9479u32.to_le_bytes();
    let mut k = from;
    while k + 4 <= record.len() {
        if record[k..k + 4] == tail {
            break;
        }
        k += 4; // sentinels and TL fields are 4-byte aligned; scan in steps of 4
    }
    if k + 4 > record.len() {
        return None; // trailing sentinel not found
    }
    // Walk back over alignment padding from the sentinel (at most 3 bytes)
    let mut end = k;
    let mut skipped = 0;
    while end > 0 && record[end - 1] == 0 && skipped < 3 {
        end -= 1;
        skipped += 1;
    }
    if end == 0 {
        return None;
    }
    // Recover the TL string: content ends at `end`. Try each content length `len`
    // and require the length prefix to sit immediately before it
    // (1-byte prefix: record[p]==len; 4-byte: record[p]==0xFE),
    // and the span must be valid UTF-8. Both the photo (27B) and document (17B) paths were checked at the byte level.
    // 1-byte prefix (len 1..=253)
    for len in 2usize..=253.min(end.saturating_sub(1)) {
        let ppos = end - len - 1;
        if record[ppos] as usize != len {
            continue;
        }
        if let Ok(st) = std::str::from_utf8(&record[ppos + 1..end]) {
            if !st.trim().is_empty() {
                return Some(st.trim().to_string());
            }
        }
    }
    // 4-byte prefix (0xFE + 24-bit length, len 254..=4096)
    let max4 = 4096.min(end.saturating_sub(4));
    for len in 254..=max4 {
        let ppos = end.checked_sub(len + 4)?;
        if record[ppos] != 0xFE {
            continue;
        }
        let n = (record[ppos + 1] as usize)
            | ((record[ppos + 2] as usize) << 8)
            | ((record[ppos + 3] as usize) << 16);
        if n != len {
            continue;
        }
        if let Ok(st) = std::str::from_utf8(&record[ppos + 4..end]) {
            if !st.trim().is_empty() {
                return Some(st.trim().to_string());
            }
        }
    }
    None
}

pub(super) fn parse_single_message(record: &[u8]) -> Result<MessageItem, String> {
    let mut r = TLReader::new(record);
    let ctor = r.ctor().map_err(|e| e.to_string())?;
    if !is_message_ctor(ctor) {
        return Err("not message".to_string());
    }

    let flags = r.int().map_err(|e| e.to_string())?;
    let (static_id, f_0c, f_10) = if ctor == C_MESSAGE {
        let sid = r.uint().map_err(|e| e.to_string())?;
        let rid = r.uint().map_err(|e| e.to_string())?; // real_id
        let fid = r.uint().map_err(|e| e.to_string())?; // from_id
        (sid, rid, fid)
    } else {
        // message#44F9B43D (standard Layer layout, no fake static_id=16; flags.8=0x100 gates from_id)
        let rid = r.uint().map_err(|e| e.to_string())?;
        let fid = if (flags & 0x100) != 0 {
            r.uint().map_err(|e| e.to_string())?
        } else {
            0
        };
        (rid, rid, fid)
    };
    let peer = read_peer(&mut r).map_err(|e| e.to_string())?;

    // 2026-11-19: capture from_id inside fwd_header (flags bit2) for display (0 = not a forward).
    // It used to be skipped, so forwards hid their source.
    let mut fwd_from: u32 = 0;
    // Check for fwd_header
    if (flags & 4) != 0 {
        r.int().ok(); // ctor
        let fwd_flags = r.int().unwrap_or(0);
        if (fwd_flags & 1) != 0 {
            fwd_from = r.uint().unwrap_or(0); // from_id (a bare int in this layout; alignment with the following fields was verified)
        } else {
            r.int().ok();
        }
        r.int().ok(); // date
        if (fwd_flags & 2) != 0 { r.int().ok(); }
        if (fwd_flags & 4) != 0 { r.int().ok(); }
        if (fwd_flags & 8) != 0 { r.int().ok(); }
        if (fwd_flags & 16) != 0 { r.ulong().ok(); }
    }
    // Byte check (symmetry):
    //   #48 jpg   flags=0x302 (no bit3) → first int after peer = date
    //   #47 forward flags=0x306 (no bit3) → first int after peer = start of fwd_header
    //   #46 reply flags=0x8010A (bit3 set) → first int after peer = 40 = reply_to_msg_id
    // When bit3 is set, the first int after peer is reply_to_msg_id (previously swallowed
    // as an unnamed f_28, so reply links were dropped). Otherwise that slot is date.
    let mut reply_to: Option<u32> = None;
    if (flags & 2048) != 0 { r.int().ok(); }
    if (flags & 8) != 0 {
        reply_to = r.uint().ok();
    }

    let date_unix = r.uint().map_err(|e| e.to_string())?;
    let mut text = r.string().unwrap_or_default();

    // Media check: flags.1 alone is not enough.
    //
    // Observed (2026-11-13, 34 messages compared one by one):
    //   flags=0x302 → text="" → followed by 0xB5223B0F (mediaPhoto)    ← real media
    //   flags=0x302 → text="" → followed by 0x7C4414D3 (mediaDocument) ← real media
    //   flags=0x102 → text="x" → followed by 0x4F2B9479                ← not media
    //   flags=0x102 → text="yeah" → followed by 0x4F2B9479             ← not media
    //   flags=0x108 → text="under maintenance..." → 0x4F2B9479        ← bit1=0, also not media
    //
    // 0x4F2B9479 is a fixed sentinel at the end of every message (ValueFalse / empty slot).
    // Judging by bit1 alone labels ordinary text as [media] (82/200 false positives).
    // Rule: bit1 is set AND the following constructor is a known messageMedia*.
    let mut media = String::new();
    let mut media_ctor = 0u32;
    if (flags & 0x200) != 0 {
        if let Some(mc) = r.peek_uint() {
            if is_known_media_ctor(mc) {
                media_ctor = mc;
                media = media_placeholder(mc).to_string();
                let media_pos = r.pos;
                // Photo: photo_meta reads real width, height, and size (do not feed it to document_meta; that treats sizes as a file size)
                if mc == C_MEDIA_PHOTO {
                    if let Some((w, h, sz)) = photo_meta(&record[media_pos..]) {
                        let mut desc = "[photo]".to_string();
                        if w > 0 && h > 0 {
                            desc.push_str(&format!(" {}x{}", w, h));
                        }
                        let hs = human_size(sz as i64);
                        if !hs.is_empty() {
                            desc.push(' ');
                            desc.push_str(&hs);
                        }
                        media = desc;
                    }
                } else if mc == C_MEDIA_DOCUMENT {
                    // File: attach the real filename and size
                    if let Some((mime, msize, fname)) = document_meta(&record[media_pos..]) {
                        let label = if mime.starts_with("image/") {
                            "photo"
                        } else if mime.starts_with("video/") {
                            "video"
                        } else if mime.starts_with("audio/") {
                            "audio"
                        } else {
                            "file"
                        };
                        let mut desc = format!("[{}]", label);
                        if let Some(f) = fname.as_ref() {
                            desc.push(' ');
                            desc.push_str(f);
                        }
                        let hs = human_size(msize);
                        if !hs.is_empty() {
                            desc.push(' ');
                            desc.push_str(&hs);
                        }
                        media = desc;
                    }
                }
                // Potato stores the media caption at the tail of the media object,
                // immediately before the fixed message sentinel 0x4F2B9479; message.text is always empty.
                // Reading only message.text showed captioned photos/files as bare [photo]/[file]
                // and dropped the caption. Recover the TL string backwards from the sentinel and append it to text.
                if matches!(mc, 0xB5223B0F | 0x7C4414D3) {
                    let media_pos = r.pos;
                    if let Some(cap) = extract_media_caption(record, media_pos) {
                        if text.is_empty() {
                            text = cap;
                        } else {
                            text = format!("{} {}", text, cap);
                        }
                    }
                }
            }
        }
    }

    Ok(MessageItem {
        id: static_id,
        real_id: f_0c,
        date_unix,
        text,
        peer,
        media,
        media_ctor,
        from_id: f_10,
        reply_to,
        fwd_from,
    })
}
