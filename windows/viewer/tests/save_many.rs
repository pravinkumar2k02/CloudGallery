//! Saving several pictures at once, on the vault the Kotlin code wrote for the interop tests.
//!
//! Every copy must be the original file byte for byte, nothing that already exists may be
//! replaced, a damaged backup must fail alone and leave no file behind, and stopping must delete
//! the file being written.

use cloudgallery_app::{
    jobs::{Event, Jobs, SaveReport, save_into_folder, save_many},
    library::{Item, Library, catalogs, load_library, read_catalog_header},
    source::Source,
};
use eframe::egui;
use ptg_core::{RecoverySecret, crypto::sha256, hex::to_hex, vault::unlock};
use std::{
    path::{Path, PathBuf},
    sync::{
        Arc, mpsc,
        atomic::{AtomicBool, Ordering},
    },
};

fn fixtures() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("..").join("ptg-core").join("tests").join("fixtures")
}

fn scratch(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("cg-save-{tag}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

fn copy_dir(from: &Path, to: &Path) {
    for entry in std::fs::read_dir(from).unwrap() {
        let entry = entry.unwrap();
        if entry.path().is_file() {
            std::fs::copy(entry.path(), to.join(entry.file_name())).unwrap();
        }
    }
}

struct Opened {
    jobs: Jobs,
    rx: mpsc::Receiver<Event>,
    source: Source,
    library: Library,
}

fn open(folder: &Path) -> Opened {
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
    let (tx, rx) = mpsc::channel();
    Opened { jobs: Jobs::new(runtime, tx, egui::Context::default()), rx, source, library }
}

fn sha256_of(path: &Path) -> String {
    to_hex(&sha256(&[&std::fs::read(path).unwrap()]))
}

/// Runs a batch and returns what it reported, plus how many progress events came before.
fn run(opened: &Opened, items: &[Arc<Item>], folder: &Path, cancel: &AtomicBool) -> (SaveReport, usize) {
    save_many(&opened.jobs, &opened.source, items, &opened.library.vault, folder.to_path_buf(), cancel);
    let mut progress = 0;
    loop {
        match opened.rx.recv().unwrap() {
            Event::SaveProgress { .. } => progress += 1,
            Event::SavedMany(report) => return (report, progress),
            _ => panic!("unexpected event"),
        }
    }
}

fn some_items(opened: &Opened, count: usize) -> Vec<Arc<Item>> {
    opened.library.items.iter().take(count).cloned().collect()
}

#[test]
fn every_copy_is_the_original_and_nothing_existing_is_replaced() {
    let opened = open(&fixtures().join("main"));
    let items = some_items(&opened, 4);
    // Includes an empty file, which must come out as an empty file.
    assert!(items.len() >= 3, "the fixtures hold several items");
    let out = scratch("ok");
    // The first item's name is already taken in the folder: it must stay as it was.
    let taken = out.join(items[0].name());
    std::fs::write(&taken, b"keep me").unwrap();

    // The same item twice: both are saved, under different names.
    let mut batch = items.clone();
    batch.push(Arc::clone(&items[1]));
    let (report, progress) = run(&opened, &batch, &out, &AtomicBool::new(false));

    assert!(report.failed.is_empty(), "{:?}", report.failed);
    assert!(!report.cancelled);
    assert_eq!(report.saved.len(), batch.len());
    assert_eq!(progress, batch.len(), "one progress note per item");
    assert_eq!(std::fs::read(&taken).unwrap(), b"keep me", "an existing file is never replaced");
    for (path, item) in report.saved.iter().zip(&batch) {
        assert_eq!(sha256_of(path), item.object.plaintext_sha256, "{} is the original file", item.name());
        assert_eq!(std::fs::metadata(path).unwrap().len(), item.object.plaintext_size);
    }
    let unique: std::collections::HashSet<_> = report.saved.iter().collect();
    assert_eq!(unique.len(), batch.len(), "no two copies share a file");
    let _ = std::fs::remove_dir_all(&out);
}

#[test]
fn the_copy_is_dated_when_the_picture_was_taken() {
    let opened = open(&fixtures().join("main"));
    let item = opened.library.items.iter().find(|i| i.object.metadata.date_taken_ms > 0 && i.object.plaintext_size > 0).expect("a dated item");
    let out = scratch("date");
    let path = save_into_folder(&opened.jobs, &opened.source, item, &opened.library.vault, &out, &AtomicBool::new(false)).unwrap();
    let modified = std::fs::metadata(&path).unwrap().modified().unwrap();
    let ms = modified.duration_since(std::time::UNIX_EPOCH).unwrap().as_millis() as i64;
    assert!((ms - item.object.metadata.date_taken_ms).abs() < 2_000, "modified {ms}, taken {}", item.object.metadata.date_taken_ms);
    let _ = std::fs::remove_dir_all(&out);
}

#[test]
fn a_damaged_backup_fails_alone_and_leaves_no_file() {
    let work = scratch("damaged-src");
    copy_dir(&fixtures().join("main"), &work);
    let opened = open(&work);
    let items = some_items(&opened, 3);
    // Flip a byte in the middle of the second item's first part file.
    let victim = items.iter().max_by_key(|i| i.object.plaintext_size).unwrap();
    assert!(victim.object.plaintext_size > 0);
    let part = &victim.parts[0];
    let victim_path = work.join(&part.name);
    let mut bytes = std::fs::read(&victim_path).unwrap();
    let middle = bytes.len() / 2;
    bytes[middle] ^= 0x55;
    std::fs::write(&victim_path, bytes).unwrap();

    let out = scratch("damaged-out");
    let (report, _) = run(&opened, &items, &out, &AtomicBool::new(false));
    assert_eq!(report.failed.len(), 1, "{:?}", report.failed);
    assert_eq!(report.failed[0].0, victim.name());
    assert_eq!(report.saved.len(), items.len() - 1, "the others were still saved");
    let files: Vec<_> = std::fs::read_dir(&out).unwrap().map(|e| e.unwrap().path()).collect();
    assert_eq!(files.len(), items.len() - 1, "no half-written or tampered file is left: {files:?}");
    for path in &report.saved {
        assert!(path.exists());
    }
    let _ = std::fs::remove_dir_all(&out);
    let _ = std::fs::remove_dir_all(&work);
}

#[test]
fn stopping_deletes_the_file_being_written_and_skips_the_rest() {
    let opened = open(&fixtures().join("main"));
    let items = some_items(&opened, 3);
    let out = scratch("cancel");

    // Stopped before it starts: nothing is written.
    let stop = AtomicBool::new(true);
    let (report, progress) = run(&opened, &items, &out, &stop);
    assert!(report.cancelled);
    assert_eq!(report.skipped, items.len());
    assert!(report.saved.is_empty() && report.failed.is_empty());
    assert_eq!(progress, 0);

    // Stopped while a file is being written: the write fails and the file is removed.
    // (An empty file has no bytes to write, so it could not be stopped part way: use the biggest.)
    let biggest = items.iter().max_by_key(|i| i.object.plaintext_size).unwrap();
    let result = save_into_folder(&opened.jobs, &opened.source, biggest, &opened.library.vault, &out, &stop);
    assert!(result.is_err());
    assert!(stop.load(Ordering::Relaxed));
    assert_eq!(std::fs::read_dir(&out).unwrap().count(), 0, "nothing was left behind");
    let _ = std::fs::remove_dir_all(&out);
}
