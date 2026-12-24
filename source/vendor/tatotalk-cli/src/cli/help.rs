use crate::config::CliProfile;
use crate::schema;

pub fn print_help(profile: &CliProfile) {
    let bin = &profile.bin_name;
    println!("TatoTalk CLI (native Rust protocol client, no GUI dependency)\n");
    println!("Usage:");
    println!("  {} [global options] <command> [args...]\n", bin);
    println!("Global options:");
    println!("  --json                machine-readable JSON output");
    println!("  --proxy <host:port>   SOCKS5 proxy (or none to force a direct connection)");
    println!("  --dc <host:port>      DC endpoint (needed when fetching files across DCs)");
    println!("  --tz <±HH:MM>         display timezone, default +08:00 (e.g. --tz +00:00 / --tz -05:00)");
    println!("  --help, -h            print this help\n");
    println!("Commands:");
    println!("  status                connection and account status (pts/qts/salt/dc/self)");
    println!("  resolve <name>        resolve a peer by display name or username (e.g. 'Demo Group')");
    println!("  dialogs               list dialogs, including group and user names (--limit N)");
    println!("  groups                count and list joined groups and channels");
    println!("  chatinfo --peer <chat> chat details (name/member count/last active/about)");
    println!("  members --peer <group>   group member list [--limit N]");
    println!("  pinned                pinned dialog list");
    println!("  unread                unread summary (by dialog)");
    println!("  mentions --peer <group>  unread messages that mention me [--limit N]");
    println!("  read --peer <chat>    mark as read [--max-id N] (omit max-id to mark all read)");
    println!("  readall               mark all unread dialogs read (including @mentions)");
    println!("  history               read message history (--peer <name/ID> --limit N [--offset-id <real_id>] [--from <user_id>]");
    println!("                        [--since \"YYYY-MM-DD[ HH:MM]\"] [--until same] [--days N])");
    println!("  digest                pull recent messages across dialogs (--from <user_id> --days N --per-chat N --chats N --chat <name/ID>)");
    println!("  get --peer <chat> --id <real_id>    fetch one message (with sender name)");
    println!("  export --peer <chat> --out <file>   page through and export full history to a file");
    println!("                        [--format txt|md|json|jsonl] [--max N] [--days N] [--since date] [--until date] [--from user_id]");
    println!("  search                search messages by keyword (--query <keyword> [--peer <name/ID>]); omit --peer for a global search");
    println!("  send                  send a text message (--peer <name/ID> --text <text> | --text-file <path> | --stdin) [--reply-to <real_id>]");
    println!("  edit                  edit an existing message (--peer <name/ID> --id <ID> --text <new text>)");
    println!("  delete                revoke or delete messages (--peer <name/ID> --id <ID>[,<ID2>...]), batch supported");
    println!("  forward               forward messages to another dialog (--peer <source> --id <ID>[,<ID2>...] --to <target>)");
    println!("  pin                   pin or unpin a group message (--peer <group> --id <real_id> [--unpin] [--silent])");
    println!("  set-photo             set a channel or group photo (--peer <channel> --file <image path>)");
    println!("  send-photo            upload and send a local image (--peer <name/ID> --file <path> [--caption <caption>])");
    println!("  send-media            upload and send any local file (same as send-photo; generic file command)");
    println!("  download              download a photo or file from a message (--peer <name/ID> --id <real_id> [--out <path>])");
    println!("  save                  save media in bulk by date (--peer <name/ID> [--id N ...] [--limit N] [--since date] [--dated] [--dir path])");
    println!("  draft                 show draft status; with --text, copy it to the system clipboard");
    println!("  watch                 poll for new messages (--peer <name/ID> [--from <user_id>] --interval S --timeout S | --all [--log])");
    println!("  daemon                background collector: log messages locally (anti-revoke baseline) + local RPC reuse");
    println!("                        [--interval N] [--sweep N] [--watch-ids id1,id2] [--autostart|--autostart-remove]");
    println!("  feed                  show the live message stream collected by the daemon [--last N] [--since-ts N]");
    println!("  revoke                anti-revoke/edit diff: local log vs server (--peer <chat> | --all) [--limit N]");
    println!("  events                show revoke/edit events found by the daemon sweep [--peer chat] [--last N]");
    println!("  live                  watch the peer's live typing/upload status [--seconds S] [--direct]");
    println!("  typing                broadcast local typing/upload status (--peer <name/ID> [--upload])");
    println!("  diff                  incremental state (updates.getDifference) [--seconds S] [--pts N]");
    println!("  rpc                   call any reverse-engineered method (<METHOD> [--peer <name/ID>] [--arg k=v]...)");
    println!("  schema [keyword]       search or list all 1280 reverse-engineered constructor definitions");
}


pub(super) fn run_schema(sub_args: &[String], bin: &str) {
    let total = schema::RPC_METHODS.len();
    let kw = sub_args.first().map(|s| s.to_lowercase()).unwrap_or_default();
    if kw.is_empty() {
        println!("TatoTalk RPC schema contains {} reverse-engineered method constructors", total);
        for m in schema::RPC_METHODS.iter().take(20) {
            println!("  0x{:08X}  {}", m.ctor, m.name);
        }
        println!("  ... {} more methods omitted (search by name with {} schema <keyword>)", total.saturating_sub(20), bin);
    } else {
        let matches: Vec<_> = schema::RPC_METHODS
            .iter()
            .filter(|m| m.name.to_lowercase().contains(&kw))
            .collect();
        println!("schema matches for '{}': {} methods ({} total):", kw, matches.len(), total);
        for m in matches.iter().take(60) {
            println!("  0x{:08X}  {}", m.ctor, m.name);
        }
        if matches.len() > 60 {
            println!("  ... {} more", matches.len() - 60);
        }
    }
}
