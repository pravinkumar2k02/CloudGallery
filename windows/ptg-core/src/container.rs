//! The version 1 `.ptg` layout. All integers are big-endian.
//!
//! ```text
//! magic[4] version:u16 algorithm:u8 type:u8 headerLength:u32 header[headerLength]
//! metaNonce[12] metaLength:u32 metaCiphertext[metaLength]
//! ( chunkIndex:u32 plainLength:u32 nonce[12] ciphertext[plainLength+16] ) x partChunkCount
//! "PTGE" chunkCount:u32 integrity[32]
//! ```

use crate::{
    Result,
    crypto::{Gcm, HmacSha256, KEY_BYTES, NONCE_BYTES, TAG_BYTES, aes_gcm_open, hkdf_sha256, sha256},
    error::PtgError,
    kdf::Argon2Settings,
    vault::{ID_BYTES, KeySlot, SlotType, VaultKey, WRAPPED_BYTES},
};
use std::io::{ErrorKind, Read, Write};
use zeroize::Zeroizing;

/// First four bytes of every container.
pub const MAGIC: [u8; 4] = [0x89, b'P', b'T', b'G'];
/// Marks the end of a part.
pub const TRAILER_MAGIC: &[u8; 4] = b"PTGE";
/// The only format version.
pub const VERSION: u16 = 1;
/// AES-256-GCM chunks, HKDF-SHA-256 sub-keys, HMAC-SHA-256 trailer.
pub const ALGORITHM_AES256_GCM_CHUNKED: u8 = 1;
/// Smallest accepted chunk size.
pub const MIN_CHUNK_BYTES: u32 = 4 * 1024;
/// Largest accepted chunk size.
pub const MAX_CHUNK_BYTES: u32 = 8 * 1024 * 1024;
/// Largest accepted header body.
pub const MAX_HEADER_BYTES: usize = 8 * 1024;
/// Largest accepted encrypted metadata block.
pub const MAX_METADATA_BYTES: usize = 1024 * 1024;
/// Most key slots in one header.
pub const MAX_KEY_SLOTS: usize = 4;
/// Magic, chunk count and integrity MAC.
pub const TRAILER_BYTES: usize = 4 + 4 + 32;
/// Bytes before the header body: magic, version, algorithm, type, header length.
const PREAMBLE_BYTES: usize = 4 + 2 + 1 + 1 + 4;
/// Index and length fields in front of each chunk's nonce.
pub const CHUNK_PREFIX_BYTES: usize = 8;

/// What a container holds.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ContainerType {
    /// One part of one photo or video.
    MediaPart = 1,
    /// The encrypted index.
    Catalog = 2,
}

/// The kind of object, bound into every chunk.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Category {
    /// A photo.
    Photo = 1,
    /// A video.
    Video = 2,
    /// The index.
    Catalog = 3,
}

/// Number of chunks in an object of `size` bytes (an empty object has one empty chunk).
pub fn total_chunks(size: u64, chunk_size: u32) -> u64 {
    if size == 0 { 1 } else { size.div_ceil(u64::from(chunk_size)) }
}

/// Plaintext length of chunk `index`.
pub fn chunk_length(index: u32, size: u64, chunk_size: u32) -> u32 {
    let start = u64::from(index) * u64::from(chunk_size);
    if start >= size { 0 } else { (size - start).min(u64::from(chunk_size)) as u32 }
}

fn be_u32(bytes: &[u8]) -> u32 {
    u32::from_be_bytes(bytes[..4].try_into().expect("four bytes"))
}

/// How much of a container's start holds its header and encrypted metadata.
///
/// Returns `Ok(None)` when `prefix` is too short to tell, and an error when it is not a container.
pub fn required_prefix_length(prefix: &[u8]) -> Result<Option<usize>> {
    if prefix.len() < PREAMBLE_BYTES {
        return Ok(None);
    }
    if prefix[..4] != MAGIC {
        return Err(PtgError::Corrupted);
    }
    let header_length = be_u32(&prefix[PREAMBLE_BYTES - 4..]) as usize;
    if !(1..=MAX_HEADER_BYTES).contains(&header_length) {
        return Err(PtgError::Corrupted);
    }
    let metadata_length_at = PREAMBLE_BYTES + header_length + NONCE_BYTES;
    if prefix.len() < metadata_length_at + 4 {
        return Ok(None);
    }
    let metadata_length = be_u32(&prefix[metadata_length_at..]) as usize;
    if !(TAG_BYTES..=MAX_METADATA_BYTES).contains(&metadata_length) {
        return Err(PtgError::Corrupted);
    }
    Ok(Some(metadata_length_at + 4 + metadata_length))
}

