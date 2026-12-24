use std::fs;
use std::io::{Read, Write};
use std::time::{SystemTime, UNIX_EPOCH};

use crate::crypto;
use crate::schema;
use crate::tl::{TLReader, TLWriter};
use crate::transport::PotatoConnection;
use crate::types;

#[allow(unused_imports)]
use super::*;

// ---------------------------------------------------------------------------
// 7b. download — pull media out of a history message and save it locally
// ---------------------------------------------------------------------------
/// Pull a downloadable locator out of a message's media bytes.
/// Fields are location bytes, a suggested extension, and a description.
pub(super) struct MediaLoc {
    /// Bytes placed directly in the upload.getFile location field (the whole messageMedia, or its inner object)
    pub(super) location: Vec<u8>,
    pub(super) ext: &'static str,
    pub(super) desc: String,
    /// Declared document size in bytes (0 for a photo means unknown), used for progress and a completeness check
    pub(super) size: i64,
    /// Original document filename (documentAttributeFilename#15590068); None for a photo
    pub(super) filename: Option<String>,
}

pub(super) fn extract_media_location(media: &[u8]) -> Result<MediaLoc, String> {
    if media.len() < 8 {
        return Err("media data is too short".to_string());
    }
    let ctor = u32::from_le_bytes([media[0], media[1], media[2], media[3]]);

    match ctor {
        // messageMediaPhoto#B5223B0F { flags:int, [flags.0: photo#9288DD29] }
        types::C_MEDIA_PHOTO => {
            let mut r = TLReader::new(&media[4..]);
            let mflags = r.int().map_err(|e| e.to_string())?;
            if (mflags & 1) == 0 {
                return Err("this photo message has no actual photo (it may have been stripped)".to_string());
            }
            // photo#9288DD29: ctor | flags | id:long | access_hash:long | date:int | sizes:Vector
            let photo = &media[8..];
            let mut pr = TLReader::new(photo);
            pr.ctor().ok();
            pr.int().ok();
            let photo_id = pr.ulong().unwrap_or(0);
            let _photo_ah = pr.ulong().unwrap_or(0);
            pr.uint().ok();
            if pr.ctor().ok() != Some(types::C_VECTOR) {
                return Err("photo.sizes vector is missing".to_string());
            }
            let n_sizes = pr.int().map_err(|e| e.to_string())?;
            // (volume_id, local_id, secret, px, size_bytes, type)
            let mut best: Option<(i64, i32, i64, u32, u32, String)> = None;
            for _ in 0..n_sizes {
                let sctor = match pr.ctor() { Ok(c) => c, Err(_) => break };
                if sctor == types::C_PHOTO_SIZE_EMPTY {
                    pr.string().ok();
                    continue;
                }
                if sctor == types::C_PHOTO_CACHED_SIZE {
                    pr.string().ok();
                    let lctor = match pr.ctor() { Ok(c) => c, Err(_) => break };
                    if lctor == types::C_FILE_LOCATION {
                        pr.int().ok(); pr.ulong().ok(); pr.int().ok(); pr.ulong().ok();
                    } else if lctor == types::C_PHOTO_SIZE_LOCATION {
                        pr.int().ok(); pr.int().ok(); pr.uint().ok(); pr.ulong().ok(); pr.ulong().ok();
                    } else {
                        break;
                    }
                    pr.uint().ok(); pr.uint().ok(); pr.bytes().ok();
                    continue;
                }
                if sctor != types::C_PHOTO_SIZE {
                    break;
                }
                let size_type = pr.string().unwrap_or_default();
                let lctor = match pr.ctor() { Ok(c) => c, Err(_) => break };
                let (vol_id, local_id, secret) = if lctor == types::C_FILE_LOCATION {
                    // Standard fileLocation#53D69076: { dc_id:int, volume_id:long, local_id:int, secret:long }
                    let _dc_id = pr.int().unwrap_or(0);
                    let vol = pr.ulong().unwrap_or(0) as i64;
                    let loc = pr.int().unwrap_or(0);
                    let sec = pr.ulong().unwrap_or(0) as i64;
                    (vol, loc, sec)
                } else if lctor == types::C_PHOTO_SIZE_LOCATION {
                    // Legacy Potato custom 0x44071204: ctor | f1:int | f2:int | date:int | v1:long | v2:long
                    let _f1 = pr.int().ok();
                    let _f2 = pr.int().ok();
                    pr.uint().ok();
                    let v1 = pr.ulong().unwrap_or(0);
                    let v2 = pr.ulong().unwrap_or(0) as i64;
                    (photo_id as i64, (v1 >> 32) as i32, v2)
                } else {
                    break;
                };
                let w = pr.uint().unwrap_or(0);
                let h = pr.uint().unwrap_or(0);
                let size_bytes = pr.uint().unwrap_or(0);
                let px = w.saturating_mul(h);
                let better = match &best {
                    Some((_, _, _, bpx, _, _)) => px >= *bpx,
                    None => true,
                };
                if better {
                    best = Some((vol_id, local_id, secret, px, size_bytes, size_type));
                }
            }
            let (vol_id, local_id, secret, _px, size_bytes, _size_type) =
                best.ok_or_else(|| "no downloadable location in photo.size".to_string())?;
            let mut w = TLWriter::new();
            w.ctor(0x14637196); // inputFileLocation#14637196
            w.long(vol_id);
            w.int(local_id);
            w.long(secret);
            // 2026-11-18: the extension used to be hardcoded as "jpg", so PNG/WebP/GIF were all stored as .jpg.
            // photoSize.type (x/y/z/w/m) carries no format. The real format is the byte magic,
            // so this stays "jpg" until download_to_file sees the first chunk and corrects the extension.
            Ok(MediaLoc {
                location: w.build(),
                ext: "jpg",
                desc: "photo".to_string(),
                size: size_bytes as i64,
                filename: None,
            })
        }
        // messageMediaDocument#7C4414D3 { flags:int, [flags.0: document] }
        types::C_MEDIA_DOCUMENT => {
            let mut r = TLReader::new(&media[4..]);
            let mflags = r.int().map_err(|e| e.to_string())?;
            if (mflags & 1) == 0 {
                return Err("this file message has no actual file".to_string());
            }
            // Document layout (fixed 2026-11-18: media still has an inner ctor 0x87232BC7):
            //   [7C4414D3][flags][87232BC7][id:long][ah:long][date:int][mime][size][thumb]...
            // Reading that inner ctor as the high 32 bits of id shifted id/access_hash by 4 bytes and download returned 404.
            let inner = &media[8..];
            let mut dr = TLReader::new(inner);
            dr.ctor().ok();                       // inner document ctor = 0x87232BC7 (previously not consumed)
            let doc_id = dr.ulong().unwrap_or(0) as i64;
            let doc_ah = dr.ulong().unwrap_or(0) as i64;
            dr.uint().ok();
            let mime = dr.string().unwrap_or_default();
            // size:int follows mime immediately (the declared document size; download uses it for progress and the check)
            let doc_size = dr.int().unwrap_or(0) as i64;
            // The filename is in the attributes vector (documentAttributeFilename#15590068).
            // The thumb layout is not fixed, so scan for that ctor and then read the TL string.
            let filename = find_document_filename(&media);
            // 2026-11-18 Frida capture: inputDocumentFileLocation#430F0724
            //   { id:long, access_hash:long, version:int } — version is always 0
            let mut w = TLWriter::new();
            w.ctor(0x430F0724);
            w.long(doc_id);
            w.long(doc_ah);
            w.int(0);
            let ext = match mime.as_str() {
                "application/zip" => "zip",
                "application/pdf" => "pdf",
                "text/plain" => "txt",
                "image/jpeg" => "jpg",
                "image/png" => "png",
                "image/gif" => "gif",
                "image/webp" => "webp",
                "video/mp4" => "mp4",
                "audio/mpeg" => "mp3",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document" => "docx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" => "xlsx",
                "application/vnd.openxmlformats-officedocument.presentationml.presentation" => "pptx",
                "application/msword" => "doc",
                "application/vnd.ms-excel" => "xls",
                "application/x-rar-compressed" => "rar",
                "application/x-7z-compressed" => "7z",
                "application/json" => "json",
                _ => "bin",
            };
            Ok(MediaLoc {
                location: w.build(),
                ext,
                desc: format!("document({})", mime),
                size: doc_size,
                filename,
            })
        }
        types::C_MEDIA_EMPTY => Err("this message has no media".to_string()),
        types::C_MEDIA_WEBPAGE => Err("this is a link preview and has no downloadable file".to_string()),
        types::C_MEDIA_GEO | types::C_MEDIA_GEO_LIVE => Err("this is a location message and has no file".to_string()),
        types::C_MEDIA_CONTACT => Err("this is a contact message and has no file".to_string()),
        types::C_MEDIA_VENUE => Err("this is a venue message and has no file".to_string()),
        types::C_MEDIA_DICE => Err("this is an animated emoji and has no file".to_string()),
        types::C_MEDIA_GAME => Err("this is a game and has no file".to_string()),
        types::C_MEDIA_INVOICE => Err("this is an invoice and has no file".to_string()),
        other => Err(format!("downloading media type 0x{:08X} is not supported yet", other)),
    }
}

