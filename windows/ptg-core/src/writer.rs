//! Writes new media parts in the version 1 `.ptg` layout, byte-compatible with the phone's
//! `ContainerWriter`, so that a photo or video added from the PC opens on the phone and the other
//! way round.
//!
//! An object is written in two passes. The first ([`fingerprint`]) reads the file to learn its size
//! and SHA-256 (the description in the first part's metadata needs them). The second
//! ([`write_part`], once per part) streams the file through AES-256-GCM one chunk at a time, so
//! memory use does not depend on the size of the video. A fresh random data key and fresh random
//! nonces are used on every call; writing a part again after a failure never repeats a key and
//! nonce pair.

use crate::{
    Result,
    catalog::{CatalogObject, EmbeddedPreview, MediaKind, MediaMetadata},
    container::{
        Category, ContainerHeader, ContainerType, MAX_CHUNK_BYTES, MAX_KEY_SLOTS, MAX_METADATA_BYTES,
        MIN_CHUNK_BYTES, TRAILER_MAGIC, chunk_aad, chunk_length, total_chunks,
    },
    crypto::{Gcm, HmacSha256, KEY_BYTES, NONCE_BYTES, TAG_BYTES, hkdf_sha256, sha256},
    error::PtgError,
    hex::to_hex,
    vault::{ID_BYTES, KeySlot, VaultKey, WRAPPED_BYTES},
};
use sha2::{Digest, Sha256};
use std::io::{ErrorKind, Read, Write};
use zeroize::Zeroizing;

/// The phone's chunk size.
pub const DEFAULT_CHUNK_BYTES: u32 = 1024 * 1024;
/// The phone's preferred part size: small enough to resend little after an interruption, and far
/// below what Telegram accepts for one file.
pub const PREFERRED_PART_BYTES: u64 = 256 * 1024 * 1024;

/// The nominal plaintext size of every part but the last: whole chunks, as close to `preferred` as
/// possible without going over (but never less than one chunk).
pub fn plan_part_size(chunk_size: u32, preferred: u64) -> u64 {
    (preferred / u64::from(chunk_size)).max(1) * u64::from(chunk_size)
}

/// One part of one object.
#[derive(Clone, Copy, Debug)]
pub struct PartSpec {
    category: Category,
    object_id: [u8; ID_BYTES],
    part_index: u32,
    total_plaintext_size: u64,
    part_plaintext_size: u64,
    chunk_size: u32,
}

impl PartSpec {
    /// Checks that the numbers describe a container the phone (and this program) can read.
    pub fn new(
        category: Category,
        object_id: [u8; ID_BYTES],
        part_index: u32,
        total_plaintext_size: u64,
        part_plaintext_size: u64,
        chunk_size: u32,
    ) -> Result<Self> {
        let sizes_fit = (MIN_CHUNK_BYTES..=MAX_CHUNK_BYTES).contains(&chunk_size)
            && part_plaintext_size > 0
            && part_plaintext_size.is_multiple_of(u64::from(chunk_size))
            && category != Category::Catalog
            && total_plaintext_size <= i32::MAX as u64 * u64::from(chunk_size);
        if !sizes_fit {
            return Err(PtgError::Corrupted);
        }
        let spec = Self { category, object_id, part_index, total_plaintext_size, part_plaintext_size, chunk_size };
        if u64::from(part_index) >= u64::from(spec.part_count()) || u64::from(spec.part_count()) > i32::MAX as u64 {
            return Err(PtgError::Corrupted);
        }
        Ok(spec)
    }

    /// Number of parts of the whole object (an empty file is one part holding one empty chunk).
    pub fn part_count(&self) -> u32 {
        if self.total_plaintext_size == 0 {
            1
        } else {
            self.total_plaintext_size.div_ceil(self.part_plaintext_size).try_into().unwrap_or(u32::MAX)
        }
    }

    /// Where this part starts in the original file.
    pub fn part_offset(&self) -> u64 {
        u64::from(self.part_index) * self.part_plaintext_size
    }

    /// How many bytes of the original file this part holds.
    pub fn part_length(&self) -> u64 {
        self.part_plaintext_size.min(self.total_plaintext_size - self.part_offset())
    }
}

