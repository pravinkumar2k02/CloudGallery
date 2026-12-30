//! Thumbnails kept on disk so the gallery fills instantly on the next start.
//!
//! Every file is sealed with a key derived from the vault key, so the cache reveals nothing
//! without the passphrase (or recovery key).

use crate::config::{DataDir, write_atomic};
use ptg_core::{VaultKey, crypto::Gcm, hex::to_hex};
use std::{fs, path::PathBuf};

/// Encrypted thumbnail store for one vault.
pub struct ThumbCache {
    dir: PathBuf,
    gcm: Gcm,
}

impl ThumbCache {
    /// Opens (creating if needed) the cache for `vault`.
    pub fn new(data: &DataDir, vault: &VaultKey) -> Option<Self> {
        let dir = data.cache_for(&to_hex(vault.id())).join("thumbs");
        fs::create_dir_all(&dir).ok()?;
        let key = vault.derive_local_key("thumbnail-cache/v1");
        Some(Self { dir, gcm: Gcm::new(&*key).ok()? })
    }

    fn path(&self, id: &str) -> Option<PathBuf> {
        // Object ids are 32 hex digits; refuse anything else so a name can never leave the folder.
        (id.len() == 32 && id.bytes().all(|b| b.is_ascii_hexdigit())).then(|| self.dir.join(format!("{id}.t")))
    }

    /// The cached JPEG for `id`, if present and intact.
    pub fn get(&self, id: &str) -> Option<Vec<u8>> {
        let sealed = fs::read(self.path(id)?).ok()?;
        self.gcm.open_sealed(&sealed, id.as_bytes()).ok()
    }

    /// Stores the JPEG for `id`. Failures are ignored: the cache is an optimisation.
    pub fn put(&self, id: &str, jpeg: &[u8]) {
        if let (Some(path), Ok(sealed)) = (self.path(id), self.gcm.seal(jpeg, id.as_bytes())) {
            let _ = write_atomic(&path, &sealed);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_isolation_and_tamper_detection() {
        let root = std::env::temp_dir().join(format!("cg-thumbs-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let data = DataDir::at(root.clone());
        let vault = VaultKey::new([1; 16], [2; 32]);
        let cache = ThumbCache::new(&data, &vault).unwrap();
        let id = "ab".repeat(16);
        assert!(cache.get(&id).is_none());
        cache.put(&id, b"jpeg bytes");
        assert_eq!(cache.get(&id).unwrap(), b"jpeg bytes");

        // Another vault's key cannot read it, even from the same folder.
        let other = ThumbCache { dir: cache.dir.clone(), gcm: Gcm::new(&[9u8; 32]).unwrap() };
        assert!(other.get(&id).is_none());
        // A file copied under another object's name is rejected (bound to the id).
        let other_id = "cd".repeat(16);
        fs::copy(cache.path(&id).unwrap(), cache.path(&other_id).unwrap()).unwrap();
        assert!(cache.get(&other_id).is_none());
        // Path tricks are refused.
        assert!(cache.get("../../settings").is_none());
        let _ = fs::remove_dir_all(root);
    }
}
