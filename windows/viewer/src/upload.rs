//! Adding photos and videos from this PC to the backup.
//!
//! Each file becomes one object in the phone's own format: it is read twice (once to learn its
//! size and hash, once to encrypt it) and written as one or more encrypted parts, which are then
//! sent to the chat (or put in the folder) one at a time. Nothing but the encrypted parts leaves
//! this PC, and the file's name, dates and thumbnail travel only inside them, encrypted.
//!
//! The parts carry the same names and caption the phone uses, so this program finds them again
//! by their headers, and the phone finds them in its recovery scan. If any part of an object fails,
//! the parts of it that were already sent are taken back, so the chat never keeps half an object.

use crate::{
    error::{AppError, Res},
    exif, images,
    util::local_wall_clock_to_utc_ms,
    video::{self, LocalFile},
};
use ptg_core::{
    MediaKind, PtgError, VaultKey,
    catalog::MediaMetadata,
    hex::to_hex,
    naming,
    vault::KeySlot,
    writer::{DEFAULT_CHUNK_BYTES, ObjectPlan, PREFERRED_PART_BYTES, fingerprint, new_attempt_id, plan_part_size, write_part},
};
use ptg_telegram::TelegramClient;
use std::{
    collections::HashSet,
    fs::File,
    io::{BufReader, BufWriter, Read, Seek, SeekFrom, Write},
    path::{Path, PathBuf},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::{SystemTime, UNIX_EPOCH},
};
use tokio::runtime::Handle;

/// Pictures bigger than this are uploaded without a stored preview (decoding them would take too much memory).
const MAX_PICTURE_FOR_PREVIEW: u64 = 120 * 1024 * 1024;

const PHOTOS: &[(&str, &str)] = &[
    ("jpg", "image/jpeg"),
    ("jpeg", "image/jpeg"),
    ("jpe", "image/jpeg"),
    ("png", "image/png"),
    ("gif", "image/gif"),
    ("webp", "image/webp"),
    ("bmp", "image/bmp"),
    ("heic", "image/heic"),
    ("heif", "image/heif"),
    ("avif", "image/avif"),
    ("tif", "image/tiff"),
    ("tiff", "image/tiff"),
    ("dng", "image/x-adobe-dng"),
];

const VIDEOS: &[(&str, &str)] = &[
    ("mp4", "video/mp4"),
    ("m4v", "video/x-m4v"),
    ("mov", "video/quicktime"),
    ("mkv", "video/x-matroska"),
    ("webm", "video/webm"),
    ("3gp", "video/3gpp"),
    ("avi", "video/x-msvideo"),
    ("mts", "video/mp2t"),
    ("m2ts", "video/mp2t"),
    ("wmv", "video/x-ms-wmv"),
    ("mpg", "video/mpeg"),
    ("mpeg", "video/mpeg"),
];

/// File name extensions of everything that can be uploaded, for the file dialog.
pub fn known_extensions() -> Vec<&'static str> {
    PHOTOS.iter().chain(VIDEOS).map(|(extension, _)| *extension).collect()
}

/// A file chosen for upload.
#[derive(Clone, Debug)]
pub struct Candidate {
    /// Where it is.
    pub path: PathBuf,
    /// Its name, as it will be shown in the gallery.
    pub name: String,
    /// Photo or video, by its extension.
    pub kind: MediaKind,
    /// MIME type, by its extension.
    pub mime: &'static str,
    /// Size in bytes.
    pub size: u64,
}

/// Looks at a path and says whether it can be uploaded; `Err` is the reason in plain words.
pub fn classify(path: &Path) -> Result<Candidate, String> {
    let name = path.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
    let meta = std::fs::metadata(path).map_err(|e| format!("cannot be read ({e})"))?;
    if meta.is_dir() {
        return Err("is a folder; choose the pictures and videos inside it".into());
    }
    let extension = path.extension().map(|e| e.to_string_lossy().to_ascii_lowercase()).unwrap_or_default();
    let (kind, mime) = if let Some((_, mime)) = PHOTOS.iter().find(|(e, _)| *e == extension) {
        (MediaKind::Photo, *mime)
    } else if let Some((_, mime)) = VIDEOS.iter().find(|(e, _)| *e == extension) {
        (MediaKind::Video, *mime)
    } else {
        return Err("is not a photo or video type this program knows".into());
    };
    if meta.len() == 0 {
        return Err("is empty".into());
    }
    Ok(Candidate { path: path.to_path_buf(), name, kind, mime, size: meta.len() })
}

