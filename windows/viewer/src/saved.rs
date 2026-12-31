//! The list of the backup's files, kept on this PC so that the next start can show the gallery at once.
//!
//! Finding a large backup's files in Telegram takes many requests; this remembers the answer, with
//! the catalog (still encrypted, as it is in Telegram) and the headers of newer uploads. The whole
//! file is protected for the Windows user, like the sign-in.

use crate::{
    config::{DataDir, write_atomic},
    secure,
    source::{FileEntry, SavedEntry},
};
use serde::{Deserialize, Serialize};
use std::{
    fs, io,
    path::PathBuf,
    sync::{
        Mutex, PoisonError,
        atomic::{AtomicU64, Ordering},
    },
};

const MAGIC: &[u8] = b"CGLIST1\n";

#[derive(Serialize, Deserialize)]
struct Index {
    chat: i64,
    files: Vec<Record>,
}

#[derive(Serialize, Deserialize)]
struct Record {
    entry: SavedEntry,
    /// Length of the kept bytes that follow the index for this file.
    kept: Option<u64>,
}

fn path(data: &DataDir) -> PathBuf {
    data.path().join("file-list.bin")
}

fn encode(chat: i64, files: &[FileEntry]) -> io::Result<Vec<u8>> {
    let records = files.iter().map(|f| Record { entry: f.to_saved(), kept: f.kept().map(|k| k.len() as u64) }).collect();
    let index = serde_json::to_vec(&Index { chat, files: records }).map_err(io::Error::other)?;
    let mut out = MAGIC.to_vec();
    out.extend_from_slice(&(index.len() as u64).to_le_bytes());
    out.extend_from_slice(&index);
    for kept in files.iter().filter_map(FileEntry::kept) {
        out.extend_from_slice(kept);
    }
    Ok(out)
}

fn decode(bytes: &[u8], chat: i64) -> Option<Vec<FileEntry>> {
    let rest = bytes.strip_prefix(MAGIC)?;
    let (length, rest) = rest.split_first_chunk::<8>()?;
    let length = usize::try_from(u64::from_le_bytes(*length)).ok()?;
    let index: Index = serde_json::from_slice(rest.get(..length)?).ok()?;
    if index.chat != chat {
        return None;
    }
    let mut blobs = rest.get(length..)?;
    index
        .files
        .into_iter()
        .map(|record| {
            let file = FileEntry::from_saved(record.entry)?;
            if let Some(kept) = record.kept {
                let (head, after) = blobs.split_at_checked(usize::try_from(kept).ok()?)?;
                file.keep(head.to_vec());
                blobs = after;
            }
            Some(file)
        })
        .collect()
}

/// The saved list for `chat`, if there is one that can be read.
pub fn load(data: &DataDir, chat: i64) -> Option<Vec<FileEntry>> {
    let sealed = fs::read(path(data)).ok()?;
    decode(&secure::unprotect(&sealed).ok()?, chat)
}

/// Keeps writes of the list in order when they run on background threads.
#[derive(Default)]
pub struct Saver {
    issued: AtomicU64,
    written: Mutex<u64>,
}

impl Saver {
    /// Call on the thread that decides what to save, and pass the number to [`Saver::save`].
    pub fn ticket(&self) -> u64 {
        self.issued.fetch_add(1, Ordering::SeqCst) + 1
    }

    /// Writes the list unless a newer one was already written (or the list was forgotten since).
    pub fn save(&self, ticket: u64, data: &DataDir, chat: i64, files: &[FileEntry]) -> io::Result<()> {
        let mut written = self.written.lock().unwrap_or_else(PoisonError::into_inner);
        if ticket <= *written {
            return Ok(());
        }
        write_atomic(&path(data), &secure::protect(&encode(chat, files)?)?)?;
        *written = ticket;
        Ok(())
    }

    /// Deletes the list, and stops writes that are still on their way from bringing it back.
    pub fn forget(&self, data: &DataDir) {
        let ticket = self.ticket();
        let mut written = self.written.lock().unwrap_or_else(PoisonError::into_inner);
        *written = ticket;
        let _ = fs::remove_file(path(data));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn entry(name: &str, kept: Option<&[u8]>) -> FileEntry {
        let saved = SavedEntry::Path { name: name.into(), size: 100, date: 5, path: PathBuf::from("Z:/gone").join(name) };
        let file = FileEntry::from_saved(saved).unwrap();
        if let Some(bytes) = kept {
            file.keep(bytes.to_vec());
        }
        file
    }

    #[test]
    fn the_list_comes_back_with_its_bytes_only_for_the_same_chat_and_can_be_forgotten() {
        let data = DataDir::at(std::env::temp_dir().join(format!("cg-saved-{}", std::process::id())));
        let part = |n: u8| format!("ptg_{}_0_{}.ptg", format!("{n:02x}").repeat(16), "0".repeat(16));
        let files = vec![entry(&part(1), Some(b"catalog bytes")), entry(&part(2), None), entry(&part(3), Some(b"a header"))];
        let saver = Saver::default();
        assert!(load(&data, -100).is_none());
        saver.save(saver.ticket(), &data, -100, &files).unwrap();

        let back = load(&data, -100).unwrap();
        assert_eq!(back.iter().map(|f| f.name.clone()).collect::<Vec<_>>(), files.iter().map(|f| f.name.clone()).collect::<Vec<_>>());
        assert_eq!(back.iter().map(FileEntry::kept).collect::<Vec<_>>(), [Some(&b"catalog bytes"[..]), None, Some(&b"a header"[..])]);
        assert!(load(&data, -200).is_none(), "another chat's list is not used");

        // A write that was decided before the list was forgotten must not bring it back.
        let stale = saver.ticket();
        saver.forget(&data);
        saver.save(stale, &data, -100, &files).unwrap();
        assert!(load(&data, -100).is_none());

        fs::write(path(&data), b"nonsense").unwrap();
        assert!(load(&data, -100).is_none());
        let _ = fs::remove_dir_all(data.path());
    }
}
