use std::process;

use crate::commands;
use crate::config::CliProfile;
use crate::daemon_rpc;

use super::GlobalOpts;

pub(super) fn try_fastpath_via_daemon_rpc(opts: &GlobalOpts) -> bool {
    if opts.proxy.is_some() || opts.endpoint.is_some() {
        return false;
    }
    let sub = &opts.sub_args;
    let as_json = opts.as_json;

    match opts.cmd.as_str() {
        "send" => {
            let (mut peer, mut text, mut text_file) = (String::new(), String::new(), String::new());
            let (mut use_stdin, mut reply_to, mut bad_flag) = (false, None, false);
            let mut i = 0;
            while i < sub.len() {
                if sub[i] == "--peer" && i + 1 < sub.len() {
                    peer = sub[i + 1].clone();
                    i += 2;
                } else if sub[i] == "--text" && i + 1 < sub.len() {
                    text = sub[i + 1].clone();
                    i += 2;
                } else if (sub[i] == "--text-file" || sub[i] == "--file-text") && i + 1 < sub.len() {
                    text_file = sub[i + 1].clone();
                    i += 2;
                } else if sub[i] == "--stdin" {
                    use_stdin = true;
                    i += 1;
                } else if (sub[i] == "--reply-to" || sub[i] == "--reply") && i + 1 < sub.len() {
                    reply_to = sub[i + 1].parse().ok();
                    i += 2;
                } else if sub[i].starts_with("--") {
                    bad_flag = true;
                    break;
                } else {
                    i += 1;
                }
            }
            if !bad_flag && !use_stdin && !peer.is_empty() {
                let resolved = if !text_file.is_empty() {
                    std::fs::read_to_string(&text_file).ok()
                } else {
                    Some(text)
                };
                if let Some(t) = resolved.filter(|s| !s.trim().is_empty()) {
                    if let Ok(resp) = daemon_rpc::try_send(&peer, &t, reply_to) {
                        let target = resp.get("target").and_then(|v| v.as_str()).unwrap_or(&peer);
                        let rid = resp.get("real_id").and_then(|v| v.as_u64());
                        let verdict = resp.get("response").and_then(|v| v.as_str()).unwrap_or("daemon-rpc");
                        if as_json {
                            let rid_s = rid.map(|v| v.to_string()).unwrap_or_else(|| "null".to_string());
                            println!(
                                "{{\"status\":\"sent\",\"target\":\"{}\",\"real_id\":{},\"reply_to\":{},\"response\":\"{}\",\"via\":\"daemon-rpc\"}}",
                                target,
                                rid_s,
                                reply_to.map(|v| v.to_string()).unwrap_or_else(|| "null".to_string()),
                                verdict
                            );
                        } else {
                            let rt = reply_to.map(|v| format!(" (reply #{})", v)).unwrap_or_default();
                            let rid_disp = rid.map(|v| format!(", real_id {}", v)).unwrap_or_default();
                            println!("message sent to {}{} ({}{}, via daemon-rpc)", target, rt, verdict, rid_disp);
                        }
                        return true;
                    }
                }
            }
            false
        }
        "edit" => {
            let (mut peer, mut id, mut text, mut text_file) = (String::new(), 0i32, String::new(), String::new());
            let mut bad_flag = false;
            let mut i = 0;
            while i < sub.len() {
                if sub[i] == "--peer" && i + 1 < sub.len() {
                    peer = sub[i + 1].clone();
                    i += 2;
                } else if sub[i] == "--id" && i + 1 < sub.len() {
                    id = sub[i + 1].parse().unwrap_or(0);
                    i += 2;
                } else if sub[i] == "--text" && i + 1 < sub.len() {
                    text = sub[i + 1].clone();
                    i += 2;
                } else if (sub[i] == "--text-file" || sub[i] == "--file-text") && i + 1 < sub.len() {
                    text_file = sub[i + 1].clone();
                    i += 2;
                } else if sub[i].starts_with("--") {
                    bad_flag = true;
                    break;
                } else {
                    i += 1;
                }
            }
            if !bad_flag && !peer.is_empty() && id > 0 {
                let resolved = if !text_file.is_empty() {
                    std::fs::read_to_string(&text_file).ok()
                } else {
                    Some(text)
                };
                if let Some(t) = resolved.filter(|s| !s.trim().is_empty()) {
                    if let Ok(resp) = daemon_rpc::try_edit(&peer, id, &t) {
                        let target = resp.get("target").and_then(|v| v.as_str()).unwrap_or(&peer);
                        let verdict = resp.get("response").and_then(|v| v.as_str()).unwrap_or("daemon-rpc");
                        if as_json {
                            println!(
                                "{{\"status\":\"edited\",\"target\":\"{}\",\"msg_id\":{},\"response\":\"{}\",\"via\":\"daemon-rpc\"}}",
                                target, id, verdict
                            );
                        } else {
                            println!("message {} edited ({}, via daemon-rpc).", id, verdict);
                        }
                        return true;
                    }
                }
            }
            false
        }
        "history" if as_json => {
            let mut peer = "self".to_string();
            let (mut limit, mut offset_id) = (20i32, 0i32);
            let (mut from_id, mut since, mut until) = (None, None, None);
            let mut ok_args = true;
            let mut i = 0;
            while i < sub.len() {
                if sub[i] == "--peer" && i + 1 < sub.len() {
                    peer = sub[i + 1].clone();
                    i += 2;
                } else if sub[i] == "--limit" && i + 1 < sub.len() {
                    limit = sub[i + 1].parse().unwrap_or(20);
                    i += 2;
                } else if (sub[i] == "--offset-id" || sub[i] == "--offset") && i + 1 < sub.len() {
                    offset_id = sub[i + 1].parse().unwrap_or(0);
                    i += 2;
                } else if (sub[i] == "--from" || sub[i] == "--from-id") && i + 1 < sub.len() {
                    from_id = sub[i + 1].parse::<u32>().ok();
                    i += 2;
                } else if sub[i] == "--since" && i + 1 < sub.len() {
                    match commands::parse_datetime(&sub[i + 1]) {
                        Ok(t) => since = Some(t),
                        Err(_) => {
                            ok_args = false;
                            break;
                        }
                    }
                    i += 2;
                } else if sub[i] == "--until" && i + 1 < sub.len() {
                    match commands::parse_datetime(&sub[i + 1]) {
                        Ok(t) => until = Some(t),
                        Err(_) => {
                            ok_args = false;
                            break;
                        }
                    }
                    i += 2;
                } else if sub[i] == "--days" && i + 1 < sub.len() {
                    let d: i64 = sub[i + 1].parse().unwrap_or(1);
                    let now = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .unwrap()
                        .as_secs() as i64;
                    since = if d <= 0 { None } else { Some((now - d * 86400) as u32) };
                    i += 2;
                } else if sub[i].starts_with("--") {
                    ok_args = false;
                    break;
                } else {
                    i += 1;
                }
            }
            if ok_args && (1..=1000).contains(&limit) {
                if let Ok(json_s) = daemon_rpc::try_history(&peer, limit, offset_id, from_id, since, until) {
                    println!("{}", json_s);
                    return true;
                }
            }
            false
        }
        _ => false,
    }
}

