//! Command-line parsing and dispatch for `tatotalk-cli` and profile-based wrappers.

mod dispatch;
mod fastpath;
mod help;

pub use help::print_help;

use std::process;

use crate::commands;
use crate::config::{self, CliProfile};
use crate::transport;

pub(super) struct GlobalOpts {
    as_json: bool,
    proxy: Option<String>,
    endpoint: Option<String>,
    cmd: String,
    sub_args: Vec<String>,
}

fn install_broken_pipe_hook() {
    let default_hook = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        let msg = info.to_string();
        if msg.contains("failed printing to stdout")
            || msg.contains("failed printing to stderr")
            || msg.contains("os error 232")
        {
            std::process::exit(0);
        }
        default_hook(info);
    }));
}

fn parse_global_args(args: &[String], profile: &CliProfile) -> Option<GlobalOpts> {
    if args.len() < 2 {
        print_help(profile);
        return None;
    }

    let mut as_json = false;
    let mut proxy: Option<String> = None;
    let mut endpoint: Option<String> = None;
    let mut tz_arg: Option<String> = None;
    let mut cmd_start = 1;

    while cmd_start < args.len() {
        if args[cmd_start] == "--json" {
            as_json = true;
            cmd_start += 1;
        } else if args[cmd_start] == "--proxy" && cmd_start + 1 < args.len() {
            proxy = Some(args[cmd_start + 1].clone());
            cmd_start += 2;
        } else if (args[cmd_start] == "--dc" || args[cmd_start] == "--endpoint")
            && cmd_start + 1 < args.len()
        {
            endpoint = Some(args[cmd_start + 1].clone());
            cmd_start += 2;
        } else if args[cmd_start] == "--tz" && cmd_start + 1 < args.len() {
            tz_arg = Some(args[cmd_start + 1].clone());
            cmd_start += 2;
        } else if args[cmd_start] == "-h" || args[cmd_start] == "--help" {
            print_help(profile);
            return None;
        } else if args[cmd_start].starts_with("--") {
            eprintln!("unknown global option: {}", args[cmd_start]);
            process::exit(1);
        } else {
            break;
        }
    }

    if cmd_start >= args.len() {
        print_help(profile);
        return None;
    }

    let cmd = args[cmd_start].clone();
    let raw_sub = &args[cmd_start + 1..];
    let flag_options = ["--stdin", "--once", "--all", "--dated", "--json", "-h", "--help", "--unpin", "--silent", "--upload", "--direct", "--log", "--since-last", "--autostart", "--autostart-remove"];
    let mut prev_takes_value = false;
    let sub_args: Vec<String> = raw_sub
        .iter()
        .filter(|a| {
            let is_json_switch = a.as_str() == "--json" && !prev_takes_value;
            prev_takes_value = a.starts_with("--") && !flag_options.contains(&a.as_str());
            if is_json_switch {
                as_json = true;
                false
            } else {
                true
            }
        })
        .cloned()
        .collect();

    if let Some(tz) = tz_arg.as_deref() {
        match commands::parse_tz(tz) {
            Ok(secs) => commands::TZ_OFFSET_SECS.store(secs, std::sync::atomic::Ordering::Relaxed),
            Err(e) => {
                eprintln!("invalid --tz value: {}", e);
                process::exit(1);
            }
        }
    }

    Some(GlobalOpts {
        as_json,
        proxy,
        endpoint,
        cmd,
        sub_args,
    })
}


pub fn run_with_profile(args: &[String], profile: CliProfile) {
    config::apply_profile(profile.clone());
    install_broken_pipe_hook();

    let Some(opts) = parse_global_args(args, &profile) else {
        return;
    };
    let bin = &profile.bin_name;
    let cmd = opts.cmd.as_str();
    let sub_args = &opts.sub_args[..];
    let as_json = opts.as_json;

    if cmd == "schema" {
        help::run_schema(sub_args, bin);
        return;
    }

    if cmd == "live" && !sub_args.iter().any(|a| a == "--direct") {
        let mut seconds: Option<f64> = None;
        let mut i = 0;
        while i < sub_args.len() {
            if sub_args[i] == "--seconds" && i + 1 < sub_args.len() {
                seconds = sub_args[i + 1].parse().ok();
                i += 2;
            } else {
                i += 1;
            }
        }
        let _ = commands::cmd_live(None, seconds, as_json);
        return;
    }

    if cmd == "feed" {
        let mut last = 0usize;
        let mut since_ts: Option<u32> = None;
        let mut i = 0;
        while i < sub_args.len() {
            if sub_args[i] == "--last" && i + 1 < sub_args.len() {
                last = sub_args[i + 1].parse().unwrap_or_else(|_| {
                    eprintln!("--last must be a number, got {}", sub_args[i + 1]);
                    process::exit(1);
                });
                i += 2;
            } else if sub_args[i] == "--since-ts" && i + 1 < sub_args.len() {
                since_ts = sub_args[i + 1].parse().ok();
                i += 2;
            } else {
                eprintln!("unknown argument: {} (feed accepts only --last/--since-ts)", sub_args[i]);
                process::exit(1);
            }
        }
        if let Err(e) = commands::cmd_feed(last, since_ts, as_json) {
            eprintln!("command failed: {}", e);
            process::exit(1);
        }
        return;
    }

    if cmd == "events" {
        let mut peer: Option<String> = None;
        let mut last = 50usize;
        let mut i = 0;
        while i < sub_args.len() {
            if sub_args[i] == "--peer" && i + 1 < sub_args.len() {
                peer = Some(sub_args[i + 1].clone());
                i += 2;
            } else if sub_args[i] == "--last" && i + 1 < sub_args.len() {
                last = sub_args[i + 1].parse().unwrap_or_else(|_| {
                    eprintln!("--last must be a number, got {}", sub_args[i + 1]);
                    process::exit(1);
                });
                i += 2;
            } else {
                eprintln!("unknown argument: {} (events accepts only --peer/--last)", sub_args[i]);
                process::exit(1);
            }
        }
        if let Err(e) = commands::cmd_events(peer.as_deref(), last, as_json) {
            eprintln!("command failed: {}", e);
            process::exit(1);
        }
        return;
    }

    if cmd == "daemon" {
        if let Some(flag) = sub_args.iter().find(|a| a.as_str() == "--autostart" || a.as_str() == "--autostart-remove") {
            let mode = if flag == "--autostart" { 1 } else { 2 };
            fastpath::handle_daemon_autostart(mode, &profile);
        }
        commands::daemon_phase_start();
        commands::daemon_phase("main: armed 180s watchdog, probing endpoints and connecting to DC");
        commands::arm_daemon_watchdog();
    }

    if fastpath::try_fastpath_via_daemon_rpc(&opts) {
        return;
    }

    let conn = match transport::PotatoConnection::new_at(
        opts.proxy.as_deref(),
        25,
        opts.endpoint.as_deref(),
    ) {
        Ok(c) => c,
        Err(e) => {
            if cmd == "daemon" {
                commands::daemon_phase(&format!("main: connect failed {}", e));
            }
            eprintln!("failed to connect to DC: {}", e);
            process::exit(1);
        }
    };

    dispatch::dispatch_command(conn, cmd, sub_args, opts.proxy.as_deref(), as_json, &profile);
}
