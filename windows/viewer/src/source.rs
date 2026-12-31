//! Where the `.ptg` files are: a folder on disk, or the user's Telegram chat.

use crate::error::{AppError, Res};
use ptg_core::{
    catalog::CatalogPart,
    container::required_prefix_length,
    naming::{self, Parsed},
    object::{FileSource, ReadAt},
};
use ptg_telegram::{RemoteFile, SavedFile, ScanProgress, TelegramClient};
use serde::{Deserialize, Serialize};
use std::{
    io,
    path::{Path, PathBuf},
    sync::{Arc, OnceLock},
    time::UNIX_EPOCH,
};
use tokio::runtime::Handle;

/// One backup file, wherever it lives.
#[derive(Clone, Debug)]
pub struct FileEntry {
    /// File name (carries object id, part index or catalog sequence).
    pub name: String,
    /// What the name says it is.
    pub parsed: Parsed,
    /// Size in bytes.
    pub size: u64,
    /// Upload or modification time, seconds since the epoch.
    pub date: i64,
    origin: Origin,
    /// Bytes from the start of the file that were already read (a whole catalog, or the header of an
    /// upload newer than it). Shared between clones, so whoever reads them keeps them for all.
    kept: Arc<OnceLock<Vec<u8>>>,
}

/// A [`FileEntry`] as it can be written to disk (see `saved`).
#[derive(Clone, Debug, Serialize, Deserialize)]
pub enum SavedEntry {
    /// A file in a folder.
    Path {
        /// File name.
        name: String,
        /// Size in bytes.
        size: u64,
        /// Modification time, seconds since the epoch.
        date: i64,
        /// Where it is.
        path: PathBuf,
    },
    /// A file in Telegram.
    Telegram(SavedFile),
}

#[derive(Clone, Debug)]
enum Origin {
    Path(PathBuf),
    Remote(Box<RemoteFile>),
}

impl FileEntry {
    /// The Telegram message that holds this file, if it came from Telegram.
    pub fn message_id(&self) -> Option<i32> {
        match &self.origin {
            Origin::Remote(file) => Some(file.message_id),
            Origin::Path(_) => None,
        }
    }

    fn from_remote(file: RemoteFile) -> Self {
        Self {
            name: file.name.clone(),
            parsed: file.parsed.clone(),
            size: file.size,
            date: file.date,
            origin: Origin::Remote(Box::new(file)),
            kept: Arc::default(),
        }
    }

    /// The bytes kept from the start of the file, if any were.
    pub fn kept(&self) -> Option<&[u8]> {
        self.kept.get().map(Vec::as_slice)
    }

    /// Keeps `bytes`, read from the start of this file, so they need not be read again. The first
    /// call wins: files in a backup never change once written.
    pub fn keep(&self, bytes: Vec<u8>) {
        let _ = self.kept.set(bytes);
    }

    /// Lets go of the kept bytes (of this entry only, not of clones made earlier).
    pub fn drop_kept(&mut self) {
        self.kept = Arc::default();
    }

    /// This entry as a record that can be stored (without the kept bytes).
    pub fn to_saved(&self) -> SavedEntry {
        match &self.origin {
            Origin::Path(path) => SavedEntry::Path { name: self.name.clone(), size: self.size, date: self.date, path: path.clone() },
            Origin::Remote(file) => SavedEntry::Telegram(file.to_saved()),
        }
    }

    /// The entry a record describes; `None` if the record is damaged.
    pub fn from_saved(saved: SavedEntry) -> Option<Self> {
        match saved {
            SavedEntry::Path { name, size, date, path } => {
                let parsed = naming::parse(&name)?;
                Some(Self { name, parsed, size, date, origin: Origin::Path(path), kept: Arc::default() })
            }
            SavedEntry::Telegram(file) => RemoteFile::from_saved(&file).map(Self::from_remote),
        }
    }
}

/// A file whose first bytes are already in memory: only reads beyond them go to the file.
struct Kept {
    head: Arc<OnceLock<Vec<u8>>>,
    rest: Arc<dyn ReadAt>,
}

impl ReadAt for Kept {
    fn len(&self) -> u64 {
        self.rest.len()
    }