/// The plaintext, authenticated header of one container.
#[derive(Clone, Debug)]
pub struct ContainerHeader {
    /// What the container holds.
    pub container_type: ContainerType,
    /// Photo, video or catalog.
    pub category: Category,
    /// Vault identifier.
    pub vault_id: [u8; ID_BYTES],
    /// Object identifier (random per object).
    pub object_id: [u8; ID_BYTES],
    /// Index of this part within the object.
    pub part_index: u32,
    /// Number of parts of the object.
    pub part_count: u32,
    /// Plaintext chunk size.
    pub chunk_size: u32,
    /// Chunks in the whole object.
    pub total_chunks: u32,
    /// Index of this part's first chunk.
    pub first_chunk: u32,
    /// Chunks in this part.
    pub part_chunk_count: u32,
    /// Plaintext size of the whole object.
    pub total_plaintext_size: u64,
    /// Portable key slots (empty in device-bound mode).
    pub key_slots: Vec<KeySlot>,
    /// Nonce of the wrapped data key.
    pub data_key_nonce: [u8; NONCE_BYTES],
    /// The per-part data key, wrapped under the vault key.
    pub wrapped_data_key: [u8; WRAPPED_BYTES],
}

impl ContainerHeader {
    /// Authenticated data binding the wrapped data key to this exact object part.
    pub fn data_key_aad(&self) -> Vec<u8> {
        let mut aad = Vec::with_capacity(4 + 2 + 1 + 1 + ID_BYTES * 2 + 4);
        aad.extend_from_slice(b"PTGK");
        aad.extend_from_slice(&VERSION.to_be_bytes());
        aad.push(self.container_type as u8);
        aad.push(self.category as u8);
        aad.extend_from_slice(&self.vault_id);
        aad.extend_from_slice(&self.object_id);
        aad.extend_from_slice(&self.part_index.to_be_bytes());
        aad
    }

    /// Preamble, header length and header body exactly as stored. The encoding is canonical:
    /// parsing it and encoding again gives the same bytes.
    pub fn encode(&self) -> Result<Vec<u8>> {
        let mut body = Vec::with_capacity(256);
        body.extend_from_slice(&self.vault_id);
        body.extend_from_slice(&self.object_id);
        body.push(self.category as u8);
        for value in [self.part_index, self.part_count, self.chunk_size, self.total_chunks, self.first_chunk, self.part_chunk_count] {
            body.extend_from_slice(&value.to_be_bytes());
        }
        body.extend_from_slice(&self.total_plaintext_size.to_be_bytes());
        if self.key_slots.len() > MAX_KEY_SLOTS {
            return Err(PtgError::Corrupted);
        }
        body.push(self.key_slots.len() as u8);
        for slot in &self.key_slots {
            if !(8..=64).contains(&slot.salt.len()) {
                return Err(PtgError::Corrupted);
            }
            body.push(slot.slot_type as u8);
            body.extend_from_slice(&slot.kdf.memory_kib.to_be_bytes());
            body.extend_from_slice(&slot.kdf.iterations.to_be_bytes());
            body.push(u8::try_from(slot.kdf.parallelism).map_err(|_| PtgError::Corrupted)?);
            body.push(slot.salt.len() as u8);
            body.extend_from_slice(&slot.salt);
            body.extend_from_slice(&slot.nonce);
            body.extend_from_slice(&slot.wrapped_key);
        }
        body.extend_from_slice(&self.data_key_nonce);
        body.extend_from_slice(&self.wrapped_data_key);
        if body.len() > MAX_HEADER_BYTES {
            return Err(PtgError::Corrupted);
        }
        let mut out = Vec::with_capacity(PREAMBLE_BYTES + body.len());
        out.extend_from_slice(&MAGIC);
        out.extend_from_slice(&VERSION.to_be_bytes());
        out.push(ALGORITHM_AES256_GCM_CHUNKED);
        out.push(self.container_type as u8);
        out.extend_from_slice(&(body.len() as u32).to_be_bytes());
        out.extend_from_slice(&body);
        Ok(out)
    }