pub fn cmd_download(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    msg_id: i32,
    out_path: &str,
    as_json: bool,
) -> Result<(), String> {
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;

    // ① Locate this message and take its raw media bytes.
    // 2026-11-18: fetching a fixed "latest 100" and then searching reported
    // "message #N not found" for anything older than 100, even when get could still read it.
    // getHistory with offset_id=N returns only messages with id<N, so offset_id=msg_id+1
    // and limit=1 hit this one message exactly (that is what fetch_single_message does).
    let raw = fetch_history_at(conn, &spec, access_hash, msg_id)?;
    let media_bytes = types::find_message_media(&raw, msg_id as u32)?
        .ok_or_else(|| format!(
            "in dialog {}, message #{} was not found (it may have been deleted, or it is not a media message)",
            spec, msg_id
        ))?;

    let loc = extract_media_location(&media_bytes)?;

    // ② Destination: an empty or directory --out becomes <default_download_dir>/<MMDD>/<original name>
    let final_path = resolve_out_path(out_path, &spec, msg_id, &loc);
    if !as_json {
        if loc.size > 0 {
            eprintln!(
                "downloading {} (#{}, {:.1} MB) -> {}",
                loc.desc,
                msg_id,
                loc.size as f64 / 1048576.0,
                final_path
            );
        } else {
            eprintln!("downloading {} (#{}) -> {}", loc.desc, msg_id, final_path);
        }
    }

    // ③ Size check: 4GB is the theoretical limit of a 4-byte offset. Above that, fail immediately instead of spending bandwidth.
    if loc.size > 4_290_000_000 {
        return Err(format!(
            "file {:.0} MB exceeds the protocol addressable limit of 4091MB (upload.getFile offset is only 4 bytes)",
            loc.size as f64 / 1048576.0
        ));
    }

    // ④ Stream the download (the returned path may have a magic-corrected extension for photos)
    let (written, final_path) = download_to_file(conn, &loc, &final_path, &format!("#{}", msg_id))?;

    if as_json {
        println!(
            "{{\"status\":\"downloaded\",\"kind\":\"{}\",\"target\":\"{}\",\"msg_id\":{},\"file\":\"{}\",\"bytes\":{}}}",
            loc.desc, spec, msg_id, json_escape(&final_path), written
        );
    } else {
        println!("downloaded {} (#{}) -> {} ({} bytes)", loc.desc, msg_id, final_path, written);
    }
    Ok(())
}


