//! Modular CLI command implementations for TatoTalk.

mod activity;
mod common;
mod daemon;
mod dialogs;
mod download;
mod history;
mod messages;
mod msglog;
mod peers;
mod revoke;
mod rpc;
mod save;
mod upload;

#[cfg(test)]
mod tests;

pub use activity::*;
pub use common::*;
pub use daemon::*;
pub use dialogs::*;
pub use download::*;
pub use history::cmd_digest as cmd_boss;
pub use history::*;
pub use messages::*;
pub use msglog::*;
pub use peers::*;
pub use revoke::*;
pub use rpc::*;
pub use save::*;
pub use upload::*;
