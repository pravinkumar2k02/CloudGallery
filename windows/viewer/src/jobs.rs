//! Work that must not block the window: network, decryption and decoding run on background
//! threads and report back through [`Event`]s.

use crate::{
    applock::{PasswordError, PasswordTask},
    error::{AppError, Res},
    images,
    library::{Item, Library, LiveUpdate, Stage},
    video,
    source::{FileEntry, Purpose, Source, read_prefix},
    thumbs::ThumbCache,
};
use eframe::egui::{self, ColorImage};
use ptg_core::{
    VaultKey,
    object::{ObjectReader, ReadAt, describe_prefix},
};
use ptg_telegram::{Chat, LoginStep, ScanProgress};
use std::{
    io::Write,
    path::{Path, PathBuf},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
        mpsc::Sender,
    },
    time::{Duration, SystemTime},
};
use tokio::runtime::{Handle, Runtime};

impl Event {
    /// Whether the event matters while the program's password is being asked for: the answer to the
    /// password, and the progress of uploads and copies, which carry on. Everything else belongs to
    /// the gallery that was closed.
    pub fn concerns_a_locked_window(&self) -> bool {
        matches!(
            self,
            Event::AppUnlocked(_)
                | Event::AppPassword(_)
                | Event::UploadProgress(_)
                | Event::Uploaded(_)
                | Event::SaveProgress { .. }
                | Event::SavedMany(_)
                | Event::Saved(_)
        )
    }
}

/// Results of background work.
pub enum Event {
    /// The program's own password was checked (at the start, or after locking).
    AppUnlocked(Result<(), PasswordError>),
    /// The program's own password was set, changed or turned off in the settings.
    AppPassword(Result<PasswordTask, PasswordError>),
    /// Telegram connection state after starting.
    Authorized(Res<bool>),
    /// Result of requesting a login code.
    CodeSent(Res<()>),
    /// Result of submitting the code.
    CodeChecked(Res<LoginStep>),
    /// Result of submitting the two-step password.
    PasswordChecked(Res<()>),
    /// The chats that can hold a backup.
    Chats(Res<Vec<Chat>>),
    /// Scan progress.
    ScanProgress(ScanProgress),
    /// The scan finished.
    Scanned(Res<Vec<FileEntry>>),
    /// The key slots of the newest catalog were read (or reading failed).
    CatalogHeader(Res<ptg_core::container::SealedHeader>),
    /// Unlocking finished.
    Unlocked(Res<VaultKey>),
    /// Loading progress.
    LibraryStage(Stage),
    /// The library is ready, with the files it was built from.
    Library(Res<(Library, Vec<FileEntry>)>),
    /// Whether the saved sign-in still works, asked quietly after showing the saved list.
    SignInChecked(Res<bool>),
    /// The gallery was built again, quietly, from a catalog the phone wrote since.
    Reloaded {
        /// The library it replaces (as a pointer value); stale answers are dropped.
        base: usize,
        /// The new library, its files, and the new catalog's header.
        result: Res<Box<(Library, Vec<FileEntry>, ptg_core::container::SealedHeader)>>,
    },
    /// A thumbnail has been looked up.
    Thumb {
        /// Item id.
        id: String,
        /// What came of it.
        outcome: ThumbOutcome,
        /// True when this came from making a picture (not from reading a stored one).
        generated: bool,
    },
    /// A look for new uploads finished.
    Live {
        /// The library it was started for (as a pointer value); stale answers are dropped.
        base: usize,
        /// What it found.
        result: Res<LiveUpdate>,
    },
    /// A full picture is decoded.
    Picture {
        /// Which viewing request this answers.
        token: u64,
        /// The picture and its original size, or why not.
        result: Res<(ColorImage, [u32; 2])>,
    },
    /// A video can be played from this reader.
    VideoReady {
        /// Which viewing request this answers.
        token: u64,
        /// The opened object.
        reader: Res<Arc<ObjectReader>>,
    },
    /// A copy was saved (or failed).
    Saved(Res<PathBuf>),
    /// A batch of copies is under way: `done` are finished, `name` is being saved now.
    SaveProgress {
        /// Items finished.
        done: usize,
        /// Items in the batch.
        total: usize,
        /// The item being saved.
        name: String,
    },
    /// A batch of copies finished, was cancelled, or partly failed.
    SavedMany(SaveReport),
    /// An upload from this PC is under way.
    UploadProgress(crate::upload::Progress),
    /// An upload from this PC finished, was cancelled, or partly failed.
    Uploaded(crate::upload::Report),
}

