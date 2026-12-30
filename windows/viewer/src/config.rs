//! Where the program keeps its files, and the user's settings.
//!
//! Portable by design: everything lives in a `data` folder next to the program, so the whole
//! application can be carried on a USB stick. If that folder is not writable (for example when the
//! program sits in `C:\Program Files`), it falls back to the user's local application data.

use crate::secure;
use ptg_core::VaultKey;
use serde::{Deserialize, Serialize};
use std::{
    fs, io,
    path::{Path, PathBuf},
};

/// Where backups come from.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(tag = "kind", content = "path")]
pub enum SourceChoice {
    /// Not chosen yet.
    #[default]
    None,
    /// The user's Telegram account.
    Telegram,
    /// A folder of `.ptg` files (a copy of the backup, or an export).
    Folder(PathBuf),
}

/// Preferences that are not secret.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default)]
pub struct Settings {
    /// Chosen source.
    pub source: SourceChoice,
    /// Telegram `api_id` (the `api_hash` is stored protected, separately).
    pub api_id: Option<i32>,
    /// Chat holding the backup.
    pub chat_id: Option<i64>,
    /// Name of that chat, for display.
    pub chat_title: Option<String>,
    /// Keep the vault unlocked on this PC (key protected by Windows).
    pub remember_unlock: bool,
    /// Thumbnail edge in points.
    pub thumb_size: f32,
    /// Show the oldest first.
    pub oldest_first: bool,
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            source: SourceChoice::None,
            api_id: None,
            chat_id: None,
            chat_title: None,
            remember_unlock: false,
            thumb_size: 150.0,
            oldest_first: false,
        }
    }
}

/// The program's folder for settings, secrets and caches.
#[derive(Clone, Debug)]
pub struct DataDir {
    root: PathBuf,
}

fn writable(dir: &Path) -> bool {
    fs::create_dir_all(dir).is_ok() && {
        let probe = dir.join(".write-test");
        let ok = fs::write(&probe, b"x").is_ok();
        let _ = fs::remove_file(&probe);
        ok
    }
}

impl DataDir {
    /// Picks the data folder (see the module documentation).
    pub fn locate() -> Self {
        if let Some(custom) = std::env::var_os("CLOUDGALLERY_DATA") {
            let root = PathBuf::from(custom);
            let _ = fs::create_dir_all(&root);
            return Self { root };
        }
        if let Some(beside) = std::env::current_exe().ok().and_then(|p| p.parent().map(|d| d.join("data")))
            && writable(&beside)
        {
            return Self { root: beside };
        }
        let fallback = std::env::var_os("LOCALAPPDATA")
            .map(PathBuf::from)
            .unwrap_or_else(std::env::temp_dir)
            .join("CloudGallery");
        let _ = fs::create_dir_all(&fallback);
        Self { root: fallback }
    }

    /// Uses `root` as given (tests).
    pub fn at(root: PathBuf) -> Self {
        let _ = fs::create_dir_all(&root);
        Self { root }
    }

    /// The folder itself.
    pub fn path(&self) -> &Path {
        &self.root
    }

    /// The Telegram session file.
    pub fn session_file(&self) -> PathBuf {
        self.root.join("telegram-session.bin")
    }

    /// Per-vault cache folder.
    pub fn cache_for(&self, vault_id_hex: &str) -> PathBuf {
        self.root.join("cache").join(vault_id_hex)
    }

    /// Deletes every cache.
    pub fn clear_cache(&self) -> io::Result<()> {
        let cache = self.root.join("cache");
        if cache.exists() { fs::remove_dir_all(cache) } else { Ok(()) }
    }

    fn settings_file(&self) -> PathBuf {
        self.root.join("settings.json")
    }

    /// Loads the settings, or defaults if there are none or they are unreadable.
    pub fn load_settings(&self) -> Settings {
        fs::read(self.settings_file()).ok().and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or_default()
    }

    /// Saves the settings.
    pub fn save_settings(&self, settings: &Settings) -> io::Result<()> {
        write_atomic(&self.settings_file(), &serde_json::to_vec_pretty(settings).map_err(io::Error::other)?)
    }