// ---------------------------------------------------------------------------
// 7d. takeout download — Potato wraps the call in invokeWithTakeout
// ---------------------------------------------------------------------------
/// Potato's client sends upload.getFile inside `invokeWithTakeout#ACA9FD2E`
/// (`MTPinvokeWithTakeout` appears 102 times in the binary, and the C++
///  mangled name of `upload_getFile` is `MTPinvokeWithTakeout<MTPupload_getFile>`).
///
/// The sequence has to be:
///   ① account.initTakeoutSession#F05B4804 { flags: bit3=files, file_max_size }
///      -> returns account.takeout#4DBA4501 { id:long }
///   ② invokeWithTakeout#ACA9FD2E { takeout_id:long, query:upload.getFile }
///   ③ account.finishTakeoutSession#1D2652EE { flags, takeout_id }
fn init_takeout(conn: &mut PotatoConnection) -> Result<i64, String> {
    // Fields of account.initTakeoutSession in Potato's scheme (from the binary name table):
    //   flags | [bit0] message_users | [bit1] message_chats | [bit2] message_megagroups
    //         | [bit3] message_channels | [bit4] files | [bit5] file_max_size
    // Upstream Telegram puts files at bit3, but Potato inserts message_channels,
    // so the bit positions may all shift later. Try the most conservative form: files on, no file_max_size.
    let attempts: Vec<(i32, Option<i64>, &str)> = vec![
        (1 << 4, None, "files=bit4"),                       // Potato bit order (includes megagroups + channels)
        (1 << 3, None, "files=bit3 (upstream bit order)"),
        (1 << 4, Some(20 * 1024 * 1024), "files=bit4 + max_size"),
        (1 << 3, Some(20 * 1024 * 1024), "files=bit3 + max_size"),
    ];

    let mut last_err = String::new();
    for (flags, max_size, label) in attempts {
        let mut w = TLWriter::new();
        w.ctor(schema::find_ctor("account.initTakeoutSession").unwrap());
        w.int(flags);
        if let Some(ms) = max_size {
            w.long(ms);
        }
        match conn.invoke(&w.build()) {
            Ok(raw) => {
                let ctor = if raw.len() >= 4 {
                    u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]])
                } else { 0 };
                if ctor == 0x4DBA4501 && raw.len() >= 12 {
                    let id = i64::from_le_bytes([
                        raw[4], raw[5], raw[6], raw[7], raw[8], raw[9], raw[10], raw[11],
                    ]);
                    return Ok(id);
                }
                last_err = format!("{}: response 0x{:08X}", label, ctor);
            }
            Err(e) => last_err = format!("{}: {}", label, e.lines().next().unwrap_or("failed")),
        }
    }
    Err(format!("initTakeoutSession: all attempts failed, last error: {}", last_err))
}