    /// Byte length of one full chunk record in this container.
    pub fn full_record_len(&self) -> u64 {
        (CHUNK_PREFIX_BYTES + NONCE_BYTES + TAG_BYTES) as u64 + u64::from(self.chunk_size)
    }
}

struct Cursor<'a> {
    data: &'a [u8],
    pos: usize,
}

impl<'a> Cursor<'a> {
    fn take(&mut self, count: usize) -> Result<&'a [u8]> {
        let end = self.pos.checked_add(count).filter(|e| *e <= self.data.len()).ok_or(PtgError::Corrupted)?;
        let slice = &self.data[self.pos..end];
        self.pos = end;
        Ok(slice)
    }
    fn u8(&mut self) -> Result<u8> {
        Ok(self.take(1)?[0])
    }
    fn u16(&mut self) -> Result<u16> {
        Ok(u16::from_be_bytes(self.take(2)?.try_into().expect("two bytes")))
    }
    fn u32(&mut self) -> Result<u32> {
        Ok(be_u32(self.take(4)?))
    }
    /// A field the Kotlin code reads as a signed `Int`: a negative value is always invalid.
    fn int(&mut self) -> Result<u32> {
        let value = self.u32()?;
        if value > i32::MAX as u32 { Err(PtgError::Corrupted) } else { Ok(value) }
    }
    fn u64(&mut self) -> Result<u64> {
        Ok(u64::from_be_bytes(self.take(8)?.try_into().expect("eight bytes")))
    }
    fn array<const N: usize>(&mut self) -> Result<[u8; N]> {
        Ok(self.take(N)?.try_into().expect("exact length"))
    }
}

/// Header and encrypted metadata as read from a stream, before any key is applied.
#[derive(Clone, Debug)]
pub struct SealedHeader {
    /// The parsed header.
    pub header: ContainerHeader,
    /// The exact stored bytes of preamble and header body (authenticated data for the metadata).
    pub header_bytes: Vec<u8>,
    /// Nonce of the metadata block.
    pub metadata_nonce: [u8; NONCE_BYTES],
    /// The encrypted, authenticated metadata block.
    pub metadata_ciphertext: Vec<u8>,
    /// Offset of the first chunk record: everything before it is header and metadata.
    pub data_offset: u64,
}

impl SealedHeader {
    /// Parses and structurally validates the start of a container. Authenticity is established
    /// only by decryption. Bytes after the metadata block are ignored.
    pub fn parse(bytes: &[u8]) -> Result<Self> {
        let mut cur = Cursor { data: bytes, pos: 0 };
        if cur.take(4)? != MAGIC {
            return Err(PtgError::Corrupted);
        }
        let version = cur.u16()?;
        if version != VERSION {
            return Err(PtgError::UnsupportedFormat(u32::from(version)));
        }
        if cur.u8()? != ALGORITHM_AES256_GCM_CHUNKED {
            return Err(PtgError::UnsupportedFormat(u32::from(version)));
        }
        let container_type = match cur.u8()? {
            1 => ContainerType::MediaPart,
            2 => ContainerType::Catalog,
            _ => return Err(PtgError::Corrupted),
        };
        let body_length = cur.u32()? as usize;
        if !(1..=MAX_HEADER_BYTES).contains(&body_length) {
            return Err(PtgError::Corrupted);
        }
        let body = cur.take(body_length)?;
        let header_bytes = bytes[..cur.pos].to_vec();
        let header = parse_body(container_type, body)?;

        let metadata_nonce = cur.array::<NONCE_BYTES>()?;
        let metadata_length = cur.u32()? as usize;
        if !(TAG_BYTES..=MAX_METADATA_BYTES).contains(&metadata_length) {
            return Err(PtgError::Corrupted);
        }
        let metadata_ciphertext = cur.take(metadata_length)?.to_vec();
        Ok(Self { header, header_bytes, metadata_nonce, metadata_ciphertext, data_offset: cur.pos as u64 })
    }

