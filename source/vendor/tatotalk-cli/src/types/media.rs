use crate::tl::TLReader;

#[allow(unused_imports)]
use super::*;

pub fn find_message_media(raw: &[u8], want_real_id: u32) -> Result<Option<Vec<u8>>, String> {
    // Split each message record by constructor (accepts 0x81FF9C4A and 0x44F9B43D)
    let ctor_b1 = C_MESSAGE.to_le_bytes();
    let ctor_b2 = C_MESSAGE_V2.to_le_bytes();
    let mut starts = Vec::new();
    let mut pos = 0usize;
    while pos + 4 <= raw.len() {
        if raw[pos..pos + 4] == ctor_b1 || raw[pos..pos + 4] == ctor_b2 {
            starts.push(pos);
            pos += 4;
        } else {
            pos += 4;
        }
    }

    for i in 0..starts.len() {
        let s = starts[i];
        let end = if i + 1 < starts.len() { starts[i + 1] } else { raw.len() };
        let rec = &raw[s..end];

        let mut r = TLReader::new(rec);
        let mctor = match r.ctor() { Ok(c) if is_message_ctor(c) => c, _ => continue };
        let flags = match r.int() { Ok(v) => v as u32, Err(_) => continue };
        let real_id = if mctor == C_MESSAGE {
            if r.uint().is_err() { continue; }
            let rid = match r.uint() { Ok(v) => v, Err(_) => continue };
            if r.uint().is_err() { continue; }
            rid
        } else {
            let rid = match r.uint() { Ok(v) => v, Err(_) => continue };
            if (flags & 0x100) != 0 && r.uint().is_err() { continue; }
            rid
        };
        if read_peer(&mut r).is_err() {
            continue;
        }
        // fwd
        if (flags & 4) != 0 {
            r.int().ok();
            let fwd_flags = r.int().unwrap_or(0) as u32;
            if (fwd_flags & 1) != 0 { r.int().ok(); }
            r.int().ok();
            if (fwd_flags & 2) != 0 { r.int().ok(); }
            if (fwd_flags & 4) != 0 { r.int().ok(); }
            if (fwd_flags & 8) != 0 { r.int().ok(); }
            if (fwd_flags & 16) != 0 { r.ulong().ok(); }
        }
        if (flags & 2048) != 0 { r.int().ok(); }
        if (flags & 8) != 0 { r.int().ok(); }
        let _date = match r.uint() { Ok(v) => v, Err(_) => continue };
        if r.string().is_err() {
            continue;
        }

        if real_id != want_real_id {
            continue;
        }
        if (flags & 0x200) == 0 {
            return Ok(None); // flags say there is no media
        }
        // flags.1 is not enough; the following constructor must actually be messageMedia*
        // (the fixed tail sentinel 0x4F2B9479 fools a flag-only check)
        match r.peek_uint() {
            Some(c) if is_known_media_ctor(c) => {}
            _ => return Ok(None),
        }
        if r.pos >= rec.len() {
            return Ok(None);
        }
        return Ok(Some(rec[r.pos..].to_vec()));
    }

    Ok(None)
}

