//! What a gallery card gets for its thumbnail, on the vault the Kotlin code wrote for the interop tests.
//!
//! A card with no picture must say why. With no stored preview the app makes one from the file
//! itself; if that cannot be done the answer is final, and if the file could not be read at all
//! it is worth trying again.

use cloudgallery_app::{
    jobs::{Event, Jobs, ThumbOutcome, generate_thumbnail, load_thumbnail, photo_thumbnail},
    library::{Item, catalogs, load_library, read_catalog_header},
    source::Source,
};
use eframe::egui;
use ptg_core::{RecoverySecret, vault::unlock};
use std::{
    path::{Path, PathBuf},
    sync::{Arc, mpsc},
};

fn fixtures() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("..").join("ptg-core").join("tests").join("fixtures")
}

fn copy_dir(from: &Path, to: &Path) {
    std::fs::create_dir_all(to).unwrap();
    for entry in std::fs::read_dir(from).unwrap() {
        let entry = entry.unwrap();
        std::fs::copy(entry.path(), to.join(entry.file_name())).unwrap();
    }
}

struct Opened {
    jobs: Jobs,
    rx: mpsc::Receiver<Event>,
    source: Source,
    library: cloudgallery_app::library::Library,
    previews: std::collections::HashMap<String, bool>,
}

fn open(folder: &Path) -> Opened {
    let manifest: serde_json::Value = serde_json::from_slice(&std::fs::read(fixtures().join("manifest.json")).unwrap()).unwrap();
    let vault = manifest["vaults"].as_array().unwrap().iter().find(|v| v["name"] == "main").unwrap();
    let passphrase: String =
        vault["passphraseCodePoints"].as_array().unwrap().iter().map(|c| char::from_u32(c.as_u64().unwrap() as u32).unwrap()).collect();
    let previews = vault["objects"]
        .as_array()
        .unwrap()
        .iter()
        .map(|o| (o["objectId"].as_str().unwrap().to_owned(), o["hasPreview"].as_bool().unwrap()))
        .collect();

    let runtime = Arc::new(tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build().unwrap());
    let source = Source::Folder(folder.to_path_buf());
    let entries = runtime.block_on(source.scan(false, |_| {})).unwrap();
    let found = catalogs(&entries);
    let header = read_catalog_header(&source, &found[0], runtime.handle()).unwrap().header;
    let key = unlock(&header.vault_id, &header.key_slots, &RecoverySecret::Passphrase(passphrase)).unwrap();
    let library = load_library(&source, &entries, &key, runtime.handle(), |_| {}).unwrap();
    let (tx, rx) = mpsc::channel();
    Opened { jobs: Jobs::new(runtime, tx, egui::Context::default()), rx, source, library, previews }
}

fn outcome_of(opened: &Opened, item: &Arc<Item>) -> ThumbOutcome {
    load_thumbnail(&opened.jobs, &opened.source, item, &opened.library.vault, None);
    match opened.rx.recv().unwrap() {
        Event::Thumb { id, outcome, generated } => {
            assert_eq!(id, item.id);
            assert!(!generated, "reading a stored preview is not generating one");
            outcome
        }
        _ => panic!("expected a thumbnail event"),
    }
}

fn generated_outcome_of(opened: &Opened, item: &Arc<Item>) -> ThumbOutcome {
    generate_thumbnail(&opened.jobs, &opened.source, item, &opened.library.vault, None);
    match opened.rx.recv().unwrap() {
        Event::Thumb { id, outcome, generated } => {
            assert_eq!(id, item.id);
            assert!(generated);
            outcome
        }
        _ => panic!("expected a thumbnail event"),
    }
}