    /// Reads exactly the header and metadata from a stream, leaving it at the first chunk.
    pub fn read_from<R: Read>(input: &mut R) -> Result<Self> {
        let mut buffer = vec![0u8; PREAMBLE_BYTES];
        read_exact_or(input, &mut buffer, PtgError::Corrupted)?;
        // Validate the lengths before trusting them to size the next reads.
        if buffer[..4] != MAGIC {
            return Err(PtgError::Corrupted);
        }
        let body_length = be_u32(&buffer[PREAMBLE_BYTES - 4..]) as usize;
        if !(1..=MAX_HEADER_BYTES).contains(&body_length) {
            return Err(PtgError::Corrupted);
        }
        let tail = body_length + NONCE_BYTES + 4;
        buffer.resize(PREAMBLE_BYTES + tail, 0);
        read_exact_or(input, &mut buffer[PREAMBLE_BYTES..], PtgError::Corrupted)?;
        let metadata_length = be_u32(&buffer[buffer.len() - 4..]) as usize;
        if !(TAG_BYTES..=MAX_METADATA_BYTES).contains(&metadata_length) {
            return Err(PtgError::Corrupted);
        }
        let before = buffer.len();
        buffer.resize(before + metadata_length, 0);
        read_exact_or(input, &mut buffer[before..], PtgError::Corrupted)?;
        Self::parse(&buffer)
    }

    /// Authenticated data of the metadata block: the hash of the exact header bytes.
    fn metadata_aad(&self) -> [u8; 32] {
        sha256(&[&self.header_bytes])
    }

    /// Binds every chunk to the header and the metadata block.
    pub fn binding_hash(&self) -> [u8; 32] {
        let length = (self.metadata_ciphertext.len() as u32).to_be_bytes();
        sha256(&[&self.header_bytes, &self.metadata_nonce, &length, &self.metadata_ciphertext])
    }

    fn data_key(&self, vault: &VaultKey) -> Result<Zeroizing<[u8; KEY_BYTES]>> {
        if self.header.vault_id != *vault.id() {
            return Err(PtgError::WrongSecret);
        }
        let wrapping = vault.data_key_wrapping_key();
        let opened = Zeroizing::new(aes_gcm_open(
            &*wrapping,
            &self.header.data_key_nonce,
            &self.header.wrapped_data_key,
            &self.header.data_key_aad(),
        )?);
        let mut key = Zeroizing::new([0u8; KEY_BYTES]);
        if opened.len() != KEY_BYTES {
            return Err(PtgError::Corrupted);
        }
        key.copy_from_slice(&opened);
        Ok(key)
    }

    /// Decrypts and authenticates the metadata block (the object description, and for the
    /// first part of a photo or video the embedded thumbnail).
    pub fn open_metadata(&self, vault: &VaultKey) -> Result<Vec<u8>> {
        let data_key = self.data_key(vault)?;
        let key = hkdf_sha256(&*data_key, b"ptg/v1/metadata", &[]);
        aes_gcm_open(&*key, &self.metadata_nonce, &self.metadata_ciphertext, &self.metadata_aad())
    }

    /// Derives the keys that open this part's chunks.
    pub fn part_keys(&self, vault: &VaultKey) -> Result<PartKeys> {
        let data_key = self.data_key(vault)?;
        let content = hkdf_sha256(&*data_key, b"ptg/v1/content", &[]);
        let integrity_key = hkdf_sha256(&*data_key, b"ptg/v1/integrity", &[]);
        Ok(PartKeys { content: Gcm::new(&*content)?, integrity_key, binding_hash: self.binding_hash() })
    }
}

fn read_exact_or<R: Read>(input: &mut R, buffer: &mut [u8], on_eof: PtgError) -> Result<()> {
    match input.read_exact(buffer) {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == ErrorKind::UnexpectedEof => Err(on_eof),
        Err(e) => Err(PtgError::Io(e)),
    }
}

