//! Work that must not block the window: network, decryption and decoding run on background
//! threads and report back through [`Event`]s.

use crate::{
    error::{AppError, Res},
    images,
    library::{Item, Library, Stage},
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
    /// A thumbnail is decoded.
    Thumb {
        /// Item id.
        id: String,
        /// The picture, if there is one.
        image: Option<ColorImage>,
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

/// Loads the thumbnail of `item`, from the disk cache or from the first bytes of its first part.
pub fn load_thumbnail(jobs: &Jobs, source: &Source, item: &Arc<Item>, vault: &VaultKey, cache: Option<&Arc<ThumbCache>>) {
    let id = item.id.clone();
    let jpeg = cache.and_then(|c| c.get(&id)).or_else(|| {
        let part = item.parts.first()?;
        let file = source.open(part, Purpose::Header, &jobs.handle()).ok()?;
        let prefix = read_prefix(file.as_ref()).ok()?;
        let jpeg = describe_prefix(&prefix, vault).ok()?.preview_jpeg()?;
        if let Some(cache) = cache {
            cache.put(&id, &jpeg);
        }
        Some(jpeg)
    });
    let image = jpeg.and_then(|bytes| images::decode_thumbnail(&bytes).ok());
    jobs.send(Event::Thumb { id, image });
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
