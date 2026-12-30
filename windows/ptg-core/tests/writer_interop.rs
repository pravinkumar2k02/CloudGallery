//! Parts written by this crate must open with the phone's Kotlin code, which is what makes an
//! upload from the PC readable on the phone.
//!
//! `writes_the_rust_fixtures_when_asked` (run it with `--ignored`) writes a handful of objects
//! into `tests/fixtures/rust-written/` using the key of the Kotlin `main` fixture vault. They are
//! checked in. The Kotlin test `RustWrittenFixtureTest` in `core-crypto` opens exactly these bytes
//! on every run, and so does the other test here, so a change to the writer that the phone cannot
//! read (or a change to the reader that breaks old files) fails a build.
//!
//! ```text
//! cargo test -p ptg-core --test writer_interop -- --ignored
//! ```

use ptg_core::{
    MediaKind, RecoverySecret, VaultKey,
    catalog::{CatalogObject, EmbeddedPreview, MediaMetadata},
    container::{ContainerType, ExpectedPart, SealedHeader, decrypt_part},
    crypto::sha256,
    hex::to_hex,
    naming,
    vault::{KeySlot, unlock},
    writer::{ObjectPlan, fingerprint, write_part},
};
use serde_json::{Value, json};
use std::path::{Path, PathBuf};

fn fixtures() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests").join("fixtures")
}

fn out_dir() -> PathBuf {
    fixtures().join("rust-written")
}

/// The key and slots of the Kotlin `main` fixture vault (test secrets only).
fn main_vault() -> (VaultKey, Vec<KeySlot>) {
    let manifest: Value = serde_json::from_slice(&std::fs::read(fixtures().join("manifest.json")).unwrap()).unwrap();
    let entry = manifest["vaults"].as_array().unwrap().iter().find(|v| v["name"] == "main").unwrap();
    let passphrase: String =
        entry["passphraseCodePoints"].as_array().unwrap().iter().map(|c| char::from_u32(c.as_u64().unwrap() as u32).unwrap()).collect();
    let dir = fixtures().join("main");
    let mut parts: Vec<_> = std::fs::read_dir(&dir).unwrap().map(|e| e.unwrap().path()).filter(|p| p.file_name().unwrap().to_string_lossy().starts_with("ptg_")).collect();
    parts.sort();
    let header = SealedHeader::parse(&std::fs::read(&parts[0]).unwrap()).unwrap().header;
    let key = unlock(&header.vault_id, &header.key_slots, &RecoverySecret::Passphrase(passphrase)).unwrap();
    (key, header.key_slots)
}

struct Spec {
    label: &'static str,
    name: &'static str,
    kind: MediaKind,
    bytes: Vec<u8>,
    chunk: u32,
    part: u64,
    preview: bool,
}

fn specs() -> Vec<Spec> {
    // A real (small) JPEG from the Kotlin fixtures serves as picture and as preview.
    let jpeg = std::fs::read(fixtures().join("main").join("photo-v1.bin")).unwrap();
    let noise = |length: usize, seed: usize| -> Vec<u8> { (0..length).map(|i| ((i * 131 + seed) ^ (i >> 7)) as u8).collect() };
    vec![
        Spec { label: "photo-small", name: "small.jpg", kind: MediaKind::Photo, bytes: jpeg.clone(), chunk: 4096, part: 8192, preview: true },
        Spec { label: "photo-three-parts", name: "three parts \u{1F4F7}.jpg", kind: MediaKind::Photo, bytes: noise(20_000, 1), chunk: 4096, part: 8192, preview: true },
        Spec { label: "video-five-parts", name: "clip.mp4", kind: MediaKind::Video, bytes: noise(70_001, 2), chunk: 4096, part: 16_384, preview: false },
        Spec { label: "empty", name: "empty.png", kind: MediaKind::Photo, bytes: Vec::new(), chunk: 4096, part: 8192, preview: false },
        Spec { label: "exact-part", name: "exact.jpg", kind: MediaKind::Photo, bytes: noise(8192, 3), chunk: 4096, part: 8192, preview: true },
        Spec { label: "huge-nominal-part", name: "nominal.jpg", kind: MediaKind::Photo, bytes: noise(5000, 4), chunk: 4096, part: 1 << 30, preview: true },
    ]
}

fn preview_of(jpeg: &[u8]) -> EmbeddedPreview {
    EmbeddedPreview::of(jpeg, 64, 48).expect("a small JPEG")
}

