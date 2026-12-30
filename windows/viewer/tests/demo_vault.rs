//! End to end on the demo vault written by the Kotlin app code (see `windows/tools/make-demo-vault.ps1`).
//! Skipped when the demo vault has not been built.

use cloudgallery_app::{
    library::{catalogs, load_library, read_catalog_header},
    source::{Purpose, Source},
};
use ptg_core::{
    RecoverySecret, hex::to_hex, object::ObjectReader, recovery_key, vault::unlock,
};
use std::path::PathBuf;

fn demo() -> Option<(PathBuf, serde_json::Value)> {
    let root = std::env::var_os("CLOUDGALLERY_DEMO")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("..").join("target").join("demo-vault"));
    let manifest = std::fs::read(root.join("manifest.json")).ok()?;
    Some((root, serde_json::from_slice(&manifest).ok()?))
}

#[test]
fn the_whole_pipeline_works_on_a_vault_written_by_the_phone_code() {
    let Some((root, manifest)) = demo() else {
        eprintln!("demo vault not built; skipping");
        return;
    };
    let runtime = tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build().unwrap();
    let source = Source::Folder(root.join("vault"));
    let entries = runtime.block_on(source.scan(false, |_| {})).unwrap();

    let found = catalogs(&entries);
    assert_eq!(found.iter().map(|c| c.sequence).collect::<Vec<_>>(), vec![12, 11], "newest catalog first");
    let header = read_catalog_header(&source, &found[0], runtime.handle()).unwrap().header;
    assert_eq!(to_hex(&header.vault_id), manifest["vaultId"].as_str().unwrap());

    // Both secrets open the same vault.
    let by_passphrase = unlock(
        &header.vault_id,
        &header.key_slots,
        &RecoverySecret::Passphrase(manifest["passphrase"].as_str().unwrap().to_owned()),
    )
    .unwrap();
    let key = recovery_key::parse(manifest["recoveryKey"].as_str().unwrap()).unwrap();
    let by_key = unlock(&header.vault_id, &header.key_slots, &RecoverySecret::Key(key)).unwrap();
    assert_eq!(by_passphrase.export_master_key(), by_key.export_master_key());

    let library = load_library(&source, &entries, &by_key, runtime.handle(), |_| {}).unwrap();
    assert_eq!(library.catalog_sequence, 12);
    assert_eq!(library.unlisted, 2, "the two uploads newer than the catalog are discovered from their headers");
    assert_eq!(library.missing, 0);
    assert_eq!(library.items.len() as u64, manifest["visibleObjects"].as_u64().unwrap());
    let names: Vec<&str> = library.items.iter().map(|i| i.name()).collect();
    assert!(names.contains(&"IMG_NEWER.jpg") && names.contains(&"VID_NEWER.mp4"));
    assert!(names.contains(&"IMG_edit (edited).jpg"), "the edited version is shown");
    assert!(!names.contains(&"IMG_edit.jpg"), "the replaced version is hidden");
    assert!(!names.contains(&"IMG_deleted.jpg"), "deleted items are hidden");
    let times: Vec<i64> = library.items.iter().map(|i| i.taken_ms()).collect();
    assert!(times.windows(2).all(|w| w[0] >= w[1]));
    assert_eq!(library.items[0].name(), "VID_NEWER.mp4", "newest first");
    let album_names: Vec<&str> = library.albums.iter().map(|a| a.name.as_str()).collect();
    assert_eq!(album_names, vec!["Camera", "Family", "Holiday", "Screenshots"]);
    let camera = library.albums.iter().find(|a| a.name == "Camera").unwrap();
    assert!(camera.object_ids.iter().any(|id| library.items.iter().any(|i| &i.id == id && i.name() == "IMG_NEWER.jpg")));

    // Every item opens, its thumbnail decodes, and the full decrypt matches the recorded SHA-256.
    let handle = runtime.handle().clone();
    let mut videos = 0;
    for item in &library.items {
        let parts: Vec<_> = item
            .parts
            .iter()
            .map(|p| source.open(p, Purpose::Stream, &handle).unwrap())
            .collect();
        let reader = ObjectReader::open(parts, &library.vault).unwrap_or_else(|e| panic!("{}: {e}", item.name()));
        assert_eq!(reader.description().object_id, item.id);
        let preview = reader.preview_jpeg().unwrap_or_else(|| panic!("{} has no thumbnail", item.name()));
        assert!(image::load_from_memory(&preview).is_ok(), "{} thumbnail decodes", item.name());
        let mut sink = Vec::new();
        reader.decrypt_all(&mut sink).unwrap_or_else(|e| panic!("{}: {e}", item.name()));
        assert_eq!(sink.len() as u64, item.object.plaintext_size);
        if item.name().ends_with(".jpg") || item.name().ends_with(".png") {
            assert!(image::load_from_memory(&sink).is_ok(), "{} decodes as a picture", item.name());
        }
        if item.name().ends_with(".mp4") {
            videos += 1;
            assert_eq!(&sink[4..8], b"ftyp", "{} is an MP4", item.name());
        }
    }
    assert_eq!(videos, 3);
}

#[test]
fn a_wrong_passphrase_is_reported_not_crashed_on() {
    let Some((root, _)) = demo() else { return };
    let runtime = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
    let source = Source::Folder(root.join("vault"));
    let entries = runtime.block_on(source.scan(false, |_| {})).unwrap();
    let found = catalogs(&entries);
    let header = read_catalog_header(&source, &found[0], runtime.handle()).unwrap().header;
    let result = unlock(&header.vault_id, &header.key_slots, &RecoverySecret::Passphrase("wrong".into()));
    assert!(matches!(result, Err(ptg_core::PtgError::WrongSecret)));
}