    fn read_exact_at(&self, offset: u64, buf: &mut [u8]) -> io::Result<()> {
        let head = self.head.get().map(Vec::as_slice).unwrap_or_default();
        let wanted = usize::try_from(offset).ok().and_then(|start| head.get(start..start.checked_add(buf.len())?));
        match wanted {
            Some(bytes) => {
                buf.copy_from_slice(bytes);
                Ok(())
            }
            None => self.rest.read_exact_at(offset, buf),
        }
    }
}

/// A catalog or header that is wholly in memory, for when the file itself is not there to open.
struct Memory {
    head: Arc<OnceLock<Vec<u8>>>,
    size: u64,
}

impl ReadAt for Memory {
    fn len(&self) -> u64 {
        self.size
    }

    fn read_exact_at(&self, offset: u64, buf: &mut [u8]) -> io::Result<()> {
        let head = self.head.get().map(Vec::as_slice).unwrap_or_default();
        let wanted = usize::try_from(offset).ok().and_then(|start| head.get(start..start.checked_add(buf.len())?));
        let bytes = wanted.ok_or_else(|| io::Error::new(io::ErrorKind::UnexpectedEof, "beyond the kept bytes"))?;
        buf.copy_from_slice(bytes);
        Ok(())
    }
}

/// What a reader will be used for, which decides how much to fetch per request.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Purpose {
    /// Only the first few tens of kilobytes (header, metadata, thumbnail).
    Header,
    /// Large sequential or random reads (pictures, video).
    Stream,
}

/// The place backups are read from.
#[derive(Clone)]
pub enum Source {
    /// A folder (searched recursively a few levels deep).
    Folder(PathBuf),
    /// A chat in the user's Telegram account.
    Telegram {
        /// The connection.
        client: Arc<TelegramClient>,
        /// The chat that holds the backup.
        chat: i64,
    },
}

const MAX_DEPTH: usize = 4;
const MAX_FILES: usize = 500_000;

fn walk(dir: &Path, depth: usize, out: &mut Vec<FileEntry>) {
    let Ok(entries) = std::fs::read_dir(dir) else { return };
    for entry in entries.flatten() {
        if out.len() >= MAX_FILES {
            return;
        }
        let Ok(kind) = entry.file_type() else { continue };
        if kind.is_dir() {
            if depth < MAX_DEPTH {
                walk(&entry.path(), depth + 1, out);
            }
            continue;
        }
        let name = entry.file_name().to_string_lossy().into_owned();
        let Some(parsed) = naming::parse(&name) else { continue };
        let Ok(meta) = entry.metadata() else { continue };
        let date = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
            .map_or(0, |d| d.as_secs() as i64);
        out.push(FileEntry { name, parsed, size: meta.len(), date, origin: Origin::Path(entry.path()), kept: Arc::default() });
    }
}

impl Source {
    /// Lists backup files. For Telegram, `deep == false` reads only back to the third newest
    /// catalog (the cheap, normal case); `deep == true` reads the entire chat.
    pub async fn scan(&self, deep: bool, progress: impl FnMut(ScanProgress) + Send) -> Res<Vec<FileEntry>> {
        match self {
            Self::Folder(dir) => {
                let dir = dir.clone();
                let mut out = Vec::new();
                let out = tokio::task::spawn_blocking(move || {
                    walk(&dir, 0, &mut out);
                    out
                })
                .await
                .map_err(|e| AppError::msg(e.to_string()))?;
                Ok(out)
            }
            Self::Telegram { client, chat } => {
                let files = client.scan(*chat, if deep { None } else { Some(3) }, progress).await?;
                Ok(files.into_iter().map(FileEntry::from_remote).collect())
            }
        }
    }

    /// Lists files that appeared since `known` was read (a cheap look, safe to repeat every few
    /// seconds): for Telegram only messages newer than the newest known one, for a folder a fresh
    /// walk. Files already in `known` are not returned.
    pub async fn scan_new(&self, known: &[FileEntry]) -> Res<Vec<FileEntry>> {
        let have: std::collections::HashSet<&str> = known.iter().map(|e| e.name.as_str()).collect();
        let found = match self {
            Self::Folder(dir) => {
                let dir = dir.clone();
                tokio::task::spawn_blocking(move || {
                    let mut out = Vec::new();
                    walk(&dir, 0, &mut out);
                    out
                })
                .await
                .map_err(|e| AppError::msg(e.to_string()))?
            }
            Self::Telegram { client, chat } => {
                let after = known.iter().filter_map(FileEntry::message_id).max().unwrap_or(0);
                client.scan_since(*chat, after).await?.into_iter().map(FileEntry::from_remote).collect()
            }
        };
        Ok(found.into_iter().filter(|e| !have.contains(e.name.as_str())).collect())
    }