#[test]
#[ignore = "writes the checked-in fixtures; run with --ignored when the writer's output is meant to change"]
fn writes_the_rust_fixtures_when_asked() {
    let (key, slots) = main_vault();
    let dir = out_dir();
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    let preview_jpeg = std::fs::read(fixtures().join("main").join("photo-v1.bin")).unwrap();
    let mut objects = Vec::new();
    for spec in specs() {
        let print = fingerprint(&spec.bytes[..], spec.part, |_| true).unwrap();
        let metadata = MediaMetadata {
            display_name: spec.name.to_owned(),
            mime_type: if spec.kind == MediaKind::Photo { "image/jpeg".into() } else { "video/mp4".into() },
            album_name: "From the PC".into(),
            date_taken_ms: 1_750_000_000_000,
            date_modified_ms: 1_750_000_001_000,
            width: 640,
            height: 480,
            duration_ms: if spec.kind == MediaKind::Video { 3000 } else { 0 },
            ..MediaMetadata::default()
        };
        let preview = spec.preview.then(|| preview_of(&preview_jpeg));
        let plan = ObjectPlan::new(spec.kind, print, spec.chunk, spec.part, metadata, preview, 1_750_000_002_000).unwrap();
        let mut names = Vec::new();
        for index in 0..plan.part_count() {
            let part = plan.spec(index).unwrap();
            let mut source = &spec.bytes[part.part_offset() as usize..];
            let mut file = Vec::new();
            write_part(&part, &key, &slots, &plan.part_metadata(index).unwrap(), &mut source, &mut file, plan.segment_sha256(index), |_| true).unwrap();
            let attempt: [u8; 8] = sha256(&[spec.label.as_bytes(), &index.to_be_bytes()])[..8].try_into().unwrap();
            let name = naming::media_file_name(&plan.object_id_hex(), index, &to_hex(&attempt));
            std::fs::write(dir.join(&name), file).unwrap();
            names.push(name);
        }
        std::fs::write(dir.join(format!("{}.bin", spec.label)), &spec.bytes).unwrap();
        objects.push(json!({
            "label": spec.label,
            "objectId": plan.object_id_hex(),
            "kind": if spec.kind == MediaKind::Photo { "PHOTO" } else { "VIDEO" },
            "displayName": spec.name,
            "albumName": "From the PC",
            "size": spec.bytes.len(),
            "sha256": to_hex(&plan.fingerprint.sha256),
            "chunkSize": spec.chunk,
            "partPlaintextSize": spec.part,
            "partCount": plan.part_count(),
            "hasPreview": spec.preview,
            "plaintext": format!("{}.bin", spec.label),
            "parts": names,
        }));
    }
    let manifest = json!({
        "note": "Written by writer_interop.rs in ptg-core. Uses the key of the Kotlin `main` fixture vault. Test data only.",
        "format": 1,
        "vault": "main",
        "objects": objects,
    });
    std::fs::write(dir.join("manifest.json"), serde_json::to_string_pretty(&manifest).unwrap() + "\n").unwrap();
}

fn read(dir: &Path, name: &str) -> Vec<u8> {
    std::fs::read(dir.join(name)).unwrap()
}

#[test]
fn the_checked_in_rust_written_files_open_with_this_reader() {
    let dir = out_dir();
    if !dir.join("manifest.json").is_file() {
        eprintln!("no rust-written fixtures in this checkout; skipping");
        return;
    }
    let (key, slots) = main_vault();
    let manifest: Value = serde_json::from_slice(&read(&dir, "manifest.json")).unwrap();
    let objects = manifest["objects"].as_array().unwrap();
    assert!(objects.len() >= 5);
    for object in objects {
        let id = object["objectId"].as_str().unwrap();
        let expected = read(&dir, object["plaintext"].as_str().unwrap());
        let mut restored = Vec::new();
        let names: Vec<&str> = object["parts"].as_array().unwrap().iter().map(|p| p.as_str().unwrap()).collect();
        assert_eq!(names.len() as u64, object["partCount"].as_u64().unwrap());
        for (index, name) in names.iter().enumerate() {
            assert!(matches!(naming::parse(name), Some(naming::Parsed::MediaPart { part_index, .. }) if part_index as usize == index), "{name}");
            let bytes = read(&dir, name);
            let sealed = SealedHeader::parse(&bytes).unwrap();
            assert_eq!(sealed.header.key_slots.len(), slots.len(), "the vault's key slots travel in every part");
            let expect = ExpectedPart { object_id: sealed.header.object_id, part_index: index as u32, container_type: ContainerType::MediaPart };
            let opened = decrypt_part(&bytes[..], &key, &mut restored, Some(&expect)).unwrap();
            let described = CatalogObject::decode_from_part(&opened.metadata).unwrap();
            assert!(described.is_structurally_valid());
            assert_eq!(described.object_id, id);
            assert_eq!(described.metadata.display_name, object["displayName"].as_str().unwrap());
            assert_eq!(described.preview.is_some(), index == 0 && object["hasPreview"].as_bool().unwrap(), "only the first part carries the preview");
            if let Some(preview) = &described.preview {
                assert!(preview.decode().is_some());
            }
        }
        assert_eq!(restored, expected, "{}", object["label"]);
        assert_eq!(to_hex(&sha256(&[&restored])), object["sha256"].as_str().unwrap());
    }
}