#[test]
fn a_stored_preview_gives_a_picture_and_its_absence_leads_to_making_one() {
    let opened = open(&fixtures().join("main"));
    assert!(!opened.library.items.is_empty());
    let (mut with, mut without) = (0, 0);
    for item in &opened.library.items {
        let item = Arc::new(item.clone());
        let expected = opened.previews[&item.id];
        match outcome_of(&opened, &item) {
            ThumbOutcome::Ready(image) => {
                assert!(expected, "{} has no preview but got a picture", item.name());
                let [w, h] = image.resolution();
                assert!(w > 0 && h > 0);
                with += 1;
            }
            ThumbOutcome::Generate => {
                assert!(!expected, "{} has a preview but the app wants to make one", item.name());
                // The fixtures' bytes are not real pictures or videos, so making one fails for good,
                // and says so (it is not a read error, which would be retried).
                match generated_outcome_of(&opened, &item) {
                    ThumbOutcome::Final(reason) => assert!(!reason.is_empty()),
                    ThumbOutcome::Ready(_) => panic!("{}: fixture bytes cannot make a picture", item.name()),
                    ThumbOutcome::Retry(reason) => panic!("{}: a readable file must not ask for a retry ({reason})", item.name()),
                    ThumbOutcome::Generate => panic!("generating cannot ask to generate"),
                }
                without += 1;
            }
            ThumbOutcome::Final(reason) => panic!("{}: {reason}", item.name()),
            ThumbOutcome::Retry(reason) => panic!("{}: a readable file must not ask for a retry ({reason})", item.name()),
        }
    }
    assert!(with > 0 && without > 0, "the fixtures cover both cases (with {with}, without {without})");
}

#[test]
fn an_unreadable_file_asks_for_another_try_instead_of_giving_up() {
    let work = std::env::temp_dir().join(format!("cg-thumb-retry-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    copy_dir(&fixtures().join("main"), &work);
    let opened = open(&work);
    let with_preview = opened.library.items.iter().find(|i| opened.previews[&i.id]).expect("an item with a preview");
    let item = Arc::new(with_preview.clone());
    assert!(matches!(outcome_of(&opened, &item), ThumbOutcome::Ready(_)));

    // The file goes away (as a dropped connection or a busy Telegram would look): no verdict, try again.
    for entry in std::fs::read_dir(&work).unwrap() {
        let path = entry.unwrap().path();
        if path.file_name().unwrap().to_string_lossy().starts_with(&format!("ptg_{}_0_", item.id)) {
            std::fs::remove_file(path).unwrap();
        }
    }
    match outcome_of(&opened, &item) {
        ThumbOutcome::Retry(reason) => assert!(!reason.is_empty()),
        ThumbOutcome::Ready(_) => panic!("the file is gone, yet a picture came back"),
        ThumbOutcome::Final(reason) => panic!("a read failure must not be final: {reason}"),
        ThumbOutcome::Generate => panic!("an unreadable file has no verdict about previews"),
    }
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn a_photo_becomes_a_small_picture_and_a_non_picture_is_a_final_no() {
    use image::{ImageEncoder, codecs::jpeg::JpegEncoder};
    let mut pixels = Vec::new();
    for y in 0..600u32 {
        for x in 0..800u32 {
            pixels.extend_from_slice(&[(x / 4) as u8, (y / 3) as u8, 128]);
        }
    }
    let mut jpeg = Vec::new();
    JpegEncoder::new(&mut jpeg).write_image(&pixels, 800, 600, image::ExtendedColorType::Rgb8).unwrap();

    let thumbnail = photo_thumbnail(&jpeg).expect("a thumbnail from a photo");
    assert!(thumbnail.len() < 20 * 1024, "small enough to cache by the thousand ({} bytes)", thumbnail.len());
    let back = image::load_from_memory(&thumbnail).unwrap();
    assert_eq!((back.width(), back.height()), (256, 192), "aspect ratio kept");

    let refusal = photo_thumbnail(b"this is not a picture").expect_err("not a picture");
    assert!(refusal.contains("Save copy"), "tells what to do instead: {refusal}");
}
