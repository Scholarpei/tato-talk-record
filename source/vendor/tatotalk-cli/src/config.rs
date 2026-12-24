//! Runtime configuration and profile defaults for `tatotalk-cli`.

use std::path::PathBuf;
use std::sync::OnceLock;

/// Profile controlling paths, binary branding, and compatibility aliases.
#[derive(Clone, Debug)]
pub struct CliProfile {
    pub bin_name: String,
    pub data_dir_name: String,
    pub default_download_dir: String,
    pub default_save_dir: String,
    pub default_watch_ids: Vec<u32>,
    pub feed_filename: String,
    pub digest_state_filename: String,
    pub autostart_reg_name: String,
    pub allow_boss_alias: bool,
}

impl CliProfile {
    /// Default open-source profile for `tatotalk`.
    pub fn open_source() -> Self {
        Self {
            bin_name: "tatotalk".to_string(),
            data_dir_name: "tatotalk-cli".to_string(),
            default_download_dir: "./downloads".to_string(),
            default_save_dir: "./downloads".to_string(),
            default_watch_ids: vec![],
            feed_filename: "feed.jsonl".to_string(),
            digest_state_filename: "digest-state.json".to_string(),
            autostart_reg_name: "TatoTalkDaemon".to_string(),
            allow_boss_alias: false,
        }
    }
}

static PROFILE: OnceLock<CliProfile> = OnceLock::new();

/// Sets the active process-wide CLI profile (first caller wins).
pub fn apply_profile(p: CliProfile) {
    let _ = PROFILE.set(p);
}

/// Returns the active CLI profile, initializing with [`CliProfile::open_source`] if unset.
pub fn profile() -> &'static CliProfile {
    PROFILE.get_or_init(CliProfile::open_source)
}

/// Resolves the local state/log directory (`authkey.bin`, `msglog/`, `events.jsonl`, etc.).
///
/// Priority: `TATOTALK_HOME` -> `POTATO_CLI_HOME` -> OS user data directory.
pub fn data_dir() -> Option<PathBuf> {
    if let Ok(v) = std::env::var("TATOTALK_HOME") {
        let t = v.trim();
        if !t.is_empty() {
            return Some(PathBuf::from(t));
        }
    }
    if let Ok(v) = std::env::var("POTATO_CLI_HOME") {
        let t = v.trim();
        if !t.is_empty() {
            return Some(PathBuf::from(t));
        }
    }
    let dir_name = &profile().data_dir_name;
    #[cfg(windows)]
    {
        std::env::var_os("APPDATA").map(|d| PathBuf::from(d).join(dir_name))
    }
    #[cfg(not(windows))]
    {
        if let Some(xdg) = std::env::var_os("XDG_DATA_HOME").filter(|v| !v.is_empty()) {
            return Some(PathBuf::from(xdg).join(dir_name));
        }
        std::env::var_os("HOME")
            .filter(|v| !v.is_empty())
            .map(|h| PathBuf::from(h).join(".local").join("share").join(dir_name))
    }
}

/// Returns the default directory for `download` when `--out` is omitted or is a directory.
pub fn default_download_dir() -> String {
    if let Ok(v) = std::env::var("TATOTALK_DOWNLOAD_DIR") {
        let t = v.trim();
        if !t.is_empty() {
            return t.to_string();
        }
    }
    profile().default_download_dir.clone()
}

/// Returns the default directory for `save` when `--dir` is omitted.
pub fn default_save_dir() -> String {
    if let Ok(v) = std::env::var("TATOTALK_DOWNLOAD_DIR") {
        let t = v.trim();
        if !t.is_empty() {
            return t.to_string();
        }
    }
    profile().default_save_dir.clone()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn open_source_profile_has_neutral_defaults() {
        let p = CliProfile::open_source();
        assert_eq!(p.bin_name, "tatotalk");
        assert_eq!(p.data_dir_name, "tatotalk-cli");
        assert!(p.default_watch_ids.is_empty());
        assert!(!p.allow_boss_alias);
    }
}