/// Extract the raw bytes of every photoSize.location from a messages container (32 bytes each).
/// Used by the download-self self-test: try every size.
pub fn extract_all_photo_locations(raw: &[u8]) -> Result<Vec<Vec<u8>>, String> {
    let mut out = Vec::new();

    // Find each photo#9288DD29 and walk its structure to sizes
    let mut pos = 0usize;
    while pos + 4 <= raw.len() {
        if u32::from_le_bytes([raw[pos], raw[pos + 1], raw[pos + 2], raw[pos + 3]]) != 0x9288DD29 {
            pos += 4;
            continue;
        }
        let mut r = TLReader::new(raw);
        r.pos = pos + 4;
        if r.int().is_err() { pos += 4; continue; }   // flags
        if r.ulong().is_err() { pos += 4; continue; } // id
        if r.ulong().is_err() { pos += 4; continue; } // access_hash
        if r.uint().is_err() { pos += 4; continue; }  // date
        if r.ctor().ok() != Some(C_VECTOR) { pos += 4; continue; }
        let n = match r.int() { Ok(v) => v as usize, Err(_) => { pos += 4; continue } };
        for _ in 0..n {
            let sctor = match r.ctor() { Ok(c) => c, Err(_) => break };
            if sctor == C_PHOTO_SIZE_EMPTY {
                if r.string().is_err() { break; }
                continue;
            }
            if sctor == C_PHOTO_CACHED_SIZE {
                if r.string().is_err() { break; }
                let lctor = match r.ctor() { Ok(c) => c, Err(_) => break };
                if lctor == C_FILE_LOCATION {
                    if r.int().is_err() || r.ulong().is_err() || r.int().is_err() || r.ulong().is_err() { break; }
                } else if lctor == C_PHOTO_SIZE_LOCATION {
                    if r.int().is_err() || r.int().is_err() || r.uint().is_err() || r.ulong().is_err() || r.ulong().is_err() { break; }
                } else {
                    break;
                }
                if r.uint().is_err() || r.uint().is_err() || r.bytes().is_err() { break; }
                continue;
            }
            if sctor != C_PHOTO_SIZE { break; }
            if r.string().is_err() { break; }
            let loc_start = r.pos;
            let lctor = match r.ctor() { Ok(c) => c, Err(_) => break };
            if lctor == C_FILE_LOCATION {
                // Standard fileLocation#53D69076: dc_id:int | volume_id:long | local_id:int | secret:long
                if r.int().is_err() { break; }
                if r.ulong().is_err() { break; }
                if r.int().is_err() { break; }
                if r.ulong().is_err() { break; }
            } else if lctor == C_PHOTO_SIZE_LOCATION {
                // Legacy Potato custom 0x44071204: f1 / f2 / date / v1(long) / v2(long)
                if r.int().is_err() { break; }
                if r.int().is_err() { break; }
                if r.uint().is_err() { break; }
                if r.ulong().is_err() { break; }
                if r.ulong().is_err() { break; }
            } else {
                break;
            }
            let loc_end = r.pos;
            out.push(raw[loc_start..loc_end].to_vec());
            // w / h / size
            if r.uint().is_err() { break; }
            if r.uint().is_err() { break; }
            if r.uint().is_err() { break; }
        }
        pos = r.pos.max(pos + 4);
    }

    Ok(out)
}

// ---- location object embedded in photoSize ----
pub const C_PHOTO_SIZE: u32 = 0x77BFB61B;
pub const C_PHOTO_SIZE_EMPTY: u32 = 0x0E17E23C;
pub const C_PHOTO_CACHED_SIZE: u32 = 0xE9A734FA;
/// Standard Telegram fileLocation#53D69076: { dc_id:int, volume_id:long, local_id:int, secret:long } (server returns this layout since 2026-11-28).
pub const C_FILE_LOCATION: u32 = 0x53D69076;
/// Legacy Potato custom photoSize.location constructor: { f1:int, f2:int, date:int, v1:long, v2:long }.
pub const C_PHOTO_SIZE_LOCATION: u32 = 0x44071204;

/// From messageMediaPhoto#B5223B0F bytes, decode the largest size as (width, height, size_bytes).
pub fn photo_meta(media: &[u8]) -> Option<(u32, u32, u32)> {
    if media.len() < 44 {
        return None;
    }
    let mut r = TLReader::new(&media[4..]);
    let mflags = r.int().ok()?;
    if (mflags & 1) == 0 {
        return None;
    }
    let mut pr = TLReader::new(&media[8..]);
    pr.ctor().ok()?;  // photo#9288DD29
    pr.int().ok()?;   // flags
    pr.ulong().ok()?; // id
    pr.ulong().ok()?; // access_hash
    pr.uint().ok()?;  // date
    if pr.ctor().ok()? != C_VECTOR {
        return None;
    }
    let n = pr.int().ok()?;
    let mut best: Option<(u32, u32, u32)> = None;
    for _ in 0..n {
        let sctor = match pr.ctor() { Ok(c) => c, Err(_) => break };
        if sctor == C_PHOTO_SIZE_EMPTY {
            pr.string().ok()?;
            continue;
        }
        if sctor == C_PHOTO_CACHED_SIZE {
            pr.string().ok()?;
            let lctor = pr.ctor().ok()?;
            if lctor == C_FILE_LOCATION {
                pr.int().ok()?; pr.ulong().ok()?; pr.int().ok()?; pr.ulong().ok()?;
            } else if lctor == C_PHOTO_SIZE_LOCATION {
                pr.int().ok()?; pr.int().ok()?; pr.uint().ok()?; pr.ulong().ok()?; pr.ulong().ok()?;
            } else {
                break;
            }
            let w = pr.uint().unwrap_or(0);
            let h = pr.uint().unwrap_or(0);
            let bytes = pr.bytes().ok()?;
            let sz = bytes.len() as u32;
            if best.map_or(true, |(bw, bh, _)| w.saturating_mul(h) >= bw.saturating_mul(bh)) {
                best = Some((w, h, sz));
            }
            continue;
        }
        if sctor != C_PHOTO_SIZE {
            break;
        }
        pr.string().ok()?;
        let lctor = pr.ctor().ok()?;
        if lctor == C_FILE_LOCATION {
            pr.int().ok()?; pr.ulong().ok()?; pr.int().ok()?; pr.ulong().ok()?;
        } else if lctor == C_PHOTO_SIZE_LOCATION {
            pr.int().ok()?; pr.int().ok()?; pr.uint().ok()?; pr.ulong().ok()?; pr.ulong().ok()?;
        } else {
            break;
        }
        let w = pr.uint().unwrap_or(0);
        let h = pr.uint().unwrap_or(0);
        let sz = pr.uint().unwrap_or(0);
        if best.map_or(true, |(bw, bh, _)| w.saturating_mul(h) >= bw.saturating_mul(bh)) {
            best = Some((w, h, sz));
        }
    }
    best
}