/// Turns what the user chose or dropped into files that can be uploaded. Folders are searched
/// (a few levels deep) for pictures and videos; other files inside folders are ignored quietly,
/// but a file chosen by itself that cannot be uploaded is listed with the reason.
pub fn gather(paths: &[PathBuf]) -> (Vec<Candidate>, Vec<(String, String)>) {
    const MAX_FILES: usize = 20_000;
    const MAX_DEPTH: usize = 6;

    fn walk(dir: &Path, depth: usize, out: &mut Vec<Candidate>) {
        let Ok(entries) = std::fs::read_dir(dir) else { return };
        let mut entries: Vec<_> = entries.flatten().collect();
        entries.sort_by_key(|e| e.file_name());
        for entry in entries {
            if out.len() >= MAX_FILES {
                return;
            }
            let path = entry.path();
            match entry.file_type() {
                Ok(kind) if kind.is_dir() => {
                    if depth < MAX_DEPTH {
                        walk(&path, depth + 1, out);
                    }
                }
                Ok(_) => {
                    if let Ok(candidate) = classify(&path) {
                        out.push(candidate);
                    }
                }
                Err(_) => {}
            }
        }
    }

    let mut files: Vec<Candidate> = Vec::new();
    let mut rejected = Vec::new();
    for path in paths {
        if path.is_dir() {
            walk(path, 0, &mut files);
            continue;
        }
        match classify(path) {
            Ok(candidate) => files.push(candidate),
            Err(reason) => {
                let name = path.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_else(|| path.display().to_string());
                rejected.push((name, reason));
            }
        }
    }
    let mut seen = HashSet::new();
    files.retain(|f| seen.insert(f.path.clone()));
    files.truncate(MAX_FILES);
    (files, rejected)
}

/// How the parts are cut up.
#[derive(Clone, Debug)]
pub struct Options {
    /// Album the pictures are put in on the phone; empty for none.
    pub album: String,
    /// Plaintext chunk size.
    pub chunk_size: u32,
    /// Preferred plaintext size of a part.
    pub part_bytes: u64,
}

impl Default for Options {
    fn default() -> Self {
        Self { album: String::new(), chunk_size: DEFAULT_CHUNK_BYTES, part_bytes: PREFERRED_PART_BYTES }
    }
}

/// What is being done to the current file.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Step {
    /// Reading it to learn its size and hash.
    Reading,
    /// Encrypting a part.
    Encrypting,
    /// Sending a part.
    Sending,
}

/// How far along the upload is.
#[derive(Clone, Debug)]
pub struct Progress {
    /// Zero-based number of the current file.
    pub file: usize,
    /// Files in the batch.
    pub files: usize,
    /// The current file.
    pub name: String,
    /// What is being done to it.
    pub step: Step,
    /// Zero-based number of the current part (0 while reading).
    pub part: u32,
    /// Parts of the current file (0 while reading).
    pub parts: u32,
    /// Bytes done in this step.
    pub done: u64,
    /// Bytes in this step.
    pub total: u64,
}

/// A file that is now in the backup.
#[derive(Clone, Debug)]
pub struct Uploaded {
    /// Its name.
    pub name: String,
    /// The object's id (32 hex digits).
    pub object_id: String,
    /// Parts it was cut into.
    pub parts: u32,
    /// Size of the original file.
    pub bytes: u64,
    /// SHA-256 of the original file, as hex.
    pub sha256: String,
}

/// What a batch did.
#[derive(Clone, Debug, Default)]
pub struct Report {
    /// Where the files went, in words.
    pub destination: String,
    /// Files now in the backup.
    pub uploaded: Vec<Uploaded>,
    /// Files skipped because the backup already holds exactly this content.
    pub duplicates: Vec<String>,
    /// Files that could not be uploaded, with the reason. Nothing of them was left behind unless the reason says so.
    pub failed: Vec<(String, String)>,
    /// The user stopped the batch.
    pub cancelled: bool,
    /// Files not started because the batch was stopped.
    pub skipped: usize,
}

impl Report {
    /// One line for a small popup, when the batch went without failures and needs no detail.
    ///
    /// `None` when something failed: the reasons need the full report.
    pub fn popup_text(&self) -> Option<String> {
        if !self.failed.is_empty() {
            return None;
        }
        let plural = |n: usize| if n == 1 { "" } else { "s" };
        let done = self.uploaded.len();
        let already = self.duplicates.len();
        let mut text = if self.cancelled {
            match done {
                0 => format!("Upload stopped. Nothing was added; {} file{} not sent", self.skipped, plural(self.skipped)),
                _ => format!("Upload stopped. {done} file{} added; {} not sent", plural(done), self.skipped),
            }
        } else if done > 0 {
            format!("Upload successful: {done} file{} added to the backup", plural(done))
        } else if already > 0 {
            return Some(format!("Nothing new: {already} file{} already in the backup", plural(already)));
        } else {
            return Some("Nothing was uploaded".to_owned());
        };
        if already > 0 {
            text.push_str(&format!(" ({already} already there)"));
        }
        Some(text)
    }
}

