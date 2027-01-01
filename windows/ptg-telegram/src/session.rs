//! A Telegram session kept in one small file, sealed by the caller (on Windows with DPAPI).
//!
//! `grammers` ships a SQLite store, but that needs a C library; this file store has no native
//! dependencies, and only the owner of the Windows account can read it.

use grammers_session::{
    BoxFuture, Session, SessionData,
    types::{ChannelState, DcOption, PeerId, PeerInfo, UpdateState, UpdatesState},
};
use serde::{Deserialize, Serialize};
use std::{
    io,
    path::{Path, PathBuf},
    sync::{Arc, Mutex, MutexGuard},
};

/// Seals and opens the bytes of the session file.
pub trait Protector: Send + Sync + 'static {
    /// Encrypts `plain` so that only this user on this PC can read it back.
    fn protect(&self, plain: &[u8]) -> io::Result<Vec<u8>>;
    /// Reverses [`Protector::protect`].
    fn unprotect(&self, sealed: &[u8]) -> io::Result<Vec<u8>>;
    /// Protects `plain` and writes it to `path` through a temporary file, so a crash never leaves
    /// half a file.
    fn store(&self, path: &Path, plain: &[u8]) -> io::Result<()> {
        let sealed = self.protect(plain)?;
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let temporary = path.with_extension("tmp");
        std::fs::write(&temporary, sealed)?;
        std::fs::rename(&temporary, path)
    }
}

/// Stores the bytes unchanged; for tests only.
pub struct PlainProtector;

impl Protector for PlainProtector {
    fn protect(&self, plain: &[u8]) -> io::Result<Vec<u8>> {
        Ok(plain.to_vec())
    }
    fn unprotect(&self, sealed: &[u8]) -> io::Result<Vec<u8>> {
        Ok(sealed.to_vec())
    }
}

#[derive(Serialize, Deserialize)]
struct Stored {
    home_dc: i32,
    dc_options: Vec<DcOption>,
    peers: Vec<PeerInfo>,
    updates_state: UpdatesState,
}

/// Why a session operation failed.
#[derive(Debug)]
pub enum SessionError {
    /// The internal lock was poisoned by a panic.
    Poisoned,
}

impl std::fmt::Display for SessionError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("the session lock is poisoned")
    }
}

impl std::error::Error for SessionError {}

/// Session data held in memory and written through to a protected file on every change.
pub struct FileSession {
    path: PathBuf,
    protector: Arc<dyn Protector>,
    data: Mutex<SessionData>,
}

impl FileSession {
    /// Loads the session at `path`, or starts an empty one if the file is absent or unreadable
    /// (an unreadable file means the user has to sign in again, nothing worse).
    pub fn load(path: &Path, protector: Arc<dyn Protector>) -> Self {
        let mut data = SessionData::default();
        if let Some(stored) = std::fs::read(path)
            .ok()
            .and_then(|sealed| protector.unprotect(&sealed).ok())
            .and_then(|plain| serde_json::from_slice::<Stored>(&plain).ok())
        {
            data.home_dc = stored.home_dc;
            for option in stored.dc_options {
                data.dc_options.insert(option.id, option);
            }
            for peer in stored.peers {
                data.peer_infos.insert(peer.id(), peer);
            }
            data.updates_state = stored.updates_state;
        }
        Self { path: path.to_owned(), protector, data: Mutex::new(data) }
    }

    /// Forgets the account: clears memory and deletes the file.
    pub fn wipe(&self) {
        if let Ok(mut data) = self.data.lock() {
            *data = SessionData::default();
        }
        let _ = std::fs::remove_file(&self.path);
    }

    fn lock(&self) -> Result<MutexGuard<'_, SessionData>, SessionError> {
        self.data.lock().map_err(|_| SessionError::Poisoned)
    }

    fn save(&self, data: &SessionData) {
        let stored = Stored {
            home_dc: data.home_dc,
            dc_options: data.dc_options.values().cloned().collect(),
            peers: data.peer_infos.values().cloned().collect(),
            updates_state: data.updates_state.clone(),
        };
        let result = serde_json::to_vec(&stored).map_err(io::Error::other).and_then(|plain| self.protector.store(&self.path, &plain));
        if let Err(error) = result {
            log::warn!("could not save the Telegram session: {error}");
        }
    }
}