    /// The saved Telegram `api_hash`.
    pub fn load_api_hash(&self) -> Option<String> {
        let sealed = fs::read(self.root.join("telegram-api-hash.bin")).ok()?;
        String::from_utf8(secure::unprotect(&sealed).ok()?).ok()
    }

    /// Saves the Telegram `api_hash` protected by Windows.
    pub fn save_api_hash(&self, api_hash: &str) -> io::Result<()> {
        write_atomic(&self.root.join("telegram-api-hash.bin"), &secure::protect(api_hash.as_bytes())?)
    }

    /// Forgets the saved Telegram credentials and session.
    pub fn forget_telegram(&self) {
        let _ = fs::remove_file(self.root.join("telegram-api-hash.bin"));
        let _ = fs::remove_file(self.session_file());
    }

    fn unlock_file(&self) -> PathBuf {
        self.root.join("remembered-vault-key.bin")
    }

    /// Saves the vault key, protected by Windows, so the next start needs no passphrase.
    pub fn remember_vault_key(&self, vault: &VaultKey) -> io::Result<()> {
        let mut plain = Vec::with_capacity(48);
        plain.extend_from_slice(vault.id());
        plain.extend_from_slice(&vault.export_master_key());
        let sealed = secure::protect(&plain);
        zeroize::Zeroize::zeroize(&mut plain);
        write_atomic(&self.unlock_file(), &sealed?)
    }

    /// The remembered vault key, if one was saved.
    pub fn remembered_vault_key(&self) -> Option<VaultKey> {
        let sealed = fs::read(self.unlock_file()).ok()?;
        let mut plain = secure::unprotect(&sealed).ok()?;
        let key = (plain.len() == 48).then(|| {
            let id: [u8; 16] = plain[..16].try_into().expect("16 bytes");
            let master: [u8; 32] = plain[16..].try_into().expect("32 bytes");
            VaultKey::new(id, master)
        });
        zeroize::Zeroize::zeroize(&mut plain);
        key
    }

    /// Forgets the remembered vault key.
    pub fn forget_vault_key(&self) {
        let _ = fs::remove_file(self.unlock_file());
    }
}

/// Writes through a temporary file so a crash never leaves half a file.
pub fn write_atomic(path: &Path, bytes: &[u8]) -> io::Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let temporary = path.with_extension("tmp");
    fs::write(&temporary, bytes)?;
    fs::rename(&temporary, path)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn scratch(name: &str) -> DataDir {
        let dir = std::env::temp_dir().join(format!("cg-config-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        DataDir::at(dir)
    }

    #[test]
    fn settings_round_trip_and_garbage_falls_back_to_defaults() {
        let data = scratch("settings");
        assert_eq!(data.load_settings().source, SourceChoice::None);
        let settings = Settings {
            source: SourceChoice::Folder(PathBuf::from("D:/backup")),
            chat_id: Some(-1001234),
            ..Settings::default()
        };
        data.save_settings(&settings).unwrap();
        assert_eq!(data.load_settings().source, SourceChoice::Folder(PathBuf::from("D:/backup")));
        assert_eq!(data.load_settings().chat_id, Some(-1001234));
        fs::write(data.path().join("settings.json"), b"{ nonsense").unwrap();
        assert_eq!(data.load_settings().source, SourceChoice::None);
        let _ = fs::remove_dir_all(data.path());
    }

    #[test]
    fn secrets_are_protected_at_rest() {
        let data = scratch("secrets");
        data.save_api_hash("0123456789abcdef0123456789abcdef").unwrap();
        let on_disk = fs::read(data.path().join("telegram-api-hash.bin")).unwrap();
        assert!(!String::from_utf8_lossy(&on_disk).contains("0123456789abcdef"));
        assert_eq!(data.load_api_hash().as_deref(), Some("0123456789abcdef0123456789abcdef"));

        let vault = VaultKey::new([3; 16], [4; 32]);
        data.remember_vault_key(&vault).unwrap();
        let back = data.remembered_vault_key().unwrap();
        assert_eq!(back.id(), vault.id());
        assert_eq!(back.export_master_key(), vault.export_master_key());
        data.forget_vault_key();
        assert!(data.remembered_vault_key().is_none());
        let _ = fs::remove_dir_all(data.path());
    }
}