/// What writing a part produced.
#[derive(Clone, Debug)]
pub struct WrittenPart {
    /// Size of the container, which is what Telegram reports for the uploaded file.
    pub ciphertext_size: u64,
    /// SHA-256 of the container.
    pub ciphertext_sha256: [u8; 32],
    /// SHA-256 of the part's plaintext.
    pub plaintext_sha256: [u8; 32],
}

/// Passes bytes on while counting them and feeding a hash.
struct Hashing<W> {
    inner: W,
    hash: Sha256,
    count: u64,
}

impl<W: Write> Write for Hashing<W> {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        let written = self.inner.write(buf)?;
        self.hash.update(&buf[..written]);
        self.count += written as u64;
        Ok(written)
    }

    fn flush(&mut self) -> std::io::Result<()> {
        self.inner.flush()
    }
}

/// A fresh random suffix (16 hex digits) for a part's file name, see [`crate::naming::media_file_name`].
pub fn new_attempt_id() -> Result<String> {
    let mut bytes = [0u8; 8];
    getrandom::fill(&mut bytes).map_err(|_| PtgError::Corrupted)?;
    Ok(to_hex(&bytes))
}

/// Reads exactly `buffer.len()` bytes; a source that ends early has changed since it was measured.
fn read_full<R: Read>(source: &mut R, buffer: &mut [u8]) -> Result<()> {
    source.read_exact(buffer).map_err(|e| if e.kind() == ErrorKind::UnexpectedEof { PtgError::SourceChanged } else { PtgError::Io(e) })
}

