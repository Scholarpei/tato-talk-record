use std::env;
use std::path::Path;

fn main() {
    let args: Vec<String> = env::args().collect();
    let output = match args.get(1).map(String::as_str) {
        Some("handshake") if args.len() >= 4 => {
            tatorecord_source::establish_session(Path::new(&args[2]), &args[3])
        }
        Some("send") if args.len() >= 5 => {
            tatorecord_source::send_email_code(Path::new(&args[2]), &args[3], &args[4])
        }
        Some("verify") if args.len() >= 3 => tatorecord_source::sign_in_with_email_code(&args[2]),
        _ => r#"{"ok":false,"status":"error","code":"USAGE"}"#.into(),
    };
    println!("{output}");
}