impl Session for FileSession {
    type Error = SessionError;

    fn home_dc_id(&self) -> Result<i32, SessionError> {
        Ok(self.lock()?.home_dc)
    }

    fn set_home_dc_id(&self, dc_id: i32) -> BoxFuture<'_, Result<(), SessionError>> {
        Box::pin(async move {
            let mut data = self.lock()?;
            data.home_dc = dc_id;
            self.save(&data);
            Ok(())
        })
    }

    fn dc_option(&self, dc_id: i32) -> Result<Option<DcOption>, SessionError> {
        Ok(self.lock()?.dc_options.get(&dc_id).cloned())
    }

    fn set_dc_option(&self, dc_option: &DcOption) -> BoxFuture<'_, Result<(), SessionError>> {
        let dc_option = dc_option.clone();
        Box::pin(async move {
            let mut data = self.lock()?;
            data.dc_options.insert(dc_option.id, dc_option);
            self.save(&data);
            Ok(())
        })
    }

    fn peer(&self, peer: PeerId) -> BoxFuture<'_, Result<Option<PeerInfo>, SessionError>> {
        Box::pin(async move { Ok(self.lock()?.peer_infos.get(&peer).cloned()) })
    }

    fn cache_peer(&self, peer: PeerInfo) -> BoxFuture<'_, Result<(), SessionError>> {
        self.cache_peers(vec![peer])
    }

    fn cache_peers(&self, peers: Vec<PeerInfo>) -> BoxFuture<'_, Result<(), SessionError>> {
        Box::pin(async move {
            let mut data = self.lock()?;
            let mut changed = false;
            for peer in peers {
                match data.peer_infos.entry(peer.id()) {
                    std::collections::hash_map::Entry::Occupied(mut existing) => {
                        changed |= existing.get_mut().extend_info(&peer);
                    }
                    std::collections::hash_map::Entry::Vacant(slot) => {
                        slot.insert(peer);
                        changed = true;
                    }
                }
            }
            if changed {
                self.save(&data);
            }
            Ok(())
        })
    }

    fn updates_state(&self) -> BoxFuture<'_, Result<UpdatesState, SessionError>> {
        Box::pin(async move { Ok(self.lock()?.updates_state.clone()) })
    }

    fn set_update_state(&self, update: UpdateState) -> BoxFuture<'_, Result<(), SessionError>> {
        Box::pin(async move {
            let mut data = self.lock()?;
            match update {
                UpdateState::All(state) => data.updates_state = state,
                UpdateState::Primary { pts, date, seq } => {
                    data.updates_state.pts = pts;
                    data.updates_state.date = date;
                    data.updates_state.seq = seq;
                }
                UpdateState::Secondary { qts } => data.updates_state.qts = qts,
                UpdateState::Channel { id, pts } => {
                    data.updates_state.channels.retain(|c| c.id != id);
                    data.updates_state.channels.push(ChannelState { id, pts });
                }
            }
            // Update counters change constantly and are of no use to a read-only viewer.
            Ok(())
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn dc_keys_survive_a_restart_and_garbage_means_a_fresh_login() {
        let dir = std::env::temp_dir().join(format!("ptg-session-test-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("session.bin");
        let first = FileSession::load(&path, Arc::new(PlainProtector));
        let mut option = first.dc_option(2).unwrap().unwrap();
        option.auth_key = Some([7u8; 256]);
        first.set_dc_option(&option).await.unwrap();
        first.set_home_dc_id(4).await.unwrap();

        let second = FileSession::load(&path, Arc::new(PlainProtector));
        assert_eq!(second.home_dc_id().unwrap(), 4);
        assert_eq!(second.dc_option(2).unwrap().unwrap().auth_key, Some([7u8; 256]));

        std::fs::write(&path, b"not a session").unwrap();
        let third = FileSession::load(&path, Arc::new(PlainProtector));
        assert_eq!(third.dc_option(2).unwrap().unwrap().auth_key, None);
        third.wipe();
        assert!(!path.exists());
        let _ = std::fs::remove_dir_all(&dir);
    }
}
