use std::env;
use tatotalk_cli::cli::run_with_profile;
use tatotalk_cli::config::CliProfile;

fn main() {
    let args: Vec<String> = env::args().collect();
    run_with_profile(&args, CliProfile::open_source());
}