/// What a batch save did.
#[derive(Debug, Default)]
pub struct SaveReport {
    /// Where the copies went.
    pub folder: PathBuf,
    /// The verified copies that were written.
    pub saved: Vec<PathBuf>,
    /// Items that could not be saved, with the reason in plain words. None of them left a file.
    pub failed: Vec<(String, String)>,
    /// The user stopped the batch.
    pub cancelled: bool,
    /// Items never started because the batch was stopped.
    pub skipped: usize,
}

/// Handle for starting background work.
#[derive(Clone)]
pub struct Jobs {
    /// The async runtime.
    pub runtime: Arc<Runtime>,
    tx: Sender<Event>,
    ctx: egui::Context,
}

impl Jobs {
    /// Creates the handle.
    pub fn new(runtime: Arc<Runtime>, tx: Sender<Event>, ctx: egui::Context) -> Self {
        Self { runtime, tx, ctx }
    }

    /// The runtime handle (for readers that fetch over the network).
    pub fn handle(&self) -> Handle {
        self.runtime.handle().clone()
    }

    /// Delivers an event and wakes the window.
    pub fn send(&self, event: Event) {
        let _ = self.tx.send(event);
        self.ctx.request_repaint();
    }

    /// Runs `work` on a blocking thread.
    pub fn blocking(&self, work: impl FnOnce(&Jobs) + Send + 'static) {
        let jobs = self.clone();
        self.runtime.spawn_blocking(move || work(&jobs));
    }

    /// Runs `work` on the async runtime.
    pub fn spawn<F: std::future::Future<Output = ()> + Send + 'static>(&self, work: F) {
        self.runtime.spawn(work);
    }
}

/// Opens every part of `item` for reading.
pub fn open_parts(source: &Source, item: &Item, purpose: Purpose, handle: &Handle) -> Res<Vec<Arc<dyn ReadAt>>> {
    item.parts.iter().map(|p| source.open(p, purpose, handle)).collect()
}

/// Opens an item as a verified, seekable object.
pub fn open_object(source: &Source, item: &Item, vault: &VaultKey, handle: &Handle) -> Res<Arc<ObjectReader>> {
    let parts = open_parts(source, item, Purpose::Stream, handle)?;
    Ok(Arc::new(ObjectReader::open(parts, vault)?))
}

/// The result of looking for one thumbnail.
pub enum ThumbOutcome {
    /// A picture to draw.
    Ready(ColorImage),
    /// There is none, and asking again will not change that.
    Final(String),
    /// It could not be read this time; worth another try.
    Retry(String),
    /// The backup holds no preview, so one has to be made from the picture or video itself.
    Generate,
}

/// Reads the embedded preview from the first bytes of the first part: `None` if the file has none.
fn read_preview(jobs: &Jobs, source: &Source, item: &Item, vault: &VaultKey) -> Res<Option<Vec<u8>>> {
    let part = item.parts.first().ok_or_else(|| AppError::msg("the item has no file"))?;
    let file = source.open(part, Purpose::Header, &jobs.handle())?;
    let prefix = read_prefix(file.as_ref())?;
    Ok(describe_prefix(&prefix, vault)?.preview_jpeg())
}

fn decode_preview(jpeg: &[u8]) -> ThumbOutcome {
    match images::decode_thumbnail(jpeg) {
        Ok(image) => ThumbOutcome::Ready(image),
        Err(error) => ThumbOutcome::Final(format!("The preview stored in the backup could not be decoded ({error}).")),
    }
}

/// Loads the thumbnail of `item`, from the disk cache or from the first bytes of its first part.
pub fn load_thumbnail(jobs: &Jobs, source: &Source, item: &Arc<Item>, vault: &VaultKey, cache: Option<&Arc<ThumbCache>>) {
    let id = item.id.clone();
    // Test switch (debug builds only): behave as if the backup stored no previews at all.
    #[cfg(debug_assertions)]
    if std::env::var_os("CLOUDGALLERY_TEST_NO_PREVIEWS").is_some() {
        jobs.send(Event::Thumb { id, outcome: ThumbOutcome::Generate, generated: false });
        return;
    }
    let outcome = match cache.and_then(|c| c.get(&id)) {
        Some(jpeg) => decode_preview(&jpeg),
        None => match read_preview(jobs, source, item, vault) {
            Ok(Some(jpeg)) => {
                if let Some(cache) = cache {
                    cache.put(&id, &jpeg);
                }
                decode_preview(&jpeg)
            }
            Ok(None) => ThumbOutcome::Generate,
            Err(error) => ThumbOutcome::Retry(error.to_string()),
        },
    };
    jobs.send(Event::Thumb { id, outcome, generated: false });
}