/// Encrypts one part of an object into `sink`.
///
/// * `source` is positioned at [`PartSpec::part_offset`] of the original file.
/// * `metadata` is the object description for this part (see [`ObjectPlan::part_metadata`]).
/// * `expected_plaintext_sha256` is the hash this part had when the file was fingerprinted; if the
///   file changed since, nothing valid is produced and the caller must discard the output.
/// * `progress` is told how many plaintext bytes are done before each chunk; returning `false`
///   stops with [`PtgError::Cancelled`].
#[allow(clippy::too_many_arguments)] // each argument is a distinct input of one operation; a wrapper struct would only rename them
pub fn write_part<R: Read, W: Write>(
    spec: &PartSpec,
    vault: &VaultKey,
    key_slots: &[KeySlot],
    metadata: &[u8],
    source: &mut R,
    sink: &mut W,
    expected_plaintext_sha256: Option<&[u8; 32]>,
    mut progress: impl FnMut(u64) -> bool,
) -> Result<WrittenPart> {
    if metadata.len() + TAG_BYTES > MAX_METADATA_BYTES || key_slots.len() > MAX_KEY_SLOTS {
        return Err(PtgError::Corrupted);
    }
    let mut data_key = Zeroizing::new([0u8; KEY_BYTES]);
    getrandom::fill(data_key.as_mut_slice()).map_err(|_| PtgError::Corrupted)?;
    let content = Gcm::new(&*hkdf_sha256(&*data_key, b"ptg/v1/content", &[]))?;
    let metadata_key = Gcm::new(&*hkdf_sha256(&*data_key, b"ptg/v1/metadata", &[]))?;
    let integrity_key = hkdf_sha256(&*data_key, b"ptg/v1/integrity", &[]);

    let part_chunks = u32::try_from(total_chunks(spec.part_length(), spec.chunk_size)).map_err(|_| PtgError::Corrupted)?;
    let mut header = ContainerHeader {
        container_type: ContainerType::MediaPart,
        category: spec.category,
        vault_id: *vault.id(),
        object_id: spec.object_id,
        part_index: spec.part_index,
        part_count: spec.part_count(),
        chunk_size: spec.chunk_size,
        total_chunks: u32::try_from(total_chunks(spec.total_plaintext_size, spec.chunk_size)).map_err(|_| PtgError::Corrupted)?,
        first_chunk: u32::try_from(spec.part_offset() / u64::from(spec.chunk_size)).map_err(|_| PtgError::Corrupted)?,
        part_chunk_count: part_chunks,
        total_plaintext_size: spec.total_plaintext_size,
        key_slots: key_slots.to_vec(),
        data_key_nonce: [0; NONCE_BYTES],
        wrapped_data_key: [0; WRAPPED_BYTES],
    };
    // The data key is wrapped under the vault key and bound to exactly this part.
    let wrapped = Gcm::new(&*vault.data_key_wrapping_key())?.seal(&*data_key, &header.data_key_aad())?;
    header.data_key_nonce.copy_from_slice(&wrapped[..NONCE_BYTES]);
    header.wrapped_data_key.copy_from_slice(&wrapped[NONCE_BYTES..]);
    let header_bytes = header.encode()?;

    let sealed_metadata = metadata_key.seal(metadata, &sha256(&[&header_bytes]))?;
    let (metadata_nonce, metadata_ciphertext) = sealed_metadata.split_at(NONCE_BYTES);
    let metadata_length = (metadata_ciphertext.len() as u32).to_be_bytes();
    let binding_hash = sha256(&[&header_bytes, metadata_nonce, &metadata_length, metadata_ciphertext]);

    let mut out = Hashing { inner: sink, hash: Sha256::new(), count: 0 };
    out.write_all(&header_bytes)?;
    out.write_all(metadata_nonce)?;
    out.write_all(&metadata_length)?;
    out.write_all(metadata_ciphertext)?;

    let mut integrity = HmacSha256::new(&*integrity_key);
    integrity.update(&binding_hash);
    integrity.update(&part_chunks.to_be_bytes());

    let mut plain_hash = Sha256::new();
    let mut buffer = Zeroizing::new(vec![0u8; spec.chunk_size as usize]);
    let mut done = 0u64;
    for offset in 0..part_chunks {
        if !progress(done) {
            return Err(PtgError::Cancelled);
        }
        let index = header.first_chunk + offset;
        let length = chunk_length(index, spec.total_plaintext_size, spec.chunk_size);
        let plain = &mut buffer[..length as usize];
        read_full(source, plain)?;
        plain_hash.update(&*plain);
        // nonce || ciphertext || tag, which is exactly what follows the index and length.
        let sealed = content.seal(plain, &chunk_aad(&binding_hash, &header, index, length))?;
        out.write_all(&index.to_be_bytes())?;
        out.write_all(&length.to_be_bytes())?;
        out.write_all(&sealed)?;
        integrity.update(&sealed[sealed.len() - TAG_BYTES..]);
        done += u64::from(length);
    }
    let plaintext_sha256: [u8; 32] = plain_hash.finalize().into();
    if expected_plaintext_sha256.is_some_and(|expected| *expected != plaintext_sha256) {
        return Err(PtgError::SourceChanged);
    }
    out.write_all(TRAILER_MAGIC)?;
    out.write_all(&part_chunks.to_be_bytes())?;
    out.write_all(&integrity.finalize())?;
    out.flush()?;
    Ok(WrittenPart { ciphertext_size: out.count, ciphertext_sha256: out.hash.finalize().into(), plaintext_sha256 })
}

/// What the first pass over a file learns.
#[derive(Clone, Debug)]
pub struct Fingerprint {
    /// Size of the file.
    pub size: u64,
    /// SHA-256 of the whole file.
    pub sha256: [u8; 32],
    /// SHA-256 of each part's share of the file, to notice a file that changes while it is written.
    pub segments: Vec<[u8; 32]>,
}

/// Reads `source` once, hashing it whole and in parts of `part_plaintext_size` bytes.
/// `progress` is told how many bytes are done; returning `false` stops with [`PtgError::Cancelled`].
pub fn fingerprint<R: Read>(mut source: R, part_plaintext_size: u64, mut progress: impl FnMut(u64) -> bool) -> Result<Fingerprint> {
    assert!(part_plaintext_size > 0);
    let mut whole = Sha256::new();
    let mut segment = Sha256::new();
    let mut segments = Vec::new();
    let mut in_segment = 0u64;
    let mut size = 0u64;
    let mut buffer = vec![0u8; 1024 * 1024];
    loop {
        if !progress(size) {
            return Err(PtgError::Cancelled);
        }
        let want = buffer.len().min((part_plaintext_size - in_segment) as usize);
        let read = loop {
            match source.read(&mut buffer[..want]) {
                Err(e) if e.kind() == ErrorKind::Interrupted => continue,
                other => break other?,
            }
        };
        if read == 0 {
            break;
        }
        whole.update(&buffer[..read]);
        segment.update(&buffer[..read]);
        size += read as u64;
        in_segment += read as u64;
        if in_segment == part_plaintext_size {
            segments.push(std::mem::replace(&mut segment, Sha256::new()).finalize().into());
            in_segment = 0;
        }
    }
    // The last, shorter part (or the single empty part of an empty file).
    if in_segment > 0 || segments.is_empty() {
        segments.push(segment.finalize().into());
    }
    Ok(Fingerprint { size, sha256: whole.finalize().into(), segments })
}

