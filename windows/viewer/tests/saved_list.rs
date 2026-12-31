//! The saved file list opens the gallery without reading any file of the backup, on the demo vault.
//! Skipped when the demo vault has not been built.

use cloudgallery_app::{
    config::DataDir,
    library::{Library, Reading, catalogs, load_library_keeping, read_catalog_header},
    saved::{self, Saver},
    source::Source,
};
use ptg_core::{RecoverySecret, vault::unlock};
use std::{
    fs,
    path::{Path, PathBuf},
};

fn demo() -> Option<(PathBuf, serde_json::Value)> {
    let root = std::env::var_os("CLOUDGALLERY_DEMO")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("..").join("target").join("demo-vault"));
    let manifest = fs::read(root.join("manifest.json")).ok()?;
    Some((root, serde_json::from_slice(&manifest).ok()?))
}

fn copy(from: &Path, to: &Path) {
    fs::create_dir_all(to).unwrap();
    for entry in fs::read_dir(from).unwrap().flatten() {
        let target = to.join(entry.file_name());
        if entry.file_type().unwrap().is_dir() {
            copy(&entry.path(), &target);
        } else {
            fs::copy(entry.path(), target).unwrap();
        }
    }
}

type Shown = (Vec<(String, usize, bool)>, Vec<(String, usize)>, usize, usize, i64);

/// Everything the window draws from a library.
fn shown(library: &Library) -> Shown {
    (
        library.items.iter().map(|i| (i.id.clone(), i.parts.len(), i.listed)).collect(),
        library.albums.iter().map(|a| (a.name.clone(), a.object_ids.len())).collect(),
        library.unlisted,
        library.missing,
        library.catalog_sequence,
    )
}

#[test]
fn a_saved_list_gives_the_same_gallery_with_every_backup_file_gone() {
    let Some((root, manifest)) = demo() else {
        eprintln!("demo vault not built; skipping");
        return;
    };
    let scratch = std::env::temp_dir().join(format!("cg-saved-list-{}", std::process::id()));
    let _ = fs::remove_dir_all(&scratch);
    let backup = scratch.join("backup");
    copy(&root.join("vault"), &backup);

    let runtime = tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build().unwrap();
    let handle = runtime.handle();
    let source = Source::Folder(backup.clone());
    let entries = runtime.block_on(source.scan(false, |_| {})).unwrap();

    let newest = catalogs(&entries).remove(0);
    let header = read_catalog_header(&source, &newest, handle).unwrap().header;
    let passphrase = manifest["passphrase"].as_str().unwrap().to_owned();
    let vault = unlock(&header.vault_id, &header.key_slots, &RecoverySecret::Passphrase(passphrase)).unwrap();

    // Nothing kept yet: there is nothing to open from.
    assert!(load_library_keeping(&source, &entries, &vault, handle, Reading::KeptOnly, |_| {}).is_err());

    let (first, files) = load_library_keeping(&source, &entries, &vault, handle, Reading::Everything, |_| {}).unwrap();
    // Only the catalog in use stays in the list (the demo vault has an older one too), so what is
    // saved does not grow with every index the phone writes.
    assert_eq!(catalogs(&entries).len(), 2);
    assert_eq!(catalogs(&files).iter().map(|c| c.sequence).collect::<Vec<_>>(), [12]);
    assert_eq!(files.iter().filter(|f| f.kept().is_some()).count(), 3, "the catalog and the two newer uploads");
    let data = DataDir::at(scratch.join("data"));
    let saver = Saver::default();
    saver.save(saver.ticket(), &data, 0, &files).unwrap();
    fs::remove_dir_all(&backup).unwrap();

    let restored = saved::load(&data, 0).unwrap();
    assert_eq!(restored.len(), files.len());
    let kept = catalogs(&restored).into_iter().find(|c| c.entry.kept().is_some()).unwrap();
    let again_header = read_catalog_header(&source, &kept, handle).unwrap().header;
    assert_eq!(again_header.vault_id, header.vault_id);
    assert_eq!(again_header.key_slots.len(), header.key_slots.len());

    let (again, _) = load_library_keeping(&source, &restored, &vault, handle, Reading::KeptOnly, |_| {}).unwrap();
    assert_eq!(shown(&again), shown(&first));
    assert_eq!(again.unlisted, 2, "the uploads newer than the catalog are there too, from their kept headers");
    let _ = fs::remove_dir_all(scratch);
}