/// A part that has been placed at the destination.
#[derive(Clone, Debug)]
pub struct Sent {
    /// The remote file name.
    pub name: String,
    /// Telegram message id, if it went to Telegram.
    pub message_id: Option<i32>,
}

/// Where finished parts go.
pub trait PartSink: Send + Sync {
    /// A folder on this PC, on the same disk as the destination, for the unfinished part.
    fn scratch_dir(&self) -> PathBuf;
    /// Places the finished part file `path` at the destination under `name`.
    fn send(&self, path: &Path, name: &str, cancel: &AtomicBool, progress: &(dyn Fn(u64) + Send + Sync)) -> Res<Sent>;
    /// Takes back parts that were sent for an object that did not complete.
    fn undo(&self, sent: &[Sent]) -> Res<()>;
}

/// The backup is a folder.
pub struct FolderSink(pub PathBuf);

impl PartSink for FolderSink {
    fn scratch_dir(&self) -> PathBuf {
        self.0.clone()
    }

    fn send(&self, path: &Path, name: &str, _cancel: &AtomicBool, progress: &(dyn Fn(u64) + Send + Sync)) -> Res<Sent> {
        let target = self.0.join(name);
        if target.exists() {
            return Err(AppError::msg(format!("{name} already exists in the folder")));
        }
        let size = std::fs::metadata(path)?.len();
        // The unfinished file is in the same folder, so this is one atomic step: the part appears whole or not at all.
        std::fs::rename(path, &target)?;
        progress(size);
        Ok(Sent { name: name.to_owned(), message_id: None })
    }

    fn undo(&self, sent: &[Sent]) -> Res<()> {
        for part in sent {
            std::fs::remove_file(self.0.join(&part.name))?;
        }
        Ok(())
    }
}

/// The backup is a Telegram chat.
pub struct TelegramSink {
    /// The connection.
    pub client: Arc<TelegramClient>,
    /// The chat.
    pub chat: i64,
    /// The async runtime.
    pub handle: Handle,
    /// Where unfinished parts are kept on this PC.
    pub scratch: PathBuf,
}

impl PartSink for TelegramSink {
    fn scratch_dir(&self) -> PathBuf {
        self.scratch.clone()
    }

    fn send(&self, path: &Path, name: &str, cancel: &AtomicBool, progress: &(dyn Fn(u64) + Send + Sync)) -> Res<Sent> {
        let sent = self.handle.block_on(self.client.send_part(self.chat, path, name, cancel, progress))?;
        Ok(Sent { name: sent.name, message_id: Some(sent.message_id) })
    }

    fn undo(&self, sent: &[Sent]) -> Res<()> {
        let ids: Vec<i32> = sent.iter().filter_map(|s| s.message_id).collect();
        if ids.is_empty() {
            return Ok(());
        }
        self.handle.block_on(self.client.delete_sent(self.chat, &ids))?;
        Ok(())
    }
}

/// Everything an upload needs that is the same for every file.
pub struct Env<'a> {
    /// The unlocked vault key.
    pub vault: &'a VaultKey,
    /// The portable key slots, copied into every part so that it opens with the passphrase or recovery key.
    pub slots: &'a [KeySlot],
    /// Where finished parts go.
    pub sink: &'a dyn PartSink,
    /// Set to stop.
    pub cancel: &'a AtomicBool,
}

fn now_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis() as i64)
}

fn millis_of(time: std::io::Result<SystemTime>) -> i64 {
    time.ok().and_then(|t| t.duration_since(UNIX_EPOCH).ok()).map_or(0, |d| d.as_millis() as i64)
}

/// What is learned from the file itself.
#[derive(Default)]
struct Described {
    width: i64,
    height: i64,
    duration_ms: i64,
    taken_ms: Option<i64>,
    preview: Option<ptg_core::catalog::EmbeddedPreview>,
}

