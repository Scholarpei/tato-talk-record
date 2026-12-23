mod api;
mod backup;
mod github;
mod store;
#[cfg(test)]
mod tests;

use clap::{Parser, Subcommand};
use std::{net::SocketAddr, path::PathBuf};

#[derive(Parser)]
struct Cli {
    #[arg(long, env = "TATO_DATA", default_value = "data")]
    data: PathBuf,
    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand)]
enum Command {
    Serve {
        #[arg(long, env = "TATO_LISTEN", default_value = "127.0.0.1:8732")]
        bind: SocketAddr,
    },
    Pair {
        #[arg(long)]
        admin: bool,
    },
    Backup {
        #[arg(long)]
        full: bool,
    },
    Restore {
        #[arg(long)]
        snapshot: PathBuf,
        #[arg(long)]
        identity: PathBuf,
    },
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args = Cli::parse();
    if let Command::Restore { snapshot, identity } = &args.command {
        return backup::restore(&args.data, snapshot, identity);
    }
    let store = store::Store::open(&args.data)?;
    match args.command {
        Command::Serve { bind } => {
            let listener = tokio::net::TcpListener::bind(bind).await?;
            println!("Listening on {}", listener.local_addr()?);
            backup::schedule(store.clone());
            axum::serve(listener, api::router(store)).await?;
        }
        Command::Pair { admin } => println!("{}", store.pair_code(admin)?),
        Command::Backup { full } => {
            tokio::task::spawn_blocking(move || backup::run(&store, full)).await??;
        }
        Command::Restore { .. } => unreachable!(),
    }
    Ok(())
}