pub(super) fn handle_daemon_autostart(autostart: i8, profile: &CliProfile) -> ! {
    #[cfg(windows)]
    {
        let run_key = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run";
        let reg_name = &profile.autostart_reg_name;
        if autostart == 2 {
            let out = process::Command::new("reg")
                .args(["delete", run_key, "/v", reg_name, "/f"])
                .output()
                .unwrap_or_else(|e| {
                    eprintln!("reg command failed: {}", e);
                    process::exit(1);
                });
            let ok = out.status.success() || String::from_utf8_lossy(&out.stdout).contains("unable to find");
            if ok {
                println!("removed logon autostart (HKCU Run\\{})", reg_name);
                process::exit(0);
            }
            eprintln!("failed to remove autostart: {}", String::from_utf8_lossy(&out.stderr).trim());
            process::exit(1);
        }
        let exe = std::env::current_exe().unwrap_or_else(|e| {
            eprintln!("failed to resolve own executable path: {}", e);
            process::exit(1);
        });
        let val = format!(
            "powershell -NoProfile -WindowStyle Hidden -Command Start-Process -WindowStyle Hidden \"{}\" -ArgumentList \"daemon\"",
            exe.display()
        );
        let out = process::Command::new("reg")
            .args(["add", run_key, "/v", reg_name, "/t", "REG_SZ", "/d", &val, "/f"])
            .output()
            .unwrap_or_else(|e| {
                eprintln!("reg command failed: {}", e);
                process::exit(1);
            });
        if !out.status.success() {
            eprintln!("failed to write autostart: {}", String::from_utf8_lossy(&out.stderr).trim());
            process::exit(1);
        }
        println!("installed logon autostart (HKCU Run\\{}; starts daemon hidden at login)", reg_name);
        process::exit(0);
    }
    #[cfg(not(windows))]
    {
        let _ = (autostart, profile);
        eprintln!("--autostart supports only Windows HKCU Run; on Linux/macOS use systemd --user or launchd to run `{} daemon`.", profile.bin_name);
        process::exit(1);
    }
}
