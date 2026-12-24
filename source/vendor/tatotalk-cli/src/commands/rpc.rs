
use crate::schema;
use crate::tl::TLWriter;
use crate::transport::PotatoConnection;
use crate::types;

#[allow(unused_imports)]
use super::*;

// 12. rpc — generic call to any of the 1280 methods
// ---------------------------------------------------------------------------
pub fn cmd_rpc(
    conn: &mut PotatoConnection,
    method: &str,
    peer_arg: Option<&str>,
    args: &[(String, String)],
    as_json: bool,
) -> Result<(), String> {
    let cid = match schema::find_ctor(method) {
        Some(c) => c,
        None => {
            return Err(format!(
                "unknown method '{}' — dots and underscores both work; `potato schema` lists all 1280",
                method
            ))
        }
    };

    let mut w = TLWriter::new();
    w.ctor(cid);

    // Where the peer is written (former defect #7):
    //
    // The old code always wrote --peer right after the ctor, before every --arg.
    // Many methods put peer in the 2nd or 3rd slot, and TL `flags:int` must be
    // the first field. The old layout shoved flags after the peer, misaligned
    // the args, and returned 400.
    //
    // Both forms work now:
    //   a) Inline placeholder (preferred; position is exact):
    //      --arg peer=@DemoGroup   or   --arg channel=@MyChannel
    //      It is inserted at whatever slot it occupies in the --arg sequence.
    //   b) Legacy --peer <x>: used only when no --arg is a peer placeholder.
    //      It is still prepended (correct for methods like getHistory, where
    //      peer is already the first field).
    let has_inline_peer = args.iter().any(|(n, _)| {
        matches!(n.as_str(), "peer" | "channel" | "user" | "from_id" | "to_peer")
    });
    if let Some(p) = peer_arg {
        let (spec, resolved_ah) = resolve_or_name(conn, p)?;
        if !has_inline_peer {
            write_input_peer(&mut w, &spec, resolved_ah)?;
        }
    }

    // Args accept an explicit type prefix. That covers cases flat encoding
    //   cannot express, such as "flags must be int32" and "a vector needs a count"
    //   (previously everything was int64 or string, and the layout often shifted):
    //   --arg name=int:5         → int32
    //   --arg name=long:123      → int64
    //   --arg name=0x1CB5C415:0  → write ctor + int as-is (empty vector, etc.)
    //   --arg name=vec:1,2,3     → vector<int32>{1,2,3}
    //   --arg name=str:hello     → TL string (explicit)
    //   --arg name=hello         → auto: pure digits are int32, anything else is string
    for (name, val) in args {
        // Inline peer placeholder: `--arg peer=@DemoGroup` / `--arg from_id=@Alice`.
        // Written as the matching inputPeer, at its position in the --arg sequence.
        if matches!(name.as_str(), "peer" | "channel" | "user" | "from_id" | "to_peer") {
            let p = val.trim();
            if p.is_empty() {
                return Err(format!("--arg {} value must not be empty", name));
            }
            let (spec, pah) = resolve_or_name(conn, p)?;
            // 2026-11-19: the to_peer branch was identical to the normal branch; dead code.
            write_input_peer(&mut w, &spec, pah)?;
            continue;
        }

        let raw = val.trim();
        if let Some((ty, body)) = raw.split_once(':') {
            match ty {
                "int" => {
                    let n: i32 = body.trim().parse()
                        .map_err(|_| format!("int arg must parse as i32: {}", body))?;
                    w.int(n);
                }
                "uint" => {
                    let n: u32 = body.trim().parse()
                        .map_err(|_| format!("uint arg must parse as u32: {}", body))?;
                    w.uint(n);
                }
                "long" | "i64" => {
                    let n: i64 = body.trim().parse()
                        .map_err(|_| format!("long arg must parse as i64: {}", body))?;
                    w.long(n);
                }
                "ulong" | "u64" => {
                    let n: u64 = body.trim().parse()
                        .map_err(|_| format!("ulong arg must parse as u64: {}", body))?;
                    w.ulong(n);
                }
                "str" | "string" => {
                    w.string(body);
                }
                "vec" => {
                    // vec:1,2,3 -> vector<int32>
                    let parts: Vec<i32> = body
                        .split(',')
                        .filter(|s| !s.trim().is_empty())
                        .map(|s| s.trim().parse::<i32>())
                        .collect::<Result<Vec<_>, _>>()
                        .map_err(|_| format!("vec elements must be i32: {}", body))?;
                    w.ctor(types::C_VECTOR).int(parts.len() as i32);
                    for v in parts {
                        w.int(v);
                    }
                }
                "ctor" => {
                    // ctor:0x1CB5C415 -> write the 4-byte constructor as-is
                    let s = body.trim().trim_start_matches("0x").trim_start_matches("0X");
                    let c = u32::from_str_radix(s, 16)
                        .map_err(|_| format!("ctor must be hexadecimal: {}", body))?;
                    w.ctor(c);
                }
                "raw" => {
                    // raw:deadbeef -> write arbitrary bytes as-is (for probing complex sub-structures)
                    let s = body.trim();
                    if s.len() % 2 != 0 {
                        return Err(format!("raw hex length must be even: {}", s));
                    }
                    let mut bytes = Vec::with_capacity(s.len() / 2);
                    let cs: Vec<char> = s.chars().collect();
                    for i in (0..cs.len()).step_by(2) {
                        let hi = cs[i].to_digit(16)
                            .ok_or_else(|| format!("invalid hex character: {}", cs[i]))?;
                        let lo = cs[i + 1].to_digit(16)
                            .ok_or_else(|| format!("invalid hex character: {}", cs[i + 1]))?;
                        bytes.push(((hi << 4) | lo) as u8);
                    }
                    w.buf.extend_from_slice(&bytes);
                }
                "bool" => {
                    // Write Potato's boolTrue / boolFalse constructors.
                    let t = body.trim().to_lowercase();
                    let c = if t == "true" || t == "1" { types::C_BOOL_TRUE } else { types::C_BOOL_FALSE };
                    w.ctor(c);
                }
                _ => {
                    // Unrecognized prefix: treat the whole token as a string, for compatibility.
                    w.string(raw);
                }
            }
            continue;
        }

        // No prefix: pure digits -> int32 (most flags are int32), otherwise TL string.
        if let Ok(n) = raw.parse::<i32>() {
            w.int(n);
        } else if let Ok(n) = raw.parse::<i64>() {
            w.long(n);
        } else {
            w.string(raw);
        }
    }

    let raw = conn.invoke(&w.build())?;
    let resp_ctor = if raw.len() >= 4 {
        u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]])
    } else {
        0
    };

    if as_json {
        println!(
            "{{\"method\":\"{}\",\"ctor\":\"0x{:08X}\",\"response_ctor\":\"0x{:08X}\",\"length\":{},\"hex\":\"{}\"}}",
            method, cid, resp_ctor, raw.len(), hex_string(&raw)
        );
    } else {
        println!("0x{:08X} -> 0x{:08X} ({} bytes)", cid, resp_ctor, raw.len());
        println!("raw ({} bytes)", raw.len());
        for (i, chunk) in raw.chunks(32).enumerate() {
            let hex: String = chunk.iter().map(|b| format!("{:02x} ", b)).collect();
            let asc: String = chunk.iter()
                .map(|&b| if (32..127).contains(&b) { b as char } else { '.' })
                .collect();
            println!("  {:04x}  {:<95}  {}", i * 32, hex.trim_end(), asc);
        }
    }
    Ok(())
}

fn hex_string(b: &[u8]) -> String {
    b.iter().map(|x| format!("{:02x}", x)).collect()
}