    /// Finds the files for catalog entries that a quick scan did not reach (Telegram only).
    ///
    /// `progress(done, total)` counts parts and is called as the lookups finish.
    pub async fn fetch_listed(&self, parts: &[&CatalogPart], mut progress: impl FnMut(usize, usize)) -> Res<Vec<FileEntry>> {
        match self {
            Self::Folder(_) => Ok(Vec::new()),
            Self::Telegram { client, chat } => {
                let ids: Vec<i64> = parts.iter().map(|p| p.message_id).collect();
                let files = client
                    .fetch_files(*chat, &ids, |done, total| {
                        // The lookups are by message; report them as parts so the count matches the label.
                        let scaled = (parts.len() * done).checked_div(total).unwrap_or(parts.len());
                        progress(scaled, parts.len());
                    })
                    .await?;
                Ok(files.into_iter().map(FileEntry::from_remote).collect())
            }
        }
    }

    /// Opens `entry` for random-access reading.
    ///
    /// The returned reader may block the calling thread (Telegram); call it from a blocking task,
    /// never from the UI thread or an async worker.
    pub fn open(&self, entry: &FileEntry, purpose: Purpose, handle: &Handle) -> Res<Arc<dyn ReadAt>> {
        let Some(head) = entry.kept() else { return self.open_file(entry, purpose, handle) };
        // A folder file that has gone can still be served from what was kept of it.
        if matches!(&entry.origin, Origin::Path(path) if !path.is_file()) || head.len() as u64 >= entry.size {
            return Ok(Arc::new(Memory { head: Arc::clone(&entry.kept), size: entry.size }));
        }
        let rest = self.open_file(entry, purpose, handle)?;
        Ok(Arc::new(Kept { head: Arc::clone(&entry.kept), rest }))
    }

    fn open_file(&self, entry: &FileEntry, purpose: Purpose, handle: &Handle) -> Res<Arc<dyn ReadAt>> {
        match (&entry.origin, self) {
            (Origin::Path(path), _) => Ok(Arc::new(FileSource::open(path)?)),
            (Origin::Remote(file), Self::Telegram { client, .. }) => {
                let block = match purpose {
                    Purpose::Header => 64 * 1024,
                    Purpose::Stream => ptg_telegram::MAX_BLOCK,
                };
                Ok(Arc::new(client.open(file, block, handle.clone())))
            }
            (Origin::Remote(_), Self::Folder(_)) => Err(AppError::msg("a Telegram file cannot be read from a folder")),
        }
    }
}

/// Reads exactly the header and encrypted metadata from the start of a container.
pub fn read_prefix(file: &dyn ReadAt) -> Res<Vec<u8>> {
    let size = file.len();
    let first_len = size.min(64) as usize;
    let mut head = vec![0u8; first_len];
    file.read_exact_at(0, &mut head)?;
    // The length fields sit in the first bytes and the rest follows; ask again with the real size.
    let mut needed = required_prefix_length(&head)?;
    if needed.is_none() {
        let more = size.min(8 * 1024 + 64) as usize;
        head = vec![0u8; more];
        file.read_exact_at(0, &mut head)?;
        needed = required_prefix_length(&head)?;
    }
    let total = needed.ok_or(ptg_core::PtgError::Corrupted)?;
    if total as u64 > size {
        return Err(ptg_core::PtgError::MissingChunk.into());
    }
    let mut prefix = vec![0u8; total];
    file.read_exact_at(0, &mut prefix)?;
    Ok(prefix)
}

/// Reads a whole (small) file, such as a catalog.
pub fn read_all(file: &dyn ReadAt) -> Res<Vec<u8>> {
    let size = usize::try_from(file.len()).map_err(|_| AppError::msg("file too large"))?;
    let mut bytes = vec![0u8; size];
    file.read_exact_at(0, &mut bytes)?;
    Ok(bytes)
}