/// Dimensions, capture time and a small preview, as far as they can be found; a file whose
/// details cannot be read is still uploaded, just with less information.
fn describe(file: &Candidate) -> Described {
    let mut described = Described::default();
    match file.kind {
        MediaKind::Photo if file.size <= MAX_PICTURE_FOR_PREVIEW => {
            let Ok(bytes) = std::fs::read(&file.path) else { return described };
            described.taken_ms = exif::taken_at(&bytes).map(|taken| {
                let c = taken.clock;
                let wall = (crate::util::days_from_civil(c.year, c.month, c.day) * 86_400 + i64::from(c.hour * 3600 + c.minute * 60 + c.second)) * 1000;
                match taken.offset_minutes {
                    Some(minutes) => wall - i64::from(minutes) * 60_000,
                    None => local_wall_clock_to_utc_ms(wall),
                }
            });
            if let Ok((picture, [width, height])) = images::decode_full(&bytes, 512) {
                described.width = i64::from(width);
                described.height = i64::from(height);
                described.preview = images::embedded_preview(&picture);
            }
        }
        MediaKind::Photo => {}
        MediaKind::Video => {
            if let Ok(local) = LocalFile::open(&file.path)
                && let Ok(frame) = video::first_frame_info(Arc::new(local), &file.name)
            {
                let [width, height] = frame.image.resolution();
                described.width = width as i64;
                described.height = height as i64;
                described.duration_ms = (frame.duration_secs * 1000.0).round() as i64;
                described.preview = images::embedded_preview(&frame.image);
            }
        }
    }
    described
}

/// How an upload of one file ended.
#[derive(Debug)]
enum Outcome {
    Uploaded(Uploaded),
    Duplicate,
}

fn stopped_error(error: PtgError) -> AppError {
    AppError::Backup(error)
}

/// Uploads one file. On any failure the parts already sent are taken back.
fn upload_one(
    env: &Env<'_>,
    file: &Candidate,
    options: &Options,
    known: &HashSet<String>,
    notify: &(dyn Fn(Step, u32, u32, u64, u64) + Send + Sync),
) -> Res<Outcome> {
    let part_size = plan_part_size(options.chunk_size, options.part_bytes);

    // Pass one: size and hash.
    let opened = File::open(&file.path)?;
    let meta = opened.metadata()?;
    let print = fingerprint(BufReader::with_capacity(1 << 20, opened), part_size, |done| {
        notify(Step::Reading, 0, 0, done, meta.len());
        !env.cancel.load(Ordering::Relaxed)
    })
    .map_err(stopped_error)?;
    let hash = to_hex(&print.sha256);
    if known.contains(&hash) {
        return Ok(Outcome::Duplicate);
    }

    let described = describe(file);
    let modified_ms = millis_of(meta.modified());
    let metadata = MediaMetadata {
        display_name: file.name.clone(),
        mime_type: file.mime.to_owned(),
        album_name: options.album.trim().to_owned(),
        date_taken_ms: described.taken_ms.unwrap_or(modified_ms),
        date_modified_ms: modified_ms,
        width: described.width,
        height: described.height,
        duration_ms: described.duration_ms,
        ..MediaMetadata::default()
    };
    let plan = ObjectPlan::new(file.kind, print, options.chunk_size, part_size, metadata, described.preview, now_ms())?;
    let parts = plan.part_count();

    let scratch = env.sink.scratch_dir();
    std::fs::create_dir_all(&scratch)?;
    let mut sent: Vec<Sent> = Vec::new();
    let outcome = (|| -> Res<()> {
        for index in 0..parts {
            if env.cancel.load(Ordering::Relaxed) {
                return Err(stopped_error(PtgError::Cancelled));
            }
            let spec = plan.spec(index)?;
            let name = naming::media_file_name(&plan.object_id_hex(), index, &new_attempt_id()?);
            let unfinished = scratch.join(format!("{name}.partial"));
            let encrypted = (|| -> Res<u64> {
                let mut source = File::open(&file.path)?;
                source.seek(SeekFrom::Start(spec.part_offset()))?;
                let mut source = BufReader::with_capacity(1 << 20, source.take(spec.part_length()));
                let mut out = BufWriter::with_capacity(1 << 20, File::create(&unfinished)?);
                let total = spec.part_length();
                let written = write_part(
                    &spec,
                    env.vault,
                    env.slots,
                    &plan.part_metadata(index)?,
                    &mut source,
                    &mut out,
                    plan.segment_sha256(index),
                    |done| {
                        notify(Step::Encrypting, index, parts, done, total);
                        !env.cancel.load(Ordering::Relaxed)
                    },
                )?;
                out.flush()?;
                out.get_ref().sync_all()?;
                Ok(written.ciphertext_size)
            })();
            let size = match encrypted {
                Ok(size) => size,
                Err(error) => {
                    let _ = std::fs::remove_file(&unfinished);
                    return Err(error);
                }
            };
            notify(Step::Sending, index, parts, 0, size);
            let placed = env.sink.send(&unfinished, &name, env.cancel, &|bytes| notify(Step::Sending, index, parts, bytes, size));
            // Whatever happened, the unfinished file is not needed any more (a folder already moved it).
            let _ = std::fs::remove_file(&unfinished);
            sent.push(placed?);
        }
        Ok(())
    })();

    match outcome {
        Ok(()) => Ok(Outcome::Uploaded(Uploaded { name: file.name.clone(), object_id: plan.object_id_hex(), parts, bytes: plan.fingerprint.size, sha256: hash })),
        Err(error) => match env.sink.undo(&sent) {
            Ok(()) => Err(error),
            Err(problem) => Err(AppError::msg(format!(
                "{error}. The {} part(s) already sent could not be taken back ({problem}); they are harmless but can be deleted from the chat by hand",
                sent.len()
            ))),
        },
    }
}