pub fn is_known_media_ctor(c: u32) -> bool {
    matches!(
        c,
        C_MEDIA_PHOTO
            | C_MEDIA_DOCUMENT
            | C_MEDIA_WEBPAGE
            | C_MEDIA_GEO
            | C_MEDIA_GEO_LIVE
            | C_MEDIA_CONTACT
            | C_MEDIA_VENUE
            | C_MEDIA_DICE
            | C_MEDIA_GAME
            | C_MEDIA_INVOICE
            | C_MEDIA_UNSUPPORTED
    )
}

/// Parse the media type in a message and return a human-readable placeholder.
/// `message#81FF9C4A`: ... date:int | text:string | [flags.2: media]
/// Scan media bytes for `documentAttributeFilename#15590068` and read the following TL string.
/// (A document thumb layout is not fixed, so attributes cannot be walked in order; scan instead.)
pub fn scan_document_filename(media: &[u8]) -> Option<String> {
    let pat = [0x68u8, 0x00, 0x59, 0x15]; // 0x15590068 little-endian
    let mut i = 0usize;
    while i + 5 <= media.len() {
        if media[i..i + 4] == pat {
            let lp = media[i + 4] as usize;
            let (hdr, len) = if lp == 0xFE && i + 8 <= media.len() {
                (
                    8usize,
                    media[i + 5] as usize
                        | ((media[i + 6] as usize) << 8)
                        | ((media[i + 7] as usize) << 16),
                )
            } else if lp != 0xFE {
                (5usize, lp)
            } else {
                i += 1;
                continue;
            };
            if len > 0 && i + hdr + len <= media.len() {
                if let Ok(t) = std::str::from_utf8(&media[i + hdr..i + hdr + len]) {
                    let t = t.trim();
                    if !t.is_empty() && !t.chars().any(|c| c.is_control()) {
                        return Some(t.to_string());
                    }
                }
            }
        }
        i += 1;
    }
    None
}

/// Decode file metadata from media bytes: (mime, size, filename).
/// Document layout (same as download): [media ctor][flags][inner document ctor][id:long][ah:long][date:int][mime:string][size:int]...
pub fn document_meta(media: &[u8]) -> Option<(String, i64, Option<String>)> {
    if media.len() < 24 {
        return None;
    }
    let mut r = TLReader::new(&media[8..]);
    r.ctor().ok()?; // inner document ctor
    r.ulong().ok()?; // id
    r.ulong().ok()?; // access_hash
    r.uint().ok()?; // date
    let mime = r.string().ok()?;
    let size = r.int().ok()? as i64;
    Some((mime, size, scan_document_filename(media)))
}

/// Human-readable size: 1.2 MB / 345 KB / 12 B.
pub fn human_size(n: i64) -> String {
    if n <= 0 {
        return String::new();
    }
    const KB: f64 = 1024.0;
    const MB: f64 = 1024.0 * 1024.0;
    const GB: f64 = 1024.0 * 1024.0 * 1024.0;
    let f = n as f64;
    if f >= GB {
        format!("{:.1} GB", f / GB)
    } else if f >= MB {
        format!("{:.1} MB", f / MB)
    } else if f >= KB {
        format!("{:.0} KB", f / KB)
    } else {
        format!("{} B", n)
    }
}

pub fn media_placeholder(ctor: u32) -> &'static str {
    match ctor {
        C_MEDIA_PHOTO => "[photo]",
        C_MEDIA_DOCUMENT => "[file]",
        C_MEDIA_WEBPAGE => "[link preview]",
        C_MEDIA_GEO => "[location]",
        C_MEDIA_GEO_LIVE => "[live location]",
        C_MEDIA_CONTACT => "[contact]",
        C_MEDIA_VENUE => "[venue]",
        C_MEDIA_DICE => "[animated emoji]",
        C_MEDIA_GAME => "[game]",
        C_MEDIA_INVOICE => "[invoice]",
        C_MEDIA_UNSUPPORTED => "[unsupported]",
        C_MEDIA_EMPTY => "",
        _ => "[media]",
    }
}