fn finish_takeout(conn: &mut PotatoConnection, takeout_id: i64) -> Result<(), String> {
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("account.finishTakeoutSession").unwrap());
    w.int(0);          // flags
    w.long(takeout_id);
    let raw = conn.invoke(&w.build())?;
    let ctor = if raw.len() >= 4 {
        u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]])
    } else { 0 };
    if ctor == types::C_BOOL_TRUE { Ok(()) }
    else { Err(format!("finishTakeoutSession returned 0x{:08X}", ctor)) }
}

/// Send upload.getFile wrapped in a takeout
fn takeout_get_file(
    conn: &mut PotatoConnection,
    takeout_id: i64,
    location: &[u8],
    offset: i32,
    limit: i32,
) -> Result<Vec<u8>, String> {
    let mut w = TLWriter::new();
    w.ctor(schema::find_ctor("invokeWithTakeout").unwrap());
    w.long(takeout_id);
    // query is !X (the method itself); inline upload.getFile directly
    w.ctor(schema::find_ctor("upload.getFile").unwrap());
    w.buf.extend_from_slice(location);
    w.int(offset);
    w.int(limit);
    conn.invoke(&w.build())
}

pub fn cmd_download_takeout(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    msg_id: i32,
    out_path: &str,
    as_json: bool,
) -> Result<(), String> {
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;

    // 2026-11-19: fetching a fixed "latest 100" and then searching reported
    // "not found in the latest 100" for every older message. Fetch by id, same as download
    // (getHistory offset_id=N returns only id<N, so offset_id=id+1 and limit=1 hit it exactly).
    let raw = fetch_history_at(conn, &spec, access_hash, msg_id)?;
    let media_bytes = types::find_message_media(&raw, msg_id as u32)?
        .ok_or_else(|| format!(
            "in dialog {}, message #{} was not found (it may have been deleted, or it is not a media message)",
            spec, msg_id
        ))?;
    let loc = extract_media_location(&media_bytes)?;

    // ① Open the takeout
    let takeout_id = init_takeout(conn)?;
    if !as_json {
        println!("① initTakeoutSession -> id={}", takeout_id);
    }

    // ② Read inside the takeout
    let result = (|| -> Result<Vec<u8>, String> {
        let resp = takeout_get_file(conn, takeout_id, &loc.location, 0, 4096)?;
        if resp.len() < 4 {
            return Err("upload.getFile response too short".to_string());
        }
        let c = u32::from_le_bytes([resp[0], resp[1], resp[2], resp[3]]);
        if c != 0x096A18D5 {
            return Err(format!("upload.getFile unexpected response 0x{:08X}", c));
        }
        let mut rr = TLReader::new(&resp[4..]);
        rr.ctor().ok();
        rr.int().ok();
        rr.bytes().map_err(|e| e.to_string())
    })();

    // ③ Close the takeout (always, whether the read succeeded or not)
    let _ = finish_takeout(conn, takeout_id);

    let data = result?;
    if data.is_empty() {
        return Err("read 0 bytes inside the takeout (the server still returned empty)".to_string());
    }

    let final_path = if out_path.is_empty() {
        format!("potato_{}_{}.{}", spec.replace('_', "-"), msg_id, loc.ext)
    } else if !out_path.contains('.') {
        format!("{}.{}", out_path, loc.ext)
    } else {
        out_path.to_string()
    };
    fs::write(&final_path, &data).map_err(|e| format!("failed to write '{}': {}", final_path, e))?;

    if as_json {
        println!(
            "{{\"status\":\"downloaded\",\"kind\":\"{}\",\"msg_id\":{},\"file\":\"{}\",\"bytes\":{},\"via\":\"invokeWithTakeout\"}}",
            loc.desc, msg_id, json_escape(&final_path), data.len()
        );
    } else {
        println!("downloaded {} (#{}) -> {} ({} bytes, via takeout)", loc.desc, msg_id, final_path, data.len());
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// 7c. download-self — upload, send, and read on the same connection, to test the "same session" assumption
// ---------------------------------------------------------------------------
/// Some implementations require upload.getFile and upload.saveFilePart to finish in the same session.
/// Every earlier download attempt was "a file uploaded by another process, read on a new connection",
/// so the same-session path was never checked. This function is that experiment.
pub fn cmd_download_self(
    conn: &mut PotatoConnection,
    peer_arg: &str,
    as_json: bool,
) -> Result<(), String> {
    let (spec, access_hash) = resolve_or_name(conn, peer_arg)?;

    // Bytes that can be checked (PNG header plus a custom tail)
    let payload: Vec<u8> = {
        let mut v = vec![
            0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        ];
        v.extend_from_slice(b"POTATO-SELFTEST-0123456789");
        v
    };
    let md5 = crypto::md5(&payload);
    let md5_str = md5.iter().map(|b| format!("{:02x}", b)).collect::<String>();
    let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
    let file_id = (now as i64) & 0x7FFFFFFFFFFFFFFF;
    let filename = "selftest.png";

    // ① Upload on this same connection
    let mut w_up = TLWriter::new();
    w_up.ctor(schema::find_ctor("upload.saveFilePart").unwrap());
    w_up.long(file_id);
    w_up.int(0);
    w_up.bytes(&payload);
    let up_raw = conn.invoke(&w_up.build())?;
    let up_verdict = types::judge_response(&up_raw, "upload part")?;
    if !as_json {
        println!("① uploaded {}B -> {}", payload.len(), up_verdict);
    }

    // ② Send on this same connection
    let mut w_m = TLWriter::new();
    w_m.ctor(schema::find_ctor("messages.sendMedia").unwrap());
    w_m.int(0);
    write_input_peer(&mut w_m, &spec, access_hash)?;
    w_m.ctor(0x2F37E231);        // inputMediaUploadedPhoto
    w_m.int(0);
    w_m.ctor(0xF52FF27F);        // inputFile
    w_m.long(file_id);
    w_m.int(1);
    w_m.string(filename);
    w_m.string(&md5_str);
    w_m.string("selftest");
    w_m.long(((now.wrapping_add(1)) as i64) & 0x7FFFFFFFFFFFFFFF);
    let send_raw = conn.invoke(&w_m.build())?;
    let send_verdict = types::judge_response(&send_raw, "send self-test media")?;
    if !as_json {
        println!("② sent -> {}", send_verdict);
    }

    // ③ Read back on this same connection and take the photoSize.location of the row just stored
    let mut wv = TLWriter::new();
    wv.ctor(schema::find_ctor("messages.getHistory").unwrap());
    write_input_peer(&mut wv, &spec, access_hash)?;
    wv.int(0); wv.int(0); wv.int(0); wv.int(3);
    wv.int(0); wv.int(0); wv.int(0);
    let hist = conn.invoke(&wv.build())?;
    let locs = types::extract_all_photo_locations(&hist)?;
    if locs.is_empty() {
        return Err("self-test failed: read-back found no photo location".to_string());
    }
    if !as_json {
        println!("③ read back {} location(s)", locs.len());
    }

    // ④ Read each one on this same connection and report the real result
    let mut results = Vec::new();
    for (i, loc) in locs.iter().enumerate() {
        let mut wf = TLWriter::new();
        wf.ctor(schema::find_ctor("upload.getFile").unwrap());
        wf.buf.extend_from_slice(loc);
        wf.int(0);
        wf.int(4096);
        match conn.invoke(&wf.build()) {
            Ok(resp) => {
                if resp.len() >= 4 {
                    let c = u32::from_le_bytes([resp[0], resp[1], resp[2], resp[3]]);
                    if c == 0x096A18D5 {
                        let mut rr = TLReader::new(&resp[4..]);
                        rr.ctor().ok();
                        rr.int().ok();
                        let bytes = rr.bytes().unwrap_or_default();
                        let match_head = bytes.starts_with(&[0x89, 0x50, 0x4E, 0x47]);
                        results.push(format!(
                            "loc[{}]: upload.file, {} bytes, header_match={}",
                            i,
                            bytes.len(),
                            match_head
                        ));
                        if bytes.len() >= payload.len() && bytes == payload {
                            results.push(format!("loc[{}]: ✅ matches the uploaded bytes exactly", i));
                        }
                    } else {
                        results.push(format!("loc[{}]: response 0x{:08X}", i, c));
                    }
                }
            }
            Err(e) => results.push(format!("loc[{}]: {}", i, e.lines().next().unwrap_or("failed"))),
        }
    }

    if as_json {
        println!(
            "{{\"upload\":\"{}\",\"send\":\"{}\",\"locations\":{},\"results\":[{}]}}",
            json_escape(&up_verdict),
            json_escape(&send_verdict),
            locs.len(),
            results.iter().map(|r| format!("\"{}\"", json_escape(r))).collect::<Vec<_>>().join(",")
        );
    } else {
        println!("④ read results:");
        for r in &results {
            println!("   {}", r);
        }
    }
    Ok(())
}


// ---------------------------------------------------------------------------
// 7z. raw-getfile — call upload.getFile with a given location hex string
// ---------------------------------------------------------------------------
/// Diagnostic command: `--loc-hex` is the full location TL bytes (including the ctor), used to check
/// that the protocol path works. It does not depend on a chat or a message (upload.getFile only knows the location).
pub fn cmd_raw_getfile(
    conn: &mut PotatoConnection,
    loc_hex: &str,
    out_path: &str,
    limit: i32,
    max_bytes: usize,
    start_offset: i32,
    once: bool,
) -> Result<(), String> {
    let hex: String = loc_hex.chars().filter(|c| !c.is_whitespace()).collect();
    if hex.len() % 2 != 0 {
        return Err("--loc-hex must be even-length hexadecimal".to_string());
    }
    let mut loc = Vec::with_capacity(hex.len() / 2);
    let hb = hex.as_bytes();
    let mut i = 0;
    while i + 1 < hb.len() {
        let hi = (hb[i] as char).to_digit(16).ok_or("loc-hex contains an invalid character")?;
        let lo = (hb[i + 1] as char).to_digit(16).ok_or("loc-hex contains an invalid character")?;
        loc.push((hi * 16 + lo) as u8);
        i += 2;
    }
    println!("location {} bytes: {}", loc.len(), hex.to_lowercase());

    let mut data: Vec<u8> = Vec::new();
    let mut offset = start_offset;
    loop {
        let mut wf = TLWriter::new();
        wf.ctor(schema::find_ctor("upload.getFile").unwrap());
        wf.buf.extend_from_slice(&loc);
        wf.int(offset);
        wf.int(limit);
        let raw = conn.invoke(&wf.build())?;
        if raw.len() < 4 {
            return Err("upload.getFile response too short".to_string());
        }
        let c = u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]]);
        if c != 0x096A18D5 {
            return Err(format!("unexpected response 0x{:08X}", c));
        }
        let mut rr = TLReader::new(&raw[4..]);
        let _ftype = rr.ctor().map_err(|e| e.to_string())?;
        let _mtime = rr.int().unwrap_or(0);
        let bytes = rr.bytes().map_err(|e| e.to_string())?;
        let got = bytes.len() as i32;
        data.extend_from_slice(&bytes);
        if once || got < limit {
            break;
        }
        offset += got;
        if data.len() > max_bytes {
            return Err(format!("exceeded the {} byte limit, aborting", max_bytes));
        }
    }
    if data.is_empty() {
        return Err("downloaded 0 bytes".to_string());
    }
    if !out_path.is_empty() {
        fs::write(out_path, &data).map_err(|e| format!("failed to write {}: {}", out_path, e))?;
        println!("wrote {} ({} bytes)", out_path, data.len());
    }
    // Print the first 32 bytes as hex so the file type is visible
    let head = &data[..data.len().min(32)];
    println!(
        "first {} bytes: {}",
        head.len(),
        head.iter().map(|b| format!("{:02x}", b)).collect::<String>()
    );
    Ok(())
}