/// Everything about a new object that is fixed before its parts are written.
#[derive(Clone, Debug)]
pub struct ObjectPlan {
    /// Random identifier of the object.
    pub object_id: [u8; ID_BYTES],
    /// Photo or video.
    pub kind: MediaKind,
    /// What the first pass learned about the file.
    pub fingerprint: Fingerprint,
    /// Plaintext chunk size.
    pub chunk_size: u32,
    /// Nominal plaintext size of every part but the last.
    pub part_plaintext_size: u64,
    /// Name, dates, dimensions, album.
    pub metadata: MediaMetadata,
    /// A small thumbnail, stored with the first part.
    pub preview: Option<EmbeddedPreview>,
    /// When the backup was made, in milliseconds.
    pub created_at_ms: i64,
}

impl ObjectPlan {
    /// A plan for a brand-new object with a random id.
    pub fn new(
        kind: MediaKind,
        fingerprint: Fingerprint,
        chunk_size: u32,
        part_plaintext_size: u64,
        metadata: MediaMetadata,
        preview: Option<EmbeddedPreview>,
        created_at_ms: i64,
    ) -> Result<Self> {
        let mut object_id = [0u8; ID_BYTES];
        getrandom::fill(&mut object_id).map_err(|_| PtgError::Corrupted)?;
        let plan = Self {
            object_id,
            kind,
            fingerprint,
            chunk_size,
            part_plaintext_size,
            metadata,
            preview,
            created_at_ms,
        };
        plan.spec(0)?;
        Ok(plan)
    }

    /// The object id as 32 hex digits.
    pub fn object_id_hex(&self) -> String {
        to_hex(&self.object_id)
    }

    fn category(&self) -> Category {
        match self.kind {
            MediaKind::Photo => Category::Photo,
            MediaKind::Video => Category::Video,
        }
    }

    /// Number of parts.
    pub fn part_count(&self) -> u32 {
        self.spec(0).map_or(1, |s| s.part_count())
    }

    /// The layout of part `index`.
    pub fn spec(&self, index: u32) -> Result<PartSpec> {
        PartSpec::new(self.category(), self.object_id, index, self.fingerprint.size, self.part_plaintext_size, self.chunk_size)
    }

    /// The description of the object (without a part list or preview).
    pub fn describe(&self) -> CatalogObject {
        CatalogObject {
            object_id: self.object_id_hex(),
            version: 1,
            previous_object_id: None,
            kind: self.kind,
            plaintext_size: self.fingerprint.size,
            plaintext_sha256: to_hex(&self.fingerprint.sha256),
            chunk_size: self.chunk_size,
            part_plaintext_size: self.part_plaintext_size,
            part_count: self.part_count(),
            metadata: self.metadata.clone(),
            created_at_ms: self.created_at_ms,
            parts: Vec::new(),
            preview: None,
        }
    }

    /// The metadata block of part `index`: the description, and for the first part the thumbnail.
    pub fn part_metadata(&self, index: u32) -> Result<Vec<u8>> {
        let mut object = self.describe();
        if index == 0 {
            object.preview = self.preview.clone();
        }
        object.encode_for_part()
    }

    /// Hash the part's share of the file had in the first pass.
    pub fn segment_sha256(&self, index: u32) -> Option<&[u8; 32]> {
        self.fingerprint.segments.get(index as usize)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        container::{ExpectedPart, decrypt_part},
        crypto::sha256,
        kdf::Argon2Settings,
        vault::SlotType,
    };