/// Removes unfinished parts that an earlier run left behind (it was closed or crashed mid-upload).
pub fn remove_leftovers(dir: &Path) {
    let Ok(entries) = std::fs::read_dir(dir) else { return };
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        let ours = name.strip_suffix(".partial").is_some_and(|stem| naming::parse(stem).is_some());
        if ours {
            let _ = std::fs::remove_file(entry.path());
        }
    }
}

/// Uploads `files` one after the other. A file that fails does not stop the rest; stopping is
/// done by setting [`Env::cancel`], which also takes back the object being sent.
///
/// `known` holds the SHA-256 (hex) of everything the backup already contains; files with the same
/// content are skipped, and what is uploaded is added to it so that the same picture chosen twice
/// goes up once.
pub fn upload_all(
    env: &Env<'_>,
    files: &[Candidate],
    options: &Options,
    known: &mut HashSet<String>,
    destination: &str,
    notify: &(dyn Fn(Progress) + Send + Sync),
) -> Report {
    remove_leftovers(&env.sink.scratch_dir());
    let mut report = Report { destination: destination.to_owned(), ..Report::default() };
    for (index, file) in files.iter().enumerate() {
        if env.cancel.load(Ordering::Relaxed) {
            report.cancelled = true;
            report.skipped = files.len() - index;
            break;
        }
        let progress = |step: Step, part: u32, parts: u32, done: u64, total: u64| {
            notify(Progress { file: index, files: files.len(), name: file.name.clone(), step, part, parts, done, total });
        };
        match upload_one(env, file, options, known, &progress) {
            Ok(Outcome::Uploaded(done)) => {
                known.insert(done.sha256.clone());
                report.uploaded.push(done);
            }
            Ok(Outcome::Duplicate) => report.duplicates.push(file.name.clone()),
            Err(_) if env.cancel.load(Ordering::Relaxed) => {
                report.cancelled = true;
                report.skipped = files.len() - index;
                break;
            }
            Err(error) => report.failed.push((file.name.clone(), error.to_string())),
        }
    }
    report
}

#[cfg(test)]
mod report_tests {
    use super::*;

    fn uploaded(n: usize) -> Vec<Uploaded> {
        (0..n)
            .map(|i| Uploaded { name: format!("f{i}.jpg"), object_id: "0".repeat(32), parts: 1, bytes: 1, sha256: "0".repeat(64) })
            .collect()
    }

    #[test]
    fn a_clean_upload_gets_a_one_line_popup() {
        let one = Report { uploaded: uploaded(1), ..Report::default() };
        assert_eq!(one.popup_text().as_deref(), Some("Upload successful: 1 file added to the backup"));
        let many = Report { uploaded: uploaded(3), duplicates: vec!["x.jpg".into()], ..Report::default() };
        assert_eq!(many.popup_text().as_deref(), Some("Upload successful: 3 files added to the backup (1 already there)"));
    }

    #[test]
    fn nothing_new_and_stopped_batches_also_get_a_popup() {
        let same = Report { duplicates: vec!["a".into(), "b".into()], ..Report::default() };
        assert_eq!(same.popup_text().as_deref(), Some("Nothing new: 2 files already in the backup"));
        assert_eq!(Report::default().popup_text().as_deref(), Some("Nothing was uploaded"));
        let stopped = Report { uploaded: uploaded(2), cancelled: true, skipped: 5, ..Report::default() };
        assert_eq!(stopped.popup_text().as_deref(), Some("Upload stopped. 2 files added; 5 not sent"));
    }

    #[test]
    fn failures_keep_the_full_report() {
        let report = Report { uploaded: uploaded(2), failed: vec![("bad.mp4".into(), "too big".into())], ..Report::default() };
        assert!(report.popup_text().is_none());
    }
}
