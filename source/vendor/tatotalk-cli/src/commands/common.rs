// Potato CLI command implementations


use crate::types;

/// Full readable message text: body plus a media placeholder.
/// Plain text is returned as-is; photo/file messages return a placeholder such as "[photo]",
/// so a photo with no caption is not mistaken for an empty message.
pub fn display_text(m: &types::MessageItem) -> String {
    let body = m.text.trim();
    if m.media.is_empty() {
        return body.to_string();
    }
    if body.is_empty() {
        return m.media.clone();
    }
    format!("{} {}", body, m.media)
}

/// JSON-escape a string (including control characters).
pub fn json_escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 8);
    for ch in s.chars() {
        match ch {
            '\\' => out.push_str("\\\\"),
            '"' => out.push_str("\\\""),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out
}

use std::sync::atomic::{AtomicI32, Ordering};

/// Global timezone offset in seconds. Default is +8 hours; override with `--tz`.
/// This used to be hardcoded as `+8 * 3600`, which was wrong outside UTC+8.
pub static TZ_OFFSET_SECS: AtomicI32 = AtomicI32::new(8 * 3600);

/// Parse forms such as `--tz +08:00` / `--tz -05:00` / `--tz 0` and return the offset in seconds.
pub fn parse_tz(spec: &str) -> Result<i32, String> {
    let s = spec.trim();
    if s.is_empty() {
        return Err("timezone must not be empty".to_string());
    }
    // 2026-11-18: in Rust "+0800" parses as i32 **800**,
    // so a "bare number means hours" branch that ran before sign stripping consumed "+0800"
    // and reported "timezone hours out of range: 800".
    // Now strip the sign first, then decide whether the remainder is bare hours.
    let (sign, rest) = if let Some(r) = s.strip_prefix('+') {
        (1, r)
    } else if let Some(r) = s.strip_prefix('-') {
        (-1, r)
    } else {
        (1, s)
    };
    // Four digits ("0800") means HHMM and must be checked **before** "bare number is hours",
    // otherwise "+0800" is treated as 800 hours.
    if rest.len() == 4 && rest.chars().all(|c| c.is_ascii_digit()) {
        let h: i32 = rest[0..2].parse().map_err(|_| format!("invalid timezone hour: {}", &rest[0..2]))?;
        let m: i32 = rest[2..4].parse().map_err(|_| format!("invalid timezone minute: {}", &rest[2..4]))?;
        if h > 14 || m > 59 {
            return Err(format!("timezone out of range: {}", spec));
        }
        return Ok(sign * (h * 3600 + m * 60));
    }
    // Otherwise a bare number is hours (8 / -8)
    if let Ok(h) = rest.parse::<i32>() {
        if !(-14..=14).contains(&h) {
            return Err(format!("timezone hours out of range: {}", h));
        }
        return Ok(sign * h * 3600);
    }
    // 2026-11-18: accept "+0800" (no colon) — previously reported "hours out of range: 800"
    let (hh, mm) = match rest.split_once(':') {
        Some((a, b)) => (a, b),
        None if rest.len() == 4 => (&rest[0..2], &rest[2..4]),
        None => (rest, "0"),
    };
    let h: i32 = hh.parse().map_err(|_| format!("invalid timezone hour: {}", hh))?;
    let m: i32 = mm.parse().map_err(|_| format!("invalid timezone minute: {}", mm))?;
    if h > 14 || m > 59 {
        return Err(format!("timezone out of range: {}", spec));
    }
    Ok(sign * (h * 3600 + m * 60))
}

pub fn format_ts(unix: u32) -> String {
    format_ts_tz(unix, TZ_OFFSET_SECS.load(Ordering::Relaxed))
}

pub fn format_ts_tz(unix: u32, offset_secs: i32) -> String {
    let s = (unix as i64 + offset_secs as i64).max(0) as u64;
    let days = s / 86400;
    let rem = s % 86400;
    let hours = rem / 3600;
    let mins = (rem % 3600) / 60;
    let secs = rem % 60;

    // Compute year, month, and day from 1970
    let mut year = 1970u64;
    let mut d = days;
    loop {
        let leap = if (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0) { 1 } else { 0 };
        let days_in_year = 365 + leap;
        if d >= days_in_year {
            d -= days_in_year;
            year += 1;
        } else {
            break;
        }
    }
    let leap = if (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0) { 1 } else { 0 };
    let month_days = [31, 28 + leap, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31];
    let mut month = 1;
    for mdays in month_days.iter() {
        if d >= *mdays {
            d -= *mdays;
            month += 1;
        } else {
            break;
        }
    }
    let day = d + 1;
    format!("{:04}-{:02}-{:02} {:02}:{:02}:{:02}", year, month, day, hours, mins, secs)
}

// ---------------------------------------------------------------------------
// Entity name map: turn users/chats in a messages container into (ptype, id) -> name
// ---------------------------------------------------------------------------
pub type NameMap = std::collections::HashMap<(&'static str, u32), String>;

/// Build a name map from a messages container response.
pub fn name_map_from_container(raw: &[u8]) -> NameMap {
    let entities = types::parse_container_entities(raw);
    entities
        .into_iter()
        .map(|e| ((e.ptype, e.id), e.name))
        .collect()
}

/// Look up a name, or None if it is missing. Display falls back to the bare id via `human_from_id`.
pub fn name_of<'a>(map: &'a NameMap, ptype: &str, id: u32) -> Option<&'a str> {
    map.get(&(ptype_key(ptype), id)).map(|s| s.as_str())
}

