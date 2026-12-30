//! Work that must not block the window: network, decryption and decoding run on background
//! threads and report back through [`Event`]s.

use crate::{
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
    path::PathBuf,
    sync::{Arc, mpsc::Sender},
};
use tokio::runtime::{Handle, Runtime};

/// Results of background work.
pub enum Event {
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
    /// The library is ready.
    Library(Res<Library>),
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

/// Decrypts `item` to `target` with full verification; a failed or tampered copy is deleted.
pub fn save_copy(jobs: &Jobs, source: &Source, item: &Item, vault: &VaultKey, target: PathBuf) {
    let result = (|| -> Res<PathBuf> {
        let reader = open_object(source, item, vault, &jobs.handle())?;
        let file = std::fs::File::create(&target)?;
        let mut sink = std::io::BufWriter::new(file);
        let outcome = reader.decrypt_all(&mut sink).map_err(AppError::from).and_then(|()| sink.flush().map_err(AppError::from));
        drop(sink);
        if let Err(error) = outcome {
            let _ = std::fs::remove_file(&target);
            return Err(error);
        }
        Ok(target.clone())
    })();
    jobs.send(Event::Saved(result));
}