fn parse_body(container_type: ContainerType, body: &[u8]) -> Result<ContainerHeader> {
    let mut cur = Cursor { data: body, pos: 0 };
    let vault_id = cur.array::<ID_BYTES>()?;
    let object_id = cur.array::<ID_BYTES>()?;
    let category = match cur.u8()? {
        1 => Category::Photo,
        2 => Category::Video,
        3 => Category::Catalog,
        _ => return Err(PtgError::Corrupted),
    };
    let part_index = cur.int()?;
    let part_count = cur.int()?;
    let chunk_size = cur.int()?;
    let total = cur.int()?;
    let first_chunk = cur.int()?;
    let part_chunk_count = cur.int()?;
    let size = cur.u64()?;
    if size > i64::MAX as u64 {
        return Err(PtgError::Corrupted);
    }
    let slot_count = usize::from(cur.u8()?);
    if slot_count > MAX_KEY_SLOTS {
        return Err(PtgError::Corrupted);
    }
    let mut key_slots = Vec::with_capacity(slot_count);
    for _ in 0..slot_count {
        let slot_type = SlotType::from_id(cur.u8()?).ok_or(PtgError::Corrupted)?;
        let memory_kib = cur.u32()?;
        let iterations = cur.u32()?;
        let parallelism = u32::from(cur.u8()?);
        let salt_length = usize::from(cur.u8()?);
        if !(8..=64).contains(&salt_length) {
            return Err(PtgError::Corrupted);
        }
        key_slots.push(KeySlot {
            slot_type,
            kdf: Argon2Settings { memory_kib, iterations, parallelism },
            salt: cur.take(salt_length)?.to_vec(),
            nonce: cur.array::<NONCE_BYTES>()?,
            wrapped_key: cur.array::<WRAPPED_BYTES>()?,
        });
    }
    let data_key_nonce = cur.array::<NONCE_BYTES>()?;
    let wrapped_data_key = cur.array::<WRAPPED_BYTES>()?;
    if cur.pos != body.len() {
        return Err(PtgError::Corrupted);
    }

    let consistent = (MIN_CHUNK_BYTES..=MAX_CHUNK_BYTES).contains(&chunk_size)
        && size <= i32::MAX as u64 * u64::from(chunk_size)
        && part_count >= 1
        && part_index < part_count
        && u64::from(total) == total_chunks(size, chunk_size)
        && part_chunk_count >= 1
        && u64::from(first_chunk) + u64::from(part_chunk_count) <= u64::from(total)
        && (part_index != 0 || first_chunk == 0)
        && (part_index != part_count - 1 || first_chunk + part_chunk_count == total);
    if !consistent {
        return Err(PtgError::Corrupted);
    }
    Ok(ContainerHeader {
        container_type,
        category,
        vault_id,
        object_id,
        part_index,
        part_count,
        chunk_size,
        total_chunks: total,
        first_chunk,
        part_chunk_count,
        total_plaintext_size: size,
        key_slots,
        data_key_nonce,
        wrapped_data_key,
    })
}

/// The keys that open the chunks of one part.
pub struct PartKeys {
    content: Gcm,
    integrity_key: Zeroizing<[u8; KEY_BYTES]>,
    binding_hash: [u8; 32],
}

/// Authenticated data of one chunk: label, version, binding hash, object id, category, part
/// index, chunk index, total chunks, plaintext length and a final-chunk flag. Reading and
/// writing share this, so they cannot disagree.
pub(crate) fn chunk_aad(binding_hash: &[u8; 32], header: &ContainerHeader, chunk_index: u32, length: u32) -> Vec<u8> {
    let mut aad = Vec::with_capacity(4 + 2 + 32 + ID_BYTES + 1 + 16 + 1);
    aad.extend_from_slice(b"PTGC");
    aad.extend_from_slice(&VERSION.to_be_bytes());
    aad.extend_from_slice(binding_hash);
    aad.extend_from_slice(&header.object_id);
    aad.push(header.category as u8);
    aad.extend_from_slice(&header.part_index.to_be_bytes());
    aad.extend_from_slice(&chunk_index.to_be_bytes());
    aad.extend_from_slice(&header.total_chunks.to_be_bytes());
    aad.extend_from_slice(&length.to_be_bytes());
    aad.push(u8::from(chunk_index == header.total_chunks - 1));
    aad
}

impl PartKeys {
    fn chunk_aad(&self, header: &ContainerHeader, chunk_index: u32, length: u32) -> Vec<u8> {
        chunk_aad(&self.binding_hash, header, chunk_index, length)
    }