    fn vault() -> VaultKey {
        VaultKey::new([7; ID_BYTES], [9; KEY_BYTES])
    }

    fn slot() -> KeySlot {
        KeySlot {
            slot_type: SlotType::RecoveryKey,
            kdf: Argon2Settings::NO_STRETCH,
            salt: vec![1; 16],
            nonce: [2; NONCE_BYTES],
            wrapped_key: [3; WRAPPED_BYTES],
        }
    }

    fn bytes_of(length: usize) -> Vec<u8> {
        (0..length).map(|i| (i * 31 + i / 251) as u8).collect()
    }

    /// Writes every part of `data` with 4 KiB chunks and 8 KiB parts, then reads them back.
    fn round_trip(length: usize) {
        let data = bytes_of(length);
        let part_size = 8192;
        let print = fingerprint(&data[..], part_size, |_| true).unwrap();
        assert_eq!(print.size, length as u64);
        assert_eq!(print.sha256, sha256(&[&data]));
        let metadata = MediaMetadata { display_name: "a.bin".into(), mime_type: "image/jpeg".into(), ..MediaMetadata::default() };
        let plan = ObjectPlan::new(MediaKind::Photo, print, 4096, part_size, metadata, None, 1).unwrap();
        let vault = vault();
        let count = plan.part_count();
        assert_eq!(count as usize, length.div_ceil(8192).max(1), "{length} bytes");
        let mut restored = Vec::new();
        for index in 0..count {
            let spec = plan.spec(index).unwrap();
            let mut source = &data[spec.part_offset() as usize..];
            let mut file = Vec::new();
            let written = write_part(
                &spec,
                &vault,
                &[slot()],
                &plan.part_metadata(index).unwrap(),
                &mut source,
                &mut file,
                plan.segment_sha256(index),
                |_| true,
            )
            .unwrap();
            assert_eq!(written.ciphertext_size, file.len() as u64);
            assert_eq!(written.ciphertext_sha256, sha256(&[&file]));
            let mut plain = Vec::new();
            let expected = ExpectedPart { object_id: plan.object_id, part_index: index, container_type: ContainerType::MediaPart };
            let opened = decrypt_part(&file[..], &vault, &mut plain, Some(&expected)).unwrap();
            assert_eq!(opened.header.part_count, count);
            assert_eq!(opened.header.key_slots.len(), 1);
            let described = CatalogObject::decode_from_part(&opened.metadata).unwrap();
            assert_eq!(described.object_id, plan.object_id_hex());
            assert_eq!(described.plaintext_sha256, to_hex(&sha256(&[&data])));
            assert_eq!(described.metadata.display_name, "a.bin");
            restored.extend_from_slice(&plain);
        }
        assert_eq!(restored, data, "{length} bytes");
    }

    #[test]
    fn every_size_around_the_chunk_and_part_edges_round_trips() {
        for length in [0, 1, 4095, 4096, 4097, 8191, 8192, 8193, 12288, 16384, 20000, 40961] {
            round_trip(length);
        }
    }

    #[test]
    fn a_file_that_changed_since_it_was_measured_is_refused() {
        let data = bytes_of(10_000);
        let print = fingerprint(&data[..], 8192, |_| true).unwrap();
        let plan = ObjectPlan::new(MediaKind::Photo, print, 4096, 8192, MediaMetadata::default(), None, 1).unwrap();
        let spec = plan.spec(0).unwrap();
        let mut changed = data.clone();
        changed[100] ^= 1;
        let result = write_part(&spec, &vault(), &[], &[], &mut &changed[..], &mut Vec::new(), plan.segment_sha256(0), |_| true);
        assert!(matches!(result, Err(PtgError::SourceChanged)));
        // And one that is shorter than it was.
        let short = &data[..5000];
        let result = write_part(&spec, &vault(), &[], &[], &mut &short[..], &mut Vec::new(), plan.segment_sha256(0), |_| true);
        assert!(matches!(result, Err(PtgError::SourceChanged)));
    }