/// ptype may be "user"/"chat"/"channel" across responses; normalize it to a &str key.
pub fn ptype_key(ptype: &str) -> &'static str {
    match ptype {
        "user" => "user",
        "chat" => "chat",
        "channel" => "channel",
        _ => "user",
    }
}

/// Sender display: `name(id)` when the name is known, otherwise `id`.
pub fn human_from_id(map: &NameMap, from_id: u32) -> String {
    if from_id == 0 {
        return "-".to_string();
    }
    match name_of(map, "user", from_id) {
        Some(n) => format!("{}({})", n, from_id),
        None => format!("{}", from_id),
    }
}

/// Reply display: ` reply#N` when this message replies to another, otherwise empty.
pub fn reply_disp(m: &types::MessageItem) -> String {
    match m.reply_to {
        Some(v) => format!(" reply#{}", v),
        None => String::new(),
    }
}

/// Reply JSON value: a numeric string, or null.
pub fn reply_json(m: &types::MessageItem) -> String {
    m.reply_to.map(|v| v.to_string()).unwrap_or_else(|| "null".to_string())
}

/// Forward display: ` fwd from <id>` when the message is forwarded, otherwise empty.
pub fn fwd_disp(m: &types::MessageItem) -> String {
    if m.fwd_from == 0 {
        String::new()
    } else {
        format!(" fwd from {}", m.fwd_from)
    }
}

/// Forward JSON value: a number, or null.
pub fn fwd_json(m: &types::MessageItem) -> String {
    if m.fwd_from == 0 {
        "null".to_string()
    } else {
        m.fwd_from.to_string()
    }
}


// ---------------------------------------------------------------------------
// Date filter: --since "2026-11-18" / "2026-11-18 15:30" / --days N
// ---------------------------------------------------------------------------
/// Howard Hinnant's days_from_civil: civil date to days since 1970-01-01.
pub fn days_from_civil(y: i64, m: i64, d: i64) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let mp = if m > 2 { m - 3 } else { m + 9 };
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146097 + doe - 719468
}

/// Parse "YYYY-MM-DD[ HH:MM[:SS]]" into unix seconds in the current --tz.
/// A missing HH:MM:SS is filled in as 00:00:00. Returns unix seconds.
pub fn parse_datetime(spec: &str) -> Result<u32, String> {
    let s = spec.trim();
    let (date_part, time_part) = match s.split_once(' ') {
        Some((a, b)) => (a, b.trim()),
        None => (s, ""),
    };
    let dparts: Vec<&str> = date_part.split('-').collect();
    if dparts.len() != 3 {
        return Err(format!("date must be YYYY-MM-DD: {}", spec));
    }
    let y: i64 = dparts[0].parse().map_err(|_| format!("invalid year: {}", dparts[0]))?;
    let m: i64 = dparts[1].parse().map_err(|_| format!("invalid month: {}", dparts[1]))?;
    let d: i64 = dparts[2].parse().map_err(|_| format!("invalid day: {}", dparts[2]))?;
    if !(1..=12).contains(&m) {
        return Err(format!("date out of range: {}", spec));
    }
    // 2026-11-19: previously only 1..=31 was checked, so "2026-02-31" silently rolled into March.
    // Now validate against the real length of that month, including leap years.
    let leap = (y % 4 == 0 && y % 100 != 0) || y % 400 == 0;
    let dim = [31, if leap { 29 } else { 28 }, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31];
    if !(1..=dim[(m - 1) as usize]).contains(&d) {
        return Err(format!(
            "date out of range: {} (month {} has only {} days)",
            spec, m, dim[(m - 1) as usize]
        ));
    }
    let (hh, mm, ss) = if time_part.is_empty() {
        (0i64, 0i64, 0i64)
    } else {
        let t: Vec<&str> = time_part.split(':').collect();
        if t.len() < 2 || t.len() > 3 {
            return Err(format!("time must be HH:MM[:SS]: {}", spec));
        }
        let h: i64 = t[0].parse().map_err(|_| format!("invalid hour: {}", t[0]))?;
        let mi: i64 = t[1].parse().map_err(|_| format!("invalid minute: {}", t[1]))?;
        let sec: i64 = if t.len() == 3 {
            t[2].parse().map_err(|_| format!("invalid second: {}", t[2]))?
        } else { 0 };
        if h > 23 || mi > 59 || sec > 59 {
            return Err(format!("time out of range: {}", spec));
        }
        (h, mi, sec)
    };
    let days = days_from_civil(y, m, d);
    let tz = TZ_OFFSET_SECS.load(Ordering::Relaxed) as i64;
    let unix = days * 86400 + hh * 3600 + mm * 60 + ss - tz;
    if unix < 0 {
        return Err(format!("time is before 1970: {}", spec));
    }
    Ok(unix as u32)
}

