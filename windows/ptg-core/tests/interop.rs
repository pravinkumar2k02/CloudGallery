//! Opens golden files written by the Kotlin implementation (`InteropFixtureTest` in `core-crypto`)
//! and checks that this reader accepts everything the phone writes and rejects tampering.

use ptg_core::{
    PtgError, RecoverySecret, VaultKey,
    catalog::{Catalog, open_catalog},
    container::SealedHeader,
    object::{FileSource, ObjectReader, ReadAt, describe_prefix},
    recovery_key,
    vault::unlock,
};
use serde::Deserialize;
use std::{
    path::{Path, PathBuf},
    sync::Arc,
};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Manifest {
    vaults: Vec<VaultEntry>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct VaultEntry {
    name: String,
    portable: bool,
    directory: String,
    vault_id: String,
    passphrase_code_points: Vec<u32>,
    recovery_key: Option<String>,
    #[serde(default)]
    catalog: Option<String>,
    #[serde(default)]
    catalog_sequence: Option<i64>,
    objects: Vec<ObjectEntry>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ObjectEntry {
    label: String,
    object_id: String,
    display_name: String,
    size: u64,
    sha256: String,
    has_preview: bool,
    plaintext: String,
    parts: Vec<String>,
}

fn fixtures() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("tests").join("fixtures")
}

fn manifest() -> Manifest {
    serde_json::from_slice(&std::fs::read(fixtures().join("manifest.json")).unwrap()).unwrap()
}

fn vault_entry(name: &str) -> VaultEntry {
    manifest().vaults.into_iter().find(|v| v.name == name).unwrap_or_else(|| panic!("no fixture vault {name}"))
}

fn passphrase(entry: &VaultEntry) -> String {
    entry.passphrase_code_points.iter().map(|c| char::from_u32(*c).unwrap()).collect()
}

fn first_part_header(entry: &VaultEntry) -> SealedHeader {
    let dir = fixtures().join(&entry.directory);
    SealedHeader::parse(&std::fs::read(dir.join(&entry.objects[0].parts[0])).unwrap()).unwrap()
}

fn vault_by_passphrase(entry: &VaultEntry) -> VaultKey {
    let header = first_part_header(entry).header;
    unlock(&header.vault_id, &header.key_slots, &RecoverySecret::Passphrase(passphrase(entry))).unwrap()
}

fn sources(entry: &VaultEntry, object: &ObjectEntry) -> Vec<Arc<dyn ReadAt>> {
    let dir = fixtures().join(&entry.directory);
    object
        .parts
        .iter()
        .map(|p| Arc::new(FileSource::open(&dir.join(p)).unwrap()) as Arc<dyn ReadAt>)
        .collect()
}

fn memory_sources(entry: &VaultEntry, object: &ObjectEntry) -> Vec<Vec<u8>> {
    let dir = fixtures().join(&entry.directory);
    object.parts.iter().map(|p| std::fs::read(dir.join(p)).unwrap()).collect()
}

fn as_sources(parts: &[Vec<u8>]) -> Vec<Arc<dyn ReadAt>> {
    parts.iter().map(|p| Arc::new(p.clone()) as Arc<dyn ReadAt>).collect()
}

fn hex(bytes: &[u8]) -> String {
    ptg_core::hex::to_hex(bytes)
}

fn sha256_hex(bytes: &[u8]) -> String {
    hex(&ptg_core::crypto::sha256(&[bytes]))
}

#[test]
fn passphrase_unlocks_the_main_vault_with_unicode_normalisation() {
    let entry = vault_entry("main");
    let header = first_part_header(&entry).header;
    assert_eq!(hex(&header.vault_id), entry.vault_id);
    assert_eq!(header.key_slots.len(), 2);
    let vault = vault_by_passphrase(&entry);
    assert_eq!(hex(vault.id()), entry.vault_id);

    // The decomposed and the composed spelling of the same passphrase are the same secret.
    let composed: String = passphrase(&entry).replace("e\u{301}", "\u{e9}");
    assert_ne!(composed, passphrase(&entry));
    unlock(&header.vault_id, &header.key_slots, &RecoverySecret::Passphrase(composed)).unwrap();
}

#[test]
fn recovery_key_unlocks_the_same_vault() {
    let entry = vault_entry("main");
    let header = first_part_header(&entry).header;
    let text = entry.recovery_key.clone().unwrap();
    let key = recovery_key::parse(&text).expect("valid recovery key");
    let by_key = unlock(&header.vault_id, &header.key_slots, &RecoverySecret::Key(key)).unwrap();
    assert_eq!(by_key.export_master_key(), vault_by_passphrase(&entry).export_master_key());

    // Sloppy typing: lower case, spaces, O for 0.
    let sloppy = text.to_lowercase().replace('-', " ").replace('0', "o");
    assert_eq!(recovery_key::parse(&sloppy), Some(key));

    let mut wrong = key;
    wrong[0] ^= 1;
    assert!(matches!(
        unlock(&header.vault_id, &header.key_slots, &RecoverySecret::Key(wrong)),
        Err(PtgError::WrongSecret)
    ));
}

#[test]
fn wrong_passphrase_is_rejected() {
    let entry = vault_entry("main");
    let header = first_part_header(&entry).header;
    let result = unlock(&header.vault_id, &header.key_slots, &RecoverySecret::Passphrase("not it".into()));
    assert!(matches!(result, Err(PtgError::WrongSecret)));
}

#[test]
fn argon2_lanes_and_cost_parameters_are_honoured() {
    let entry = vault_entry("lanes");
    let slot = &first_part_header(&entry).header.key_slots[0];
    assert_eq!(slot.kdf.parallelism, 2);
    assert_eq!(slot.kdf.iterations, 3);
    let vault = vault_by_passphrase(&entry);
    let object = &entry.objects[0];
    let reader = ObjectReader::open(sources(&entry, object), &vault).unwrap();
    assert_eq!(sha256_hex(&reader.read_all().unwrap()), object.sha256);
}

#[test]
fn device_bound_backups_are_reported_as_not_portable() {
    let entry = vault_entry("bound");
    assert!(!entry.portable);
    let header = first_part_header(&entry).header;
    assert!(header.key_slots.is_empty());
    let result = unlock(&header.vault_id, &header.key_slots, &RecoverySecret::Passphrase("anything".into()));
    assert!(matches!(result, Err(PtgError::NoPortableKey)));
}

fn open_main_catalog() -> (VaultEntry, VaultKey, Catalog) {
    let entry = vault_entry("main");
    let vault = vault_by_passphrase(&entry);
    let bytes = std::fs::read(fixtures().join(&entry.directory).join(entry.catalog.as_ref().unwrap())).unwrap();
    let opened = open_catalog(&bytes, &vault).unwrap();
    assert_eq!(opened.header.key_slots.len(), 2, "catalog headers carry the key slots too");
    (entry, vault, opened.catalog)
}

#[test]
fn catalog_opens_and_the_library_hides_replaced_and_deleted_items() {
    let (entry, _vault, catalog) = open_main_catalog();
    assert_eq!(catalog.sequence, entry.catalog_sequence.unwrap());
    assert_eq!(hex(&ptg_core::hex::from_hex(&catalog.vault_id).unwrap()), entry.vault_id);

    let shown: Vec<&str> = catalog.library().iter().map(|o| o.metadata.display_name.as_str()).collect();
    assert!(!shown.contains(&"IMG_0001.jpg"), "photo-v1 was replaced by photo-v2: {shown:?}");
    assert!(shown.contains(&"IMG_0001_edit.jpg"));
    assert!(shown.contains(&"VID_0002.mp4"));
    assert!(shown.contains(&"empty.jpg"));
    assert!(catalog.tombstones.iter().any(|t| catalog.objects.iter().any(|o| o.object_id == t.object_id)
        || !t.object_id.is_empty()));
    // Newest first.
    let times: Vec<i64> = catalog.library().iter().map(|o| o.taken_ms()).collect();
    assert!(times.windows(2).all(|w| w[0] >= w[1]), "not sorted newest first: {times:?}");
}

#[test]
fn every_catalog_object_matches_its_manifest_entry() {
    let (entry, _vault, catalog) = open_main_catalog();
    for expected in &entry.objects {
        let object = catalog
            .objects
            .iter()
            .find(|o| o.object_id == expected.object_id)
            .unwrap_or_else(|| panic!("{} missing from the catalog", expected.label));
        assert_eq!(object.metadata.display_name, expected.display_name);
        assert_eq!(object.plaintext_size, expected.size);
        assert_eq!(object.plaintext_sha256, expected.sha256);
        assert_eq!(object.parts.len(), expected.parts.len());
        assert!(object.has_all_parts());
        assert!(object.preview.is_none(), "previews live only in part headers, never in a catalog");
        for (part, file) in object.parts.iter().zip(&expected.parts) {
            assert_eq!(&part.file_name, file);
            assert_eq!(part.ciphertext_size as u64, std::fs::metadata(fixtures().join("main").join(file)).unwrap().len());
            let bytes = std::fs::read(fixtures().join("main").join(file)).unwrap();
            assert_eq!(part.ciphertext_sha256, sha256_hex(&bytes), "ciphertext hash of {file}");
        }
    }
}

#[test]
fn catalog_with_a_different_vault_key_is_rejected() {
    let entry = vault_entry("main");
    let other = vault_by_passphrase(&vault_entry("lanes"));
    let bytes = std::fs::read(fixtures().join(&entry.directory).join(entry.catalog.as_ref().unwrap())).unwrap();
    assert!(open_catalog(&bytes, &other).is_err());
}

#[test]
fn every_object_decrypts_to_exactly_the_original_bytes() {
    for name in ["main", "lanes"] {
        let entry = vault_entry(name);
        let vault = vault_by_passphrase(&entry);
        for object in &entry.objects {
            let original = std::fs::read(fixtures().join(&entry.directory).join(&object.plaintext)).unwrap();
            assert_eq!(sha256_hex(&original), object.sha256, "fixture {} is consistent", object.label);
            let reader = ObjectReader::open(sources(&entry, object), &vault).unwrap();
            assert_eq!(reader.size(), object.size, "{}", object.label);
            assert_eq!(reader.description().metadata.display_name, object.display_name);
            assert_eq!(reader.read_all().unwrap(), original, "{}", object.label);

            let mut verified = Vec::new();
            reader.decrypt_all(&mut verified).unwrap();
            assert_eq!(verified, original, "full verification of {}", object.label);
            assert_eq!(reader.preview_jpeg().is_some(), object.has_preview, "{}", object.label);
            if let Some(jpeg) = reader.preview_jpeg() {
                assert!(jpeg.starts_with(&[0xFF, 0xD8, 0xFF]));
            }
        }
    }
}

#[test]
fn random_reads_cross_chunk_and_part_boundaries() {
    let entry = vault_entry("main");
    let vault = vault_by_passphrase(&entry);
    let object = entry.objects.iter().find(|o| o.label == "video-1").unwrap();
    assert_eq!(object.parts.len(), 3);
    let original = std::fs::read(fixtures().join("main").join(&object.plaintext)).unwrap();
    let reader = ObjectReader::open(sources(&entry, object), &vault).unwrap();

    // Chunks are 4096 bytes and parts 8192 bytes, so these straddle both.
    for (offset, length) in [(0usize, 1usize), (4095, 2), (8191, 2), (8190, 5000), (1, 19999), (19990, 100), (12288, 4096)] {
        let mut buffer = vec![0u8; length];
        let read = reader.read_at(offset as u64, &mut buffer).unwrap();
        let expected = &original[offset..(offset + length).min(original.len())];
        assert_eq!(&buffer[..read], expected, "offset {offset} length {length}");
        assert_eq!(read, expected.len());
    }
    let mut buffer = [0u8; 8];
    assert_eq!(reader.read_at(20000, &mut buffer).unwrap(), 0);
    assert_eq!(reader.read_at(1 << 40, &mut buffer).unwrap(), 0);

    // Backwards and repeated access (exercises the chunk cache).
    for offset in (0..original.len()).rev().step_by(1500) {
        let mut one = [0u8; 700];
        let read = reader.read_at(offset as u64, &mut one).unwrap();
        assert_eq!(&one[..read], &original[offset..offset + read]);
    }
}

#[test]
fn the_header_prefix_alone_reveals_name_and_thumbnail() {
    let entry = vault_entry("main");
    let vault = vault_by_passphrase(&entry);
    let object = entry.objects.iter().find(|o| o.label == "photo-v1").unwrap();
    let bytes = std::fs::read(fixtures().join("main").join(&object.parts[0])).unwrap();
    let needed = ptg_core::container::required_prefix_length(&bytes).unwrap().unwrap();
    assert!(needed < bytes.len());
    assert_eq!(ptg_core::container::required_prefix_length(&bytes[..10]).unwrap(), None);
    let described = describe_prefix(&bytes[..needed], &vault).unwrap();
    assert_eq!(described.object.metadata.display_name, object.display_name);
    assert!(described.preview_jpeg().is_some());
    assert!(describe_prefix(&bytes[..needed - 1], &vault).is_err(), "a cut-off prefix must not parse");
}

#[test]
fn flipping_any_single_byte_is_detected() {
    let entry = vault_entry("main");
    let vault = vault_by_passphrase(&entry);
    let object = entry.objects.iter().find(|o| o.label == "photo-v1").unwrap();
    let original = memory_sources(&entry, object);
    let part = &original[0];
    let data_offset = SealedHeader::parse(part).unwrap().data_offset as usize;
    // Every byte of the header, of the chunk records and of the trailer; the padded metadata block
    // in between is sampled (each of its bytes is covered by the same single GCM tag).
    let len = part.len();
    let positions = (0..len).filter(|p| {
        let chunk_record = 8 + 12 + 4096 + 16;
        let in_chunks = *p >= data_offset;
        *p < 400
            || (!in_chunks && (*p >= data_offset - 200 || p % 53 == 0))
            // Chunk framing (index, length, nonce) and the trailer at every byte, ciphertext sampled.
            || (in_chunks && ((p - data_offset) % chunk_record < 40 || len - p <= 48 || p % 13 == 0))
    });
    let mut undetected = Vec::new();
    for position in positions {
        let mut parts = original.clone();
        parts[0][position] ^= 0x01;
        let outcome = ObjectReader::open(as_sources(&parts), &vault).and_then(|reader| {
            let mut sink = Vec::new();
            reader.decrypt_all(&mut sink)
        });
        if outcome.is_ok() {
            undetected.push(position);
        }
    }
    assert!(undetected.is_empty(), "single-bit changes at these offsets went unnoticed: {undetected:?}");
}

#[test]
fn truncation_extension_and_swapped_parts_are_rejected() {
    let entry = vault_entry("main");
    let vault = vault_by_passphrase(&entry);
    let video = entry.objects.iter().find(|o| o.label == "video-1").unwrap();
    let good = memory_sources(&entry, video);
    assert!(ObjectReader::open(as_sources(&good), &vault).is_ok());

    for cut in [1usize, 40, 100, 1000] {
        let mut parts = good.clone();
        let len = parts[2].len();
        parts[2].truncate(len - cut);
        assert!(ObjectReader::open(as_sources(&parts), &vault).is_err(), "cut {cut}");
    }
    let mut longer = good.clone();
    longer[1].push(0);
    assert!(ObjectReader::open(as_sources(&longer), &vault).is_err());

    let mut missing_last = good.clone();
    missing_last.pop();
    assert!(ObjectReader::open(as_sources(&missing_last), &vault).is_err());

    let mut swapped = good.clone();
    swapped.swap(1, 2);
    assert!(ObjectReader::open(as_sources(&swapped), &vault).is_err());

    // A valid part of another object in the middle.
    let photo = entry.objects.iter().find(|o| o.label == "photo-v1").unwrap();
    let mut foreign = good.clone();
    foreign[1] = memory_sources(&entry, photo).remove(0);
    assert!(ObjectReader::open(as_sources(&foreign), &vault).is_err());
}

#[test]
fn a_lying_chunk_order_cannot_pass_random_access_either() {
    let entry = vault_entry("main");
    let vault = vault_by_passphrase(&entry);
    let object = entry.objects.iter().find(|o| o.label == "photo-v2").unwrap(); // 5474 bytes, 2 chunks
    let mut parts = memory_sources(&entry, object);
    let header = SealedHeader::parse(&parts[0]).unwrap();
    let start = header.data_offset as usize;
    let record = 8 + 12 + 4096 + 16;
    let (first, rest) = parts[0][start..].split_at_mut(record);
    // Swap the first chunk's ciphertext with the second's tag-sized prefix: same length impossible,
    // so instead overwrite the second record's index field with the first's.
    rest[..4].copy_from_slice(&first[..4]);
    let reader = ObjectReader::open(as_sources(&parts), &vault).unwrap();
    assert!(reader.read_all().is_err());
}

#[test]
fn the_wrong_vault_cannot_open_an_object() {
    let main = vault_entry("main");
    let lanes_vault = vault_by_passphrase(&vault_entry("lanes"));
    let object = &main.objects[0];
    assert!(ObjectReader::open(sources(&main, object), &lanes_vault).is_err());
}