/// Pictures bigger than this are not downloaded just to make a thumbnail.
const MAX_PICTURE_FOR_THUMBNAIL: u64 = 120 * 1024 * 1024;

/// A cached-size thumbnail from the bytes of a picture file. `Err` is a final answer.
pub fn photo_thumbnail(bytes: &[u8]) -> Result<Vec<u8>, String> {
    let (picture, _) = images::decode_full(bytes, images::THUMBNAIL_SIDE * 2)
        .map_err(|e| format!("This kind of picture cannot be shown here ({e}). Use Save copy… to get the file."))?;
    images::thumbnail_jpeg(&picture, images::THUMBNAIL_SIDE).map_err(|e| e.to_string())
}

/// Makes the thumbnail the phone did not, from the picture itself or a frame of the video, and keeps
/// it in the cache so that it is made only once.
pub fn generate_thumbnail(jobs: &Jobs, source: &Source, item: &Arc<Item>, vault: &VaultKey, cache: Option<&Arc<ThumbCache>>) {
    let id = item.id.clone();
    let outcome = match make_thumbnail(jobs, source, item, vault) {
        Ok(jpeg) => {
            if let Some(cache) = cache {
                cache.put(&id, &jpeg);
            }
            decode_preview(&jpeg)
        }
        Err(outcome) => outcome,
    };
    jobs.send(Event::Thumb { id, outcome, generated: true });
}

fn make_thumbnail(jobs: &Jobs, source: &Source, item: &Arc<Item>, vault: &VaultKey) -> Result<Vec<u8>, ThumbOutcome> {
    let unreadable = |error: AppError| ThumbOutcome::Retry(error.to_string());
    match item.kind() {
        ptg_core::MediaKind::Photo => {
            if item.object.plaintext_size > MAX_PICTURE_FOR_THUMBNAIL {
                return Err(ThumbOutcome::Final("This picture is too large to make a preview from. Open it to see it.".into()));
            }
            let reader = open_object(source, item, vault, &jobs.handle()).map_err(unreadable)?;
            let bytes = reader.read_all().map_err(AppError::from).map_err(unreadable)?;
            photo_thumbnail(&bytes).map_err(ThumbOutcome::Final)
        }
        ptg_core::MediaKind::Video => {
            let reader = open_object(source, item, vault, &jobs.handle()).map_err(unreadable)?;
            let frame = match video::first_frame(reader, item.name()) {
                Ok(frame) => frame,
                Err(video::FrameError::Unreadable(reason)) => return Err(ThumbOutcome::Retry(reason)),
                Err(video::FrameError::Unsupported(reason)) => {
                    return Err(ThumbOutcome::Final(format!("No preview picture could be made from this video. {reason}")));
                }
            };
            images::thumbnail_jpeg(&frame, images::THUMBNAIL_SIDE).map_err(|e| ThumbOutcome::Final(e.to_string()))
        }
    }
}

/// Downloads, verifies and decodes a full picture.
pub fn load_picture(jobs: &Jobs, source: &Source, item: &Item, vault: &VaultKey, token: u64, max_side: u32) {
    let result = (|| {
        let reader = open_object(source, item, vault, &jobs.handle())?;
        let bytes = reader.read_all()?;
        images::decode_full(&bytes, max_side)
    })();
    jobs.send(Event::Picture { token, result });
}

/// Opens a video object for the player.
pub fn load_video(jobs: &Jobs, source: &Source, item: &Item, vault: &VaultKey, token: u64) {
    let reader = open_object(source, item, vault, &jobs.handle());
    jobs.send(Event::VideoReady { token, reader });
}

/// Passes bytes on until `cancel` is set, then fails the write so that decrypting stops at once.
struct Cancellable<'a, W> {
    inner: W,
    cancel: &'a AtomicBool,
}

impl<W: Write> Write for Cancellable<'_, W> {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        if self.cancel.load(Ordering::Relaxed) {
            // Not `Interrupted`: `write_all` would retry that kind of error for ever.
            return Err(std::io::Error::other("stopped"));
        }
        self.inner.write(buf)
    }

    fn flush(&mut self) -> std::io::Result<()> {
        self.inner.flush()
    }
}