    #[test]
    fn writing_can_be_stopped_and_a_second_write_uses_new_keys() {
        let data = bytes_of(10_000);
        let print = fingerprint(&data[..], 16384, |_| true).unwrap();
        let plan = ObjectPlan::new(MediaKind::Video, print, 4096, 16384, MediaMetadata::default(), None, 1).unwrap();
        let spec = plan.spec(0).unwrap();
        let stopped = write_part(&spec, &vault(), &[], &[], &mut &data[..], &mut Vec::new(), None, |done| done == 0);
        assert!(matches!(stopped, Err(PtgError::Cancelled)));
        let (mut a, mut b) = (Vec::new(), Vec::new());
        write_part(&spec, &vault(), &[], &[], &mut &data[..], &mut a, None, |_| true).unwrap();
        write_part(&spec, &vault(), &[], &[], &mut &data[..], &mut b, None, |_| true).unwrap();
        assert_ne!(a, b, "fresh key and nonces every time");
        assert_eq!(a.len(), b.len());
    }

    #[test]
    fn the_wrong_vault_cannot_open_what_was_written() {
        let data = bytes_of(5000);
        let print = fingerprint(&data[..], 8192, |_| true).unwrap();
        let plan = ObjectPlan::new(MediaKind::Photo, print, 4096, 8192, MediaMetadata::default(), None, 1).unwrap();
        let mut file = Vec::new();
        write_part(&plan.spec(0).unwrap(), &vault(), &[], &[], &mut &data[..], &mut file, None, |_| true).unwrap();
        let other = VaultKey::new([7; ID_BYTES], [10; KEY_BYTES]);
        assert!(decrypt_part(&file[..], &other, &mut Vec::new(), None).is_err());
    }

    #[test]
    fn a_flipped_bit_anywhere_is_detected() {
        let data = bytes_of(9000);
        let print = fingerprint(&data[..], 8192, |_| true).unwrap();
        let plan = ObjectPlan::new(MediaKind::Photo, print, 4096, 8192, MediaMetadata::default(), None, 1).unwrap();
        let mut file = Vec::new();
        write_part(&plan.spec(0).unwrap(), &vault(), &[slot()], b"{}", &mut &data[..], &mut file, None, |_| true).unwrap();
        for at in (0..file.len()).step_by(97) {
            let mut damaged = file.clone();
            damaged[at] ^= 0x10;
            assert!(decrypt_part(&damaged[..], &vault(), &mut Vec::new(), None).is_err(), "byte {at}");
        }
    }

    #[test]
    fn the_preview_is_padded_to_one_length_whatever_the_picture() {
        let small = [0xFF, 0xD8, 0xFF, 0xE0, 1, 2, 3, 4];
        let big = [[0xFF, 0xD8, 0xFF].as_slice(), &vec![5u8; 20_000]].concat();
        let a = EmbeddedPreview::of(&small, 5, 7).unwrap();
        let b = EmbeddedPreview::of(&big, 256, 144).unwrap();
        let length = |p: &EmbeddedPreview| p.jpeg.len() + p.padding.len() + p.width.to_string().len() + p.height.to_string().len();
        assert_eq!(length(&a), length(&b));
        assert_eq!(a.decode().unwrap(), small);
        assert!(EmbeddedPreview::of(&[0; 100], 5, 7).is_none(), "not a JPEG");
        assert!(EmbeddedPreview::of(&vec![0xFF; EmbeddedPreview::MAX_JPEG_BYTES + 1], 5, 7).is_none(), "too big");
    }

    #[test]
    fn part_sizes_are_whole_chunks() {
        assert_eq!(plan_part_size(DEFAULT_CHUNK_BYTES, PREFERRED_PART_BYTES), 256 * 1024 * 1024);
        assert_eq!(plan_part_size(4096, 10_000), 8192);
        assert_eq!(plan_part_size(4096, 1), 4096, "never below one chunk");
        assert!(PartSpec::new(Category::Photo, [0; 16], 0, 10, 5000, 4096).is_err(), "not a whole number of chunks");
        assert!(PartSpec::new(Category::Photo, [0; 16], 1, 10, 4096, 4096).is_err(), "no such part");
        assert!(PartSpec::new(Category::Catalog, [0; 16], 0, 10, 4096, 4096).is_err());
    }
}