/// Stream a download to a file: write `<path>.part` first, then rename when the transfer finishes.
/// Every 8MB, print one progress line on stderr so a large download (hundreds of MB) shows the process is alive.
/// Cap 1900MB (upload.getFile offset is an int32 and overflows past 2GB).
pub(super) fn download_to_file(
    conn: &mut PotatoConnection,
    loc: &MediaLoc,
    path: &str,
    tag: &str,
) -> Result<(u64, String), String> {
    const CHUNK: i32 = 512 * 1024;
    const REPORT_EVERY: u64 = 8 * 1024 * 1024;
    // upload.getFile's offset is 4 bytes on the wire. Read as unsigned, the limit is 4GB
    // (Telegram Premium's 4GB files rely on an unsigned offset).
    // If the server treats it as signed, offsets past 2GB return 404 — the error branch below says so.
    const MAX_BYTES: u64 = 4_290_000_000;

    let part = format!("{}.part", path);
    if let Some(parent) = std::path::Path::new(path).parent() {
        fs::create_dir_all(parent).map_err(|e| format!("failed to create directory {}: {}", parent.display(), e))?;
    }
    // 2026-11-19: resume — if .part exists and is smaller than the declared size, continue from that point.
    // A large file (hundreds of MB) does not restart after a network blip. Photo sizes are carried too, so the same rule applies.
    let mut resume_from: u64 = 0;
    if let Ok(meta) = fs::metadata(&part) {
        let part_len = meta.len();
        let total_declared = loc.size.max(0) as u64;
        if total_declared > 0 && part_len > 0 && part_len < total_declared {
            resume_from = part_len;
            eprintln!(
                "  {} resume point found at {} ({:.1} MB), resuming",
                tag,
                part,
                part_len as f64 / 1048576.0
            );
        } else if part_len >= total_declared && total_declared > 0 {
            // .part has reached (or passed) the declared size: treat it as finished and go straight to rename
            resume_from = part_len;
        } else if total_declared == 0 && part_len > 0 {
            // Size is unknown (a bad response); resuming could splice the wrong file — start over
            let _ = fs::remove_file(&part);
        }
    }
    let mut f = if resume_from > 0 {
        fs::OpenOptions::new()
            .append(true)
            .open(&part)
            .map_err(|e| format!("failed to open resume file {}: {}", part, e))?
    } else {
        fs::File::create(&part).map_err(|e| format!("failed to create {}: {}", part, e))?
    };
    let total = loc.size.max(0) as u64;
    let mut written: u64 = resume_from;
    // Unsigned increment: a file past 2GB needs offsets in 0x8000_0000..0xFFFF_FFFF
    let mut offset: u32 = resume_from as u32;
    let mut next_report: u64 = resume_from + REPORT_EVERY;

    let run = (|| -> Result<(), String> {
        // The resume point already reached the declared size: skip the download loop and rename
        if total > 0 && written >= total {
            return Ok(());
        }
        loop {
            let mut wf = TLWriter::new();
            wf.ctor(schema::find_ctor("upload.getFile").unwrap());
            wf.buf.extend_from_slice(&loc.location);
            // The offset field is 4 bytes; write the u32 by truncating bits (past 2GB the byte order matches the unsigned value)
            wf.int(offset as i32);
            wf.int(CHUNK);
            let chunk_raw = match conn.invoke(&wf.build()) {
                Ok(v) => v,
                Err(e) if e.contains("timed out") => {
                    return Err(format!(
                        "download timed out (no reply for 25s): the location was rejected by the server or the network dropped. original error: {}",
                        e
                    ));
                }
                Err(e) if e.contains("404") && offset >= 0x8000_0000 => {
                    return Err(format!(
                        "after {} bytes the server returned 404: it treats offset as a signed 32-bit value, so the range past 2GB is not addressable — this file ({:.1} MB) exceeds the single-file download limit it supports.",
                        written,
                        loc.size as f64 / 1048576.0
                    ));
                }
                Err(e) => return Err(e),
            };
            if chunk_raw.len() < 4 {
                return Err("upload.getFile returned an empty response".to_string());
            }
            let c = u32::from_le_bytes([chunk_raw[0], chunk_raw[1], chunk_raw[2], chunk_raw[3]]);
            if c == types::C_MEDIA_EMPTY {
                break;
            }
            if c != 0x096A18D5 {
                return Err(format!("upload.getFile unexpected response 0x{:08X}", c));
            }
            let mut rr = TLReader::new(&chunk_raw[4..]);
            rr.ctor().map_err(|e| e.to_string())?;
            rr.int().ok();
            let bytes = rr.bytes().map_err(|e| e.to_string())?;
            if bytes.is_empty() {
                break;
            }
            f.write_all(&bytes).map_err(|e| format!("failed to write {}: {}", part, e))?;
            let got = bytes.len();
            written += got as u64;
            offset = offset.wrapping_add(got as u32);
            if written >= next_report {
                next_report += REPORT_EVERY;
                if total > 0 {
                    eprintln!(
                        "  {} downloading {:.1}/{:.1} MB ({:.1}%)",
                        tag,
                        written as f64 / 1048576.0,
                        total as f64 / 1048576.0,
                        written as f64 * 100.0 / total as f64
                    );
                } else {
                    eprintln!("  {} downloading {:.1} MB", tag, written as f64 / 1048576.0);
                }
            }
            if written > MAX_BYTES {
                return Err(format!("file exceeds {} MB (int32 offset limit), aborted", MAX_BYTES / 1048576));
            }
            if (got as i32) < CHUNK {
                break;
            }
        }
        Ok(())
    })();

    if let Err(e) = run {
        let _ = f.flush();
        drop(f);
        let _ = fs::remove_file(&part);
        return Err(e);
    }
    f.flush().map_err(|e| format!("failed to flush {}: {}", part, e))?;
    drop(f);
    if written == 0 {
        let _ = fs::remove_file(&part);
        return Err("downloaded content is empty".to_string());
    }
    if total > 0 && written != total {
        eprintln!("  ⚠️ size mismatch: declared {} bytes, received {} bytes (file kept; please verify)", total, written);
    }

    // 2026-11-18: correct a photo extension from the actual byte magic
    // (photoSize.type has no format, so everything used to be stored as .jpg and PNG/WebP/GIF were misnamed).
    // 2026-11-19: `path.trim_end_matches(loc.ext)` used to strip a repeated suffix too far
    // (for example "a.jpg.jpg" became "a."). Rename from file_stem instead.
    let mut final_path = path.to_string();
    if loc.filename.is_none() && loc.desc == "photo" {
        if let Ok(mut f) = fs::File::open(&part) {
            let mut head = [0u8; 16];
            let n = f.read(&mut head).unwrap_or(0);
            if let Some(ext) = ext_from_magic(&head[..n]) {
                if ext != loc.ext {
                    let pp = std::path::Path::new(path);
                    let stem = pp.file_stem().map(|s| s.to_string_lossy().to_string())
                        .unwrap_or_else(|| path.to_string());
                    let dir = pp.parent().map(|d| d.to_string_lossy().to_string())
                        .unwrap_or_default();
                    let cand = if dir.is_empty() {
                        format!("{}.{}", stem, ext)
                    } else {
                        format!("{}/{}.{}", dir, stem, ext)
                    };
                    if cand != path {
                        final_path = cand;
                    }
                }
            }
        }
    }

    fs::rename(&part, &final_path)
        .map_err(|e| format!("failed to rename {} -> {}: {}", part, final_path, e))?;
    Ok((written, final_path))
}

