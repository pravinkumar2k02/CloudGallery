//! Uploads that arrive while the gallery is open, on the vault the Kotlin code wrote for the
//! interop tests: they must appear without reloading, a half-uploaded object must wait for its
//! remaining parts, and nothing may be read twice for no reason.

use cloudgallery_app::{
    library::{Library, catalogs, check_for_new, load_library, read_catalog_header},
    source::{FileEntry, Source},
};
use ptg_core::{RecoverySecret, vault::unlock};
use std::{
    collections::HashMap,
    path::{Path, PathBuf},
};
use tokio::runtime::Runtime;

fn fixtures() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("..").join("ptg-core").join("tests").join("fixtures")
}

fn passphrase() -> String {
    let manifest: serde_json::Value = serde_json::from_slice(&std::fs::read(fixtures().join("manifest.json")).unwrap()).unwrap();
    let vault = manifest["vaults"].as_array().unwrap().iter().find(|v| v["name"] == "main").unwrap();
    vault["passphraseCodePoints"].as_array().unwrap().iter().map(|c| char::from_u32(c.as_u64().unwrap() as u32).unwrap()).collect()
}

struct Session {
    runtime: Runtime,
    source: Source,
    library: Library,
    entries: Vec<FileEntry>,
}

fn open(folder: &Path) -> Session {
    let runtime = tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build().unwrap();
    let source = Source::Folder(folder.to_path_buf());
    let entries = runtime.block_on(source.scan(false, |_| {})).unwrap();
    let found = catalogs(&entries);
    let header = read_catalog_header(&source, &found[0], runtime.handle()).unwrap().header;
    let key = unlock(&header.vault_id, &header.key_slots, &RecoverySecret::Passphrase(passphrase())).unwrap();
    let library = load_library(&source, &entries, &key, runtime.handle(), |_| {}).unwrap();
    Session { runtime, source, library, entries }
}

/// The files of `object_id` (all its parts), as (file name, from, to) for hiding and restoring.
fn part_files(folder: &Path, object_id: &str) -> Vec<String> {
    let mut names: Vec<String> = std::fs::read_dir(folder)
        .unwrap()
        .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
        .filter(|n| n.starts_with(&format!("ptg_{object_id}_")))
        .collect();
    names.sort();
    names
}

fn scratch(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("cg-live-{tag}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

fn restore(name: &str, to: &Path) {
    std::fs::copy(fixtures().join("main").join(name), to.join(name)).unwrap();
}

/// A catalog with no part files in the folder, so everything it lists looks like it is still to come.
fn folder_without(object_id: &str, tag: &str) -> (PathBuf, Vec<String>) {
    let work = scratch(tag);
    for entry in std::fs::read_dir(fixtures().join("main")).unwrap() {
        let entry = entry.unwrap();
        let name = entry.file_name().to_string_lossy().into_owned();
        if !name.starts_with(&format!("ptg_{object_id}_")) && entry.path().is_file() {
            std::fs::copy(entry.path(), work.join(&name)).unwrap();
        }
    }
    (work.clone(), part_files(&fixtures().join("main"), object_id))
}

fn busiest_object() -> (String, usize) {
    // The object with the most parts is the best test of a half-finished upload.
    let dir = fixtures().join("main");
    let mut counts: HashMap<String, usize> = HashMap::new();
    for entry in std::fs::read_dir(&dir).unwrap() {
        let name = entry.unwrap().file_name().to_string_lossy().into_owned();
        if let Some(rest) = name.strip_prefix("ptg_")
            && let Some((id, _)) = rest.split_once('_')
        {
            *counts.entry(id.to_owned()).or_default() += 1;
        }
    }
    counts.into_iter().max_by_key(|(id, n)| (*n, id.clone())).unwrap()
}

#[test]
fn an_upload_that_arrives_while_open_is_added_once_and_in_order() {
    let (id, parts) = busiest_object();
    assert!(parts >= 3, "the fixtures hold a multi-part object");
    let baseline_missing = open(&fixtures().join("main")).library.missing;
    let (work, files) = folder_without(&id, "arrive");
    let mut session = open(&work);
    let before: Vec<String> = session.library.items.iter().map(|i| i.id.clone()).collect();
    assert!(!before.contains(&id), "the object is not there yet");
    assert_eq!(session.library.missing, baseline_missing + 1, "the catalog lists it, but its files are not here");

    // Nothing new yet: no items, and the files are not read again and again.
    let nothing = check_for_new(&session.source, &session.library, session.runtime.handle(), &session.entries, &HashMap::new()).unwrap();
    assert!(nothing.items.is_empty() && nothing.new_entries.is_empty());

    // The upload lands.
    for name in &files {
        restore(name, &work);
    }
    let update = check_for_new(&session.source, &session.library, session.runtime.handle(), &session.entries, &HashMap::new()).unwrap();
    assert_eq!(update.new_entries.len(), files.len());
    assert_eq!(update.items.len(), 1);
    assert_eq!(update.items[0].id, id);
    assert!(!update.items[0].listed, "found from its header, not from the catalog");

    let merged = session.library.with_new_items(update.items.clone());
    assert_eq!(merged.items.len(), before.len() + 1);
    assert_eq!(merged.unlisted, session.library.unlisted + 1);
    let times: Vec<i64> = merged.items.iter().map(|i| i.taken_ms()).collect();
    assert!(times.windows(2).all(|w| w[0] >= w[1]), "still newest first");
    // Adding the same item again changes nothing.
    assert_eq!(merged.with_new_items(update.items).items.len(), merged.items.len());

    // The next look, with the app's bookkeeping, finds nothing more.
    session.entries.extend(update.new_entries);
    let again = check_for_new(&session.source, &merged, session.runtime.handle(), &session.entries, &HashMap::new()).unwrap();
    assert!(again.items.is_empty() && again.new_entries.is_empty());
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn a_half_uploaded_object_waits_for_its_remaining_parts() {
    let (id, parts) = busiest_object();
    let (work, files) = folder_without(&id, "partial");
    let session = open(&work);

    // Only the first part has arrived.
    restore(&files[0], &work);
    let mut known: Vec<FileEntry> = session.entries.clone();
    let mut attempted: HashMap<String, usize> = HashMap::new();
    let first = check_for_new(&session.source, &session.library, session.runtime.handle(), &known, &attempted).unwrap();
    assert!(first.items.is_empty(), "an object with parts missing cannot be shown yet");
    assert_eq!(first.attempted, vec![(id.clone(), 1)]);
    known.extend(first.new_entries);
    attempted.extend(first.attempted);

    // Looking again with nothing new does not read that header again.
    let idle = check_for_new(&session.source, &session.library, session.runtime.handle(), &known, &attempted).unwrap();
    assert!(idle.items.is_empty() && idle.attempted.is_empty(), "no repeat work while nothing changed");

    // The rest arrives: now it is complete and appears.
    for name in &files[1..] {
        restore(name, &work);
    }
    let last = check_for_new(&session.source, &session.library, session.runtime.handle(), &known, &attempted).unwrap();
    assert_eq!(last.items.len(), 1, "all {parts} parts are here now");
    assert_eq!(last.items[0].parts.len(), parts);
    let _ = std::fs::remove_dir_all(work);
}