    /// Opens one chunk record (`index`, `length`, nonce, ciphertext and tag).
    ///
    /// The order and length are fully determined by the header, so anything else is rejected.
    pub fn open_chunk(&self, header: &ContainerHeader, index: u32, record: &[u8]) -> Result<Vec<u8>> {
        if record.len() < CHUNK_PREFIX_BYTES + NONCE_BYTES + TAG_BYTES {
            return Err(PtgError::Corrupted);
        }
        let stored_index = be_u32(&record[0..4]);
        let length = be_u32(&record[4..8]);
        if stored_index != index
            || length != chunk_length(index, header.total_plaintext_size, header.chunk_size)
            || record.len() != CHUNK_PREFIX_BYTES + NONCE_BYTES + length as usize + TAG_BYTES
        {
            return Err(PtgError::Corrupted);
        }
        let nonce = &record[CHUNK_PREFIX_BYTES..CHUNK_PREFIX_BYTES + NONCE_BYTES];
        let ciphertext = &record[CHUNK_PREFIX_BYTES + NONCE_BYTES..];
        self.content.open(nonce, ciphertext, &self.chunk_aad(header, index, length))
    }
}

/// What the caller expects to be reading; guards against a different valid part being swapped in.
#[derive(Clone, Copy, Debug)]
pub struct ExpectedPart {
    /// Object the part must belong to.
    pub object_id: [u8; ID_BYTES],
    /// Index the part must have.
    pub part_index: u32,
    /// Container type the part must have.
    pub container_type: ContainerType,
}

/// What a successful full decryption returns.
#[derive(Debug)]
pub struct DecryptedPart {
    /// The header of the part.
    pub header: ContainerHeader,
    /// The authenticated metadata.
    pub metadata: Vec<u8>,
    /// Plaintext bytes written to the sink.
    pub plaintext_bytes: u64,
}

/// Decrypts a complete part from a stream, verifying every chunk, the integrity MAC and the end
/// of the stream.
///
/// A chunk reaches `sink` only after its tag verified, but the part as a whole is trustworthy
/// only when this returns `Ok`: on any error the caller must discard what was written.
pub fn decrypt_part<R: Read, W: Write>(
    mut input: R,
    vault: &VaultKey,
    sink: &mut W,
    expected: Option<&ExpectedPart>,
) -> Result<DecryptedPart> {
    let sealed = SealedHeader::read_from(&mut input)?;
    let header = sealed.header.clone();
    if let Some(wanted) = expected
        && (header.object_id != wanted.object_id
            || header.part_index != wanted.part_index
            || header.container_type != wanted.container_type)
    {
        return Err(PtgError::Corrupted);
    }
    let metadata = sealed.open_metadata(vault)?;
    let keys = sealed.part_keys(vault)?;

    let mut integrity = HmacSha256::new(&*keys.integrity_key);
    integrity.update(&keys.binding_hash);
    integrity.update(&header.part_chunk_count.to_be_bytes());

    let mut written = 0u64;
    for offset in 0..header.part_chunk_count {
        let index = header.first_chunk + offset;
        let expected_length = chunk_length(index, header.total_plaintext_size, header.chunk_size) as usize;
        let mut record = vec![0u8; CHUNK_PREFIX_BYTES + NONCE_BYTES + expected_length + TAG_BYTES];
        read_exact_or(&mut input, &mut record, PtgError::MissingChunk)?;
        let plain = keys.open_chunk(&header, index, &record)?;
        integrity.update(&record[record.len() - TAG_BYTES..]);
        sink.write_all(&plain)?;
        written += plain.len() as u64;
    }
    let mut trailer = [0u8; TRAILER_BYTES];
    read_exact_or(&mut input, &mut trailer, PtgError::MissingChunk)?;
    if &trailer[..4] != TRAILER_MAGIC
        || be_u32(&trailer[4..8]) != header.part_chunk_count
        || !integrity.verify(&trailer[8..])
    {
        return Err(PtgError::Corrupted);
    }
    let mut extra = [0u8; 1];
    if input.read(&mut extra)? != 0 {
        return Err(PtgError::Corrupted);
    }
    sink.flush()?;
    Ok(DecryptedPart { header, metadata, plaintext_bytes: written })
}
