//! Adding files from this PC to a backup, on the vault the Kotlin code wrote for the interop tests.
//!
//! Whatever is uploaded must come back byte for byte, must carry the file's own date and a
//! readable preview, and must never leave half an object behind: not when the user stops, and
//! not when a part cannot be sent.

use cloudgallery_app::{
    jobs::save_into_folder,
    library::{Item, Library, catalogs, check_for_new, load_library, read_catalog_header},
    source::{FileEntry, Source},
    upload::{self, Candidate, Env, FolderSink, Options, PartSink, Progress, Report, Sent, Step},
};
use eframe::egui;
use ptg_core::{MediaKind, RecoverySecret, crypto::sha256, hex::to_hex, vault::KeySlot, vault::unlock};
use std::{
    collections::{HashMap, HashSet},
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicUsize, Ordering},
    },
};
use tokio::runtime::Runtime;

fn fixtures() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("..").join("ptg-core").join("tests").join("fixtures")
}

fn scratch(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("cg-upload-{tag}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

/// A writable copy of the `main` fixture backup.
fn backup_copy(tag: &str) -> PathBuf {
    let work = scratch(tag);
    for entry in std::fs::read_dir(fixtures().join("main")).unwrap() {
        let entry = entry.unwrap();
        if entry.path().is_file() {
            std::fs::copy(entry.path(), work.join(entry.file_name())).unwrap();
        }
    }
    work
}

struct Session {
    runtime: Arc<Runtime>,
    source: Source,
    library: Library,
    entries: Vec<FileEntry>,
    slots: Vec<KeySlot>,
}

fn open(folder: &Path) -> Session {
    let manifest: serde_json::Value = serde_json::from_slice(&std::fs::read(fixtures().join("manifest.json")).unwrap()).unwrap();
    let vault = manifest["vaults"].as_array().unwrap().iter().find(|v| v["name"] == "main").unwrap();
    let passphrase: String =
        vault["passphraseCodePoints"].as_array().unwrap().iter().map(|c| char::from_u32(c.as_u64().unwrap() as u32).unwrap()).collect();
    let runtime = Arc::new(tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build().unwrap());
    let source = Source::Folder(folder.to_path_buf());
    let entries = runtime.block_on(source.scan(false, |_| {})).unwrap();
    let found = catalogs(&entries);
    let header = read_catalog_header(&source, &found[0], runtime.handle()).unwrap().header;
    let key = unlock(&header.vault_id, &header.key_slots, &RecoverySecret::Passphrase(passphrase)).unwrap();
    let library = load_library(&source, &entries, &key, runtime.handle(), |_| {}).unwrap();
    Session { runtime, source, library, entries, slots: header.key_slots }
}

/// A picture of noise, so that it does not compress away and spans several parts when they are small.
fn noisy_jpeg(width: u32, height: u32, seed: u64) -> Vec<u8> {
    let mut state = seed | 1;
    let mut image = image::RgbImage::new(width, height);
    for pixel in image.pixels_mut() {
        state ^= state << 13;
        state ^= state >> 7;
        state ^= state << 17;
        *pixel = image::Rgb([state as u8, (state >> 8) as u8, (state >> 16) as u8]);
    }
    let mut out = Vec::new();
    image::codecs::jpeg::JpegEncoder::new_with_quality(&mut out, 90).encode_image(&image).unwrap();
    out
}

/// Puts an EXIF block saying when the picture was taken (and the time zone) right after the JPEG start.
fn with_taken_at(jpeg: &[u8], taken: &str, offset: &str) -> Vec<u8> {
    let ascii = |t: &str| [t.as_bytes(), &[0]].concat();
    let (taken, offset) = (ascii(taken), ascii(offset));
    let exif_at = 8u32 + 2 + 12 + 4;
    let strings_at = exif_at + 2 + 2 * 12 + 4;
    let mut tiff = Vec::new();
    tiff.extend(b"II*\0");
    tiff.extend(8u32.to_le_bytes());
    // IFD0: one entry, the pointer to the EXIF block.
    tiff.extend(1u16.to_le_bytes());
    tiff.extend(0x8769u16.to_le_bytes());
    tiff.extend(4u16.to_le_bytes());
    tiff.extend(1u32.to_le_bytes());
    tiff.extend(exif_at.to_le_bytes());
    tiff.extend(0u32.to_le_bytes());
    // EXIF block: DateTimeOriginal and OffsetTimeOriginal.
    tiff.extend(2u16.to_le_bytes());
    for (tag, text, at) in [(0x9003u16, &taken, strings_at), (0x9011, &offset, strings_at + taken.len() as u32)] {
        tiff.extend(tag.to_le_bytes());
        tiff.extend(2u16.to_le_bytes());
        tiff.extend((text.len() as u32).to_le_bytes());
        tiff.extend(at.to_le_bytes());
    }
    tiff.extend(0u32.to_le_bytes());
    tiff.extend(&taken);
    tiff.extend(&offset);
    let mut segment = vec![0xFF, 0xE1];
    segment.extend(((2 + 6 + tiff.len()) as u16).to_be_bytes());
    segment.extend(b"Exif\0\0");
    segment.extend(tiff);
    [&jpeg[..2], &segment, &jpeg[2..]].concat()
}

fn sha_of(bytes: &[u8]) -> String {
    to_hex(&sha256(&[bytes]))
}

fn candidate(dir: &Path, name: &str, bytes: &[u8]) -> Candidate {
    let path = dir.join(name);
    std::fs::write(&path, bytes).unwrap();
    upload::classify(&path).unwrap()
}

fn known_hashes(session: &Session) -> HashSet<String> {
    session.library.items.iter().map(|i| i.object.plaintext_sha256.to_ascii_lowercase()).collect()
}

fn run_with(
    session: &Session,
    sink: &dyn PartSink,
    files: &[Candidate],
    options: &Options,
    known: &mut HashSet<String>,
    cancel: &AtomicBool,
    notify: &(dyn Fn(Progress) + Send + Sync),
) -> Report {
    let env = Env { vault: &session.library.vault, slots: &session.slots, sink, cancel };
    upload::upload_all(&env, files, options, known, "a test folder", notify)
}

fn run(session: &Session, folder: &Path, files: &[Candidate], options: &Options) -> Report {
    let mut known = known_hashes(session);
    run_with(session, &FolderSink(folder.to_path_buf()), files, options, &mut known, &AtomicBool::new(false), &|_| {})
}

/// What a live check finds in `folder` that the session did not know.
fn find_new(session: &Session) -> Vec<Item> {
    check_for_new(&session.source, &session.library, session.runtime.handle(), &session.entries, &HashMap::new()).unwrap().items
}

fn uploaded_files(folder: &Path, object_id: &str) -> Vec<String> {
    let mut names: Vec<String> = std::fs::read_dir(folder)
        .unwrap()
        .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
        .filter(|n| n.starts_with(&format!("ptg_{object_id}_")))
        .collect();
    names.sort();
    names
}

fn names_in(folder: &Path) -> HashSet<String> {
    std::fs::read_dir(folder).unwrap().map(|e| e.unwrap().file_name().to_string_lossy().into_owned()).collect()
}

fn save_back(session: &Session, item: &Arc<Item>, tag: &str) -> Vec<u8> {
    let (tx, _rx) = std::sync::mpsc::channel();
    let jobs = cloudgallery_app::jobs::Jobs::new(Arc::clone(&session.runtime), tx, egui::Context::default());
    let out = scratch(tag);
    let path = save_into_folder(&jobs, &session.source, item, &session.library.vault, &out, &AtomicBool::new(false)).unwrap();
    std::fs::read(path).unwrap()
}

#[test]
fn an_uploaded_picture_appears_with_its_date_and_preview_and_comes_back_identical() {
    let work = backup_copy("photo");
    let session = open(&work);
    let before = session.library.items.len();
    let source_dir = scratch("photo-src");
    let original = with_taken_at(&noisy_jpeg(320, 240, 7), "2021:07:09 15:30:45", "+05:30");
    let file = candidate(&source_dir, "holiday.jpg", &original);
    assert_eq!(file.kind, MediaKind::Photo);

    let progress = Mutex::new(Vec::<Step>::new());
    let mut known = known_hashes(&session);
    let report = run_with(&session, &FolderSink(work.clone()), &[file], &Options::default(), &mut known, &AtomicBool::new(false), &|p| {
        let mut seen = progress.lock().unwrap();
        if seen.last() != Some(&p.step) {
            seen.push(p.step);
        }
    });
    assert!(report.failed.is_empty(), "{:?}", report.failed);
    assert_eq!(report.uploaded.len(), 1);
    assert_eq!(report.uploaded[0].sha256, sha_of(&original));
    assert_eq!(*progress.lock().unwrap(), vec![Step::Reading, Step::Encrypting, Step::Sending], "the steps come in order");
    assert!(names_in(&work).iter().all(|n| !n.ends_with(".partial")), "no unfinished file is left");

    let found = find_new(&session);
    assert_eq!(found.len(), 1, "the live check finds the new object from its part header");
    let item = &found[0];
    assert!(!item.listed, "it is not in any catalog: the phone's recovery scan is what lists it");
    assert_eq!(item.id, report.uploaded[0].object_id);
    assert_eq!(item.kind(), MediaKind::Photo);
    let meta = &item.object.metadata;
    assert_eq!(meta.display_name, "holiday.jpg");
    assert_eq!(meta.mime_type, "image/jpeg");
    assert_eq!((meta.width, meta.height), (320, 240));
    // 15:30:45 at +05:30 is 10:00:45 UTC.
    let expected = (cloudgallery_app::util::days_from_civil(2021, 7, 9) * 86_400 + 10 * 3600 + 45) * 1000;
    assert_eq!(meta.date_taken_ms, expected, "the date comes from the picture, with its own time zone");
    assert_eq!(item.object.plaintext_size, original.len() as u64);
    assert_eq!(item.object.plaintext_sha256, sha_of(&original));

    let preview = item.object.preview.as_ref().expect("a small preview is stored with the first part");
    let jpeg = preview.decode().expect("the preview decodes");
    assert!(cloudgallery_app::images::decode_thumbnail(&jpeg).is_ok(), "and is a picture");

    let merged = session.library.with_new_items(found.clone());
    assert_eq!(merged.items.len(), before + 1);
    assert_eq!(save_back(&session, &Arc::new(found.into_iter().next().unwrap()), "photo-back"), original, "saved back, it is the original");
}

#[test]
fn a_big_file_is_cut_into_parts_that_join_back_exactly() {
    let work = backup_copy("parts");
    let session = open(&work);
    let source_dir = scratch("parts-src");
    let original = noisy_jpeg(260, 200, 99);
    assert!(original.len() > 40_000, "{} bytes", original.len());
    let file = candidate(&source_dir, "big.jpg", &original);
    let options = Options { album: String::new(), chunk_size: 4096, part_bytes: 4 * 4096 };
    let report = run(&session, &work, &[file], &options);
    assert!(report.failed.is_empty(), "{:?}", report.failed);
    let uploaded = &report.uploaded[0];
    let expected_parts = original.len().div_ceil(4 * 4096) as u32;
    assert!(expected_parts >= 3);
    assert_eq!(uploaded.parts, expected_parts);
    assert_eq!(uploaded_files(&work, &uploaded.object_id).len() as u32, expected_parts);

    let found = find_new(&session);
    assert_eq!(found.len(), 1);
    assert_eq!(found[0].parts.len() as u32, expected_parts);
    assert!(found[0].object.preview.is_some());
    assert_eq!(save_back(&session, &Arc::new(found.into_iter().next().unwrap()), "parts-back"), original);
}

#[test]
fn the_same_content_is_never_uploaded_twice() {
    let work = backup_copy("dupes");
    let session = open(&work);
    let source_dir = scratch("dupes-src");
    let bytes = noisy_jpeg(64, 64, 5);
    let a = candidate(&source_dir, "a.jpg", &bytes);
    let copy = candidate(&source_dir, "copy-of-a.jpg", &bytes);
    let other = candidate(&source_dir, "other.jpg", &noisy_jpeg(64, 64, 6));
    let report = run(&session, &work, &[a.clone(), copy, other], &Options::default());
    assert_eq!(report.uploaded.len(), 2, "a and other");
    assert_eq!(report.duplicates, vec!["copy-of-a.jpg".to_owned()]);

    // Later, the same picture again: the backup already holds it.
    let session = open(&work);
    assert!(known_hashes(&session).contains(&sha_of(&bytes)), "after a reload the library knows it");
    let before = names_in(&work);
    let again = run(&session, &work, &[a], &Options::default());
    assert!(again.uploaded.is_empty() && again.failed.is_empty());
    assert_eq!(again.duplicates, vec!["a.jpg".to_owned()]);
    assert_eq!(names_in(&work), before, "nothing was written");
}

#[test]
fn stopping_before_or_during_leaves_nothing_behind() {
    let work = backup_copy("cancel");
    let session = open(&work);
    let before = names_in(&work);
    let source_dir = scratch("cancel-src");
    let file = candidate(&source_dir, "big.jpg", &noisy_jpeg(260, 200, 11));
    let options = Options { album: String::new(), chunk_size: 4096, part_bytes: 4 * 4096 };

    // Before it starts.
    let mut known = known_hashes(&session);
    let stopped = AtomicBool::new(true);
    let report = run_with(&session, &FolderSink(work.clone()), std::slice::from_ref(&file), &options, &mut known, &stopped, &|_| {});
    assert!(report.cancelled && report.uploaded.is_empty());
    assert_eq!(report.skipped, 1);
    assert_eq!(names_in(&work), before);

    // After the first part has been placed, while the second is being encrypted.
    let cancel = AtomicBool::new(false);
    let mut known = known_hashes(&session);
    let report = run_with(&session, &FolderSink(work.clone()), &[file], &options, &mut known, &cancel, &|p| {
        if p.step == Step::Encrypting && p.part == 1 {
            cancel.store(true, Ordering::Relaxed);
        }
    });
    assert!(report.cancelled, "{report:?}");
    assert!(report.uploaded.is_empty() && report.failed.is_empty(), "{report:?}");
    assert_eq!(names_in(&work), before, "the part that was already placed is taken back, and no unfinished file stays");
}

/// A destination that gives up on the n-th part.
struct Flaky {
    inner: FolderSink,
    fail_on: usize,
    sent: AtomicUsize,
    undo_fails: bool,
}

impl PartSink for Flaky {
    fn scratch_dir(&self) -> PathBuf {
        self.inner.scratch_dir()
    }

    fn send(&self, path: &Path, name: &str, cancel: &AtomicBool, progress: &(dyn Fn(u64) + Send + Sync)) -> cloudgallery_app::error::Res<Sent> {
        if self.sent.fetch_add(1, Ordering::SeqCst) + 1 == self.fail_on {
            return Err(cloudgallery_app::error::AppError::msg("the connection dropped"));
        }
        self.inner.send(path, name, cancel, progress)
    }

    fn undo(&self, sent: &[Sent]) -> cloudgallery_app::error::Res<()> {
        if self.undo_fails {
            return Err(cloudgallery_app::error::AppError::msg("the chat refused"));
        }
        self.inner.undo(sent)
    }
}

#[test]
fn a_part_that_cannot_be_sent_takes_the_earlier_parts_back_and_the_next_file_still_goes() {
    let work = backup_copy("flaky");
    let session = open(&work);
    let before = names_in(&work);
    let source_dir = scratch("flaky-src");
    let big = candidate(&source_dir, "big.jpg", &noisy_jpeg(260, 200, 21));
    let small = candidate(&source_dir, "small.jpg", &noisy_jpeg(16, 16, 22));
    let options = Options { album: String::new(), chunk_size: 4096, part_bytes: 4 * 4096 };
    let sink = Flaky { inner: FolderSink(work.clone()), fail_on: 3, sent: AtomicUsize::new(0), undo_fails: false };

    let mut known = known_hashes(&session);
    let report = run_with(&session, &sink, &[big, small], &Options { chunk_size: 4096, part_bytes: 4 * 4096, ..options }, &mut known, &AtomicBool::new(false), &|_| {});
    assert_eq!(report.failed.len(), 1, "{report:?}");
    assert_eq!(report.failed[0].0, "big.jpg");
    assert!(report.failed[0].1.contains("the connection dropped"));
    assert_eq!(report.uploaded.len(), 1, "the small file after it was uploaded");
    assert_eq!(report.uploaded[0].name, "small.jpg");
    let after = names_in(&work);
    let added: Vec<_> = after.difference(&before).collect();
    assert_eq!(added.len(), 1, "only the small file's single part remains: {added:?}");
    assert!(added[0].starts_with(&format!("ptg_{}_", report.uploaded[0].object_id)));
}

#[test]
fn when_taking_parts_back_fails_the_person_is_told() {
    let work = backup_copy("undo");
    let session = open(&work);
    let source_dir = scratch("undo-src");
    let big = candidate(&source_dir, "big.jpg", &noisy_jpeg(260, 200, 31));
    let options = Options { album: String::new(), chunk_size: 4096, part_bytes: 4 * 4096 };
    let sink = Flaky { inner: FolderSink(work.clone()), fail_on: 3, sent: AtomicUsize::new(0), undo_fails: true };
    let mut known = known_hashes(&session);
    let report = run_with(&session, &sink, &[big], &options, &mut known, &AtomicBool::new(false), &|_| {});
    assert_eq!(report.failed.len(), 1);
    let reason = &report.failed[0].1;
    assert!(reason.contains("the connection dropped") && reason.contains("could not be taken back"), "{reason}");
}

#[test]
fn a_video_is_uploaded_with_its_length_and_a_preview() {
    let clip = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("..").join("target").join("demo-media").join("clip.mp4");
    if !clip.exists() {
        eprintln!("skipped: {} is not there", clip.display());
        return;
    }
    let work = backup_copy("video");
    let session = open(&work);
    let original = std::fs::read(&clip).unwrap();
    let file = upload::classify(&clip).unwrap();
    assert_eq!(file.kind, MediaKind::Video);
    let report = run(&session, &work, &[file], &Options::default());
    assert!(report.failed.is_empty(), "{:?}", report.failed);
    let found = find_new(&session);
    assert_eq!(found.len(), 1);
    let item = &found[0];
    assert_eq!(item.kind(), MediaKind::Video);
    assert!(item.object.metadata.duration_ms > 0, "the length of the video is stored");
    assert!(item.object.metadata.width > 0 && item.object.metadata.height > 0);
    assert!(item.object.preview.is_some(), "the first picture of the video is stored as its preview");
    assert_eq!(save_back(&session, &Arc::new(found.into_iter().next().unwrap()), "video-back"), original);
}

#[test]
fn an_album_name_travels_with_the_file() {
    let work = backup_copy("album");
    let session = open(&work);
    let source_dir = scratch("album-src");
    let file = candidate(&source_dir, "x.jpg", &noisy_jpeg(32, 32, 41));
    let options = Options { album: "  From my PC ".into(), ..Options::default() };
    let report = run(&session, &work, &[file], &options);
    assert!(report.failed.is_empty(), "{:?}", report.failed);
    let found = find_new(&session);
    assert_eq!(found[0].object.metadata.album_name, "From my PC");
}

#[test]
fn choosing_files_and_folders_sorts_the_usable_from_the_rest() {
    let dir = scratch("gather");
    std::fs::create_dir_all(dir.join("trip").join("day2")).unwrap();
    std::fs::write(dir.join("trip").join("a.JPG"), noisy_jpeg(8, 8, 1)).unwrap();
    std::fs::write(dir.join("trip").join("notes.txt"), b"hello").unwrap();
    std::fs::write(dir.join("trip").join("day2").join("b.mp4"), b"not really a video").unwrap();
    std::fs::write(dir.join("trip").join("empty.jpg"), b"").unwrap();
    std::fs::write(dir.join("single.png"), b"png-ish").unwrap();
    std::fs::write(dir.join("readme.md"), b"x").unwrap();

    let (files, rejected) = upload::gather(&[dir.join("trip"), dir.join("single.png"), dir.join("readme.md"), dir.join("trip").join("a.JPG"), dir.join("gone.jpg")]);
    let names: Vec<&str> = files.iter().map(|f| f.name.as_str()).collect();
    assert_eq!(names, vec!["a.JPG", "b.mp4", "single.png"], "folders are searched, a file named twice counts once");
    assert_eq!(files[0].mime, "image/jpeg");
    assert_eq!(files[1].kind, MediaKind::Video);
    let rejected: Vec<&str> = rejected.iter().map(|(n, _)| n.as_str()).collect();
    assert_eq!(rejected, vec!["readme.md", "gone.jpg"], "a file chosen by itself that cannot be used is listed; stray files inside folders are not");
    assert!(upload::classify(&dir.join("trip").join("empty.jpg")).unwrap_err().contains("empty"));
}

#[test]
fn leftovers_of_an_interrupted_upload_are_cleared_but_other_files_are_not() {
    let dir = scratch("leftovers");
    let ours = format!("ptg_{}_0_{}.ptg.partial", "ab".repeat(16), "cd".repeat(8));
    std::fs::write(dir.join(&ours), b"half").unwrap();
    std::fs::write(dir.join("holiday.jpg.partial"), b"someone else's").unwrap();
    std::fs::write(dir.join("keep.ptg"), b"x").unwrap();
    upload::remove_leftovers(&dir);
    let left = names_in(&dir);
    assert!(!left.contains(&ours));
    assert!(left.contains("holiday.jpg.partial") && left.contains("keep.ptg"));
}
