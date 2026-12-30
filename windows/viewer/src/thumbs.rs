//! Thumbnails kept on disk so the gallery fills instantly on the next start.
//!
//! Every file is sealed with a key derived from the vault key, so the cache reveals nothing
//! without the passphrase (or recovery key).

use crate::config::{DataDir, write_atomic};
use ptg_core::{VaultKey, crypto::Gcm, hex::to_hex};
use std::{fs, path::PathBuf};

/// Thumbnail loads that may run at once when the backup is in Telegram.
///
/// Each is one short request, so what limits speed is the round trip, not the bandwidth: the more
/// run side by side, the faster a screenful fills.
pub const SLOTS_TELEGRAM: usize = 16;
/// Thumbnail loads that may run at once when the backup is in a folder.
pub const SLOTS_FOLDER: usize = 8;

/// How many slots read-ahead may fill; the rest stay free for what scrolls into view.
pub fn ahead_slots(slots: usize) -> usize {
    slots - slots / 4
}

/// Which pictures to start loading now.
///
/// The ones on screen come first, up to `slots` in all. Pictures just beyond the screen (`ahead`) only
/// use slots the screen does not need, and never the last quarter, so scrolling does not queue behind them.
pub fn plan_loads<'a, T>(visible: &'a [T], ahead: &'a [T], in_flight: usize, slots: usize, needed: impl Fn(&T) -> bool) -> Vec<&'a T> {
    let mut plan: Vec<&T> = Vec::new();
    let room = |taken: usize, limit: usize| in_flight + taken < limit;
    for item in visible {
        if !room(plan.len(), slots) {
            return plan;
        }
        if needed(item) {
            plan.push(item);
        }
    }
    for item in ahead {
        if !room(plan.len(), ahead_slots(slots)) {
            break;
        }
        if needed(item) {
            plan.push(item);
        }
    }
    plan
}

/// The pictures worth fetching before they are seen: what lies after the drawn range `first..=last`
/// (twice the screen), then what lies before it (one screen), nearest first.
pub fn read_ahead<T>(all: &[T], first: usize, last: usize) -> Vec<&T> {
    if all.is_empty() || first > last {
        return Vec::new();
    }
    let screen = (last - first + 1).min(150);
    let last = last.min(all.len() - 1);
    let below = all.iter().skip(last + 1).take(screen * 2);
    let above = all[..first.min(all.len())].iter().rev().take(screen);
    below.chain(above).collect()
}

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
    fn the_screen_is_loaded_first_and_read_ahead_leaves_slots_free() {
        let visible: Vec<u32> = (0..3).collect();
        let ahead: Vec<u32> = (100..140).collect();
        let plan = plan_loads(&visible, &ahead, 0, SLOTS_TELEGRAM, |_| true);
        // 3 on screen, then read-ahead up to 12 of the 16 slots: 4 stay free for scrolling.
        assert_eq!(plan.len(), ahead_slots(SLOTS_TELEGRAM));
        assert_eq!(plan.iter().take(3).copied().copied().collect::<Vec<_>>(), visible);
        assert_eq!(*plan[3], 100);
        // Loads already running count against the slots: the screen still gets its 3, read-ahead nothing.
        assert_eq!(plan_loads(&visible, &ahead, 10, SLOTS_TELEGRAM, |_| true).len(), 3);
        assert_eq!(plan_loads(&visible, &ahead, 14, SLOTS_TELEGRAM, |_| true).len(), 2);
        // A full screen may use every slot, read-ahead gets none.
        let screen: Vec<u32> = (0..60).collect();
        assert_eq!(plan_loads(&screen, &ahead, 2, SLOTS_TELEGRAM, |_| true).len(), SLOTS_TELEGRAM - 2);
        // Pictures that are loaded or loading are not asked for again.
        assert_eq!(plan_loads(&visible, &ahead, 0, SLOTS_TELEGRAM, |n| n % 2 == 0).len(), ahead_slots(SLOTS_TELEGRAM));
        assert!(plan_loads(&visible, &ahead, SLOTS_TELEGRAM, SLOTS_TELEGRAM, |_| true).is_empty());
    }

    #[test]
    fn read_ahead_covers_the_next_screens_then_the_previous_one() {
        let all: Vec<u32> = (0..1000).collect();
        let picked: Vec<u32> = read_ahead(&all, 100, 139).into_iter().copied().collect();
        // 40 on screen: 80 below (140..220), then 40 above, nearest first (99 down to 60).
        assert_eq!(picked.len(), 120);
        assert_eq!(picked[0], 140);
        assert_eq!(picked[79], 219);
        assert_eq!(picked[80], 99);
        assert_eq!(picked[119], 60);
        // At the ends there is simply less to fetch, and nothing breaks.
        assert_eq!(read_ahead(&all, 0, 39).len(), 80);
        assert_eq!(read_ahead(&all, 960, 999).len(), 40);
        assert!(read_ahead::<u32>(&[], 0, 0).is_empty());
        assert!(read_ahead(&all, 5, 2).is_empty());
    }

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