/// Decrypts `item` into the new, empty `file` at `path`, verifying every part and the whole file.
///
/// Nothing unverified stays behind: if anything goes wrong, or `cancel` is set, the file is
/// deleted. On success the file's modified time is set to when the picture was taken, so the
/// copies sort in the order of the gallery.
fn decrypt_into(reader: &ObjectReader, item: &Item, file: std::fs::File, path: &Path, cancel: &AtomicBool) -> Res<()> {
    let mut sink = Cancellable { inner: std::io::BufWriter::new(file), cancel };
    let outcome = reader.decrypt_all(&mut sink).map_err(AppError::from).and_then(|()| sink.flush().map_err(AppError::from));
    let file = sink.inner.into_inner().map_err(|e| AppError::from(e.into_error()));
    match (outcome, file) {
        (Ok(()), Ok(file)) => {
            let metadata = &item.object.metadata;
            let taken = [metadata.date_taken_ms, metadata.date_modified_ms].into_iter().find(|ms| *ms > 0);
            if let Some(ms) = taken {
                // Only cosmetic: a failure to set the date does not make the copy any less good.
                let _ = file.set_modified(SystemTime::UNIX_EPOCH + Duration::from_millis(ms as u64));
            }
            Ok(())
        }
        (Err(error), _) | (Ok(()), Err(error)) => {
            let _ = std::fs::remove_file(path);
            Err(error)
        }
    }
}

/// Decrypts `item` to `target` with full verification; a failed or tampered copy is deleted.
pub fn save_copy(jobs: &Jobs, source: &Source, item: &Item, vault: &VaultKey, target: PathBuf) {
    let result = (|| -> Res<PathBuf> {
        let reader = open_object(source, item, vault, &jobs.handle())?;
        let file = std::fs::File::create(&target)?;
        decrypt_into(&reader, item, file, &target, &AtomicBool::new(false))?;
        Ok(target.clone())
    })();
    jobs.send(Event::Saved(result));
}

/// Saves one verified copy of `item` into `folder` under its own name, never replacing a file
/// that is already there. Returns where it went.
pub fn save_into_folder(jobs: &Jobs, source: &Source, item: &Item, vault: &VaultKey, folder: &Path, cancel: &AtomicBool) -> Res<PathBuf> {
    // Opened before any file exists, so a missing or unreadable backup leaves nothing behind.
    let reader = open_object(source, item, vault, &jobs.handle())?;
    let (file, path) = crate::util::create_unique(folder, item.name())?;
    decrypt_into(&reader, item, file, &path, cancel)?;
    Ok(path)
}

/// Saves verified copies of `items` into `folder`, one after the other, reporting as it goes.
/// A failure of one item does not stop the others; setting `cancel` stops the batch (and
/// deletes the file that was being written).
pub fn save_many(jobs: &Jobs, source: &Source, items: &[Arc<Item>], vault: &VaultKey, folder: PathBuf, cancel: &AtomicBool) {
    let total = items.len();
    let mut report = SaveReport { folder: folder.clone(), ..SaveReport::default() };
    for (done, item) in items.iter().enumerate() {
        if cancel.load(Ordering::Relaxed) {
            report.cancelled = true;
            report.skipped = total - done;
            break;
        }
        jobs.send(Event::SaveProgress { done, total, name: item.name().to_owned() });
        match save_into_folder(jobs, source, item, vault, &folder, cancel) {
            Ok(path) => report.saved.push(path),
            Err(_) if cancel.load(Ordering::Relaxed) => {
                report.cancelled = true;
                report.skipped = total - done;
                break;
            }
            Err(error) => report.failed.push((item.name().to_owned(), error.to_string())),
        }
    }
    jobs.send(Event::SavedMany(report));
}

/// Uploads `files` to the backup, reporting progress and, at the end, what happened.
///
/// Progress is reported at most ten times a second (and always when the step changes), so a fast
/// local disk does not flood the window with events.
pub fn upload_files(
    jobs: &Jobs,
    env: &crate::upload::Env<'_>,
    files: &[crate::upload::Candidate],
    options: &crate::upload::Options,
    mut known: std::collections::HashSet<String>,
    destination: &str,
) {
    use std::sync::Mutex;
    let last = Mutex::new((std::time::Instant::now() - Duration::from_secs(1), usize::MAX, None::<crate::upload::Step>, u32::MAX));
    let notify = |progress: crate::upload::Progress| {
        let mut last = last.lock().unwrap_or_else(|e| e.into_inner());
        let changed = (last.1, last.2, last.3) != (progress.file, Some(progress.step), progress.part);
        let finished = progress.done >= progress.total;
        if changed || finished || last.0.elapsed() >= Duration::from_millis(100) {
            *last = (std::time::Instant::now(), progress.file, Some(progress.step), progress.part);
            jobs.send(Event::UploadProgress(progress));
        }
    };
    let report = crate::upload::upload_all(env, files, options, &mut known, destination, &notify);
    jobs.send(Event::Uploaded(report));
}
