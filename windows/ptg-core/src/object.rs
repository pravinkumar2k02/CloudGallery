//! Random access to one media object that is spread over one or more `.ptg` parts.
//!
//! A part is addressed through [`ReadAt`], so the same code reads a local file, a byte buffer or a
//! lazily downloaded Telegram file. Every chunk is authenticated on its own before any of its
//! bytes are returned; [`ObjectReader::decrypt_all`] additionally verifies the integrity MAC of
//! every part and the SHA-256 of the whole original file.

use crate::{
    Result,
    catalog::{CatalogObject, EmbeddedPreview},
    container::{
        CHUNK_PREFIX_BYTES, Category, ContainerHeader, ContainerType, ExpectedPart, PartKeys, SealedHeader,
        TRAILER_BYTES, chunk_length, decrypt_part,
    },
    crypto::{NONCE_BYTES, TAG_BYTES},
    error::PtgError,
    hex::from_hex,
    vault::VaultKey,
};
use sha2::{Digest, Sha256};
use std::{
    collections::VecDeque,
    io::{self, Read, Write},
    sync::{Arc, Mutex},
};

/// Decrypted chunks kept for repeated and neighbouring reads (upper bound in bytes).
const CACHE_BYTES: usize = 32 * 1024 * 1024;

/// A source of bytes that can be read at any offset.
pub trait ReadAt: Send + Sync {
    /// Total length in bytes.
    fn len(&self) -> u64;

    /// Fills `buf` from `offset`, failing if the source ends first.
    fn read_exact_at(&self, offset: u64, buf: &mut [u8]) -> io::Result<()>;

    /// True when the source has no bytes.
    fn is_empty(&self) -> bool {
        self.len() == 0
    }
}

impl ReadAt for Vec<u8> {
    fn len(&self) -> u64 {
        <[u8]>::len(self) as u64
    }

    fn read_exact_at(&self, offset: u64, buf: &mut [u8]) -> io::Result<()> {
        let end = offset
            .checked_add(buf.len() as u64)
            .filter(|e| *e <= ReadAt::len(self))
            .ok_or_else(|| io::Error::from(io::ErrorKind::UnexpectedEof))?;
        buf.copy_from_slice(&self[offset as usize..end as usize]);
        Ok(())
    }
}

/// A `.ptg` part stored in a local file.
pub struct FileSource {
    file: std::fs::File,
    len: u64,
}

impl FileSource {
    /// Opens the file for reading.
    pub fn open(path: &std::path::Path) -> io::Result<Self> {
        let file = std::fs::File::open(path)?;
        let len = file.metadata()?.len();
        Ok(Self { file, len })
    }
}

impl ReadAt for FileSource {
    fn len(&self) -> u64 {
        self.len
    }

    fn read_exact_at(&self, mut offset: u64, mut buf: &mut [u8]) -> io::Result<()> {
        while !buf.is_empty() {
            #[cfg(windows)]
            let read = std::os::windows::fs::FileExt::seek_read(&self.file, buf, offset)?;
            #[cfg(unix)]
            let read = std::os::unix::fs::FileExt::read_at(&self.file, buf, offset)?;
            if read == 0 {
                return Err(io::Error::from(io::ErrorKind::UnexpectedEof));
            }
            offset += read as u64;
            buf = &mut buf[read..];
        }
        Ok(())
    }
}

/// Adapts a [`ReadAt`] to [`Read`], front to back.
pub struct ReadAtCursor<'a> {
    source: &'a dyn ReadAt,
    position: u64,
}

impl<'a> ReadAtCursor<'a> {
    /// Starts at offset zero.
    pub fn new(source: &'a dyn ReadAt) -> Self {
        Self { source, position: 0 }
    }
}

impl Read for ReadAtCursor<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let remaining = self.source.len().saturating_sub(self.position);
        let count = (buf.len() as u64).min(remaining) as usize;
        if count == 0 {
            return Ok(0);
        }
        self.source.read_exact_at(self.position, &mut buf[..count])?;
        self.position += count as u64;
        Ok(count)
    }
}

/// What the header and metadata of a part reveal, without reading any media bytes.
#[derive(Clone, Debug)]
pub struct PartDescription {
    /// The authenticated header.
    pub header: ContainerHeader,
    /// The object description (name, dates, dimensions, album, and for part 0 the thumbnail).
    pub object: CatalogObject,
}

impl PartDescription {
    /// The embedded thumbnail, if present and plausible.
    pub fn preview_jpeg(&self) -> Option<Vec<u8>> {
        self.object.preview.as_ref().and_then(EmbeddedPreview::decode)
    }
}

/// Opens the header and metadata from the first bytes of a part.
///
/// `prefix` must hold at least [`crate::container::required_prefix_length`] bytes.
pub fn describe_prefix(prefix: &[u8], vault: &VaultKey) -> Result<PartDescription> {
    let sealed = SealedHeader::parse(prefix)?;
    if sealed.header.container_type != ContainerType::MediaPart {
        return Err(PtgError::Corrupted);
    }
    let object = CatalogObject::decode_from_part(&sealed.open_metadata(vault)?)?;
    if object.object_id_bytes() != Some(sealed.header.object_id) {
        return Err(PtgError::Corrupted);
    }
    Ok(PartDescription { header: sealed.header, object })
}

struct OpenPart {
    source: Arc<dyn ReadAt>,
    sealed: SealedHeader,
    keys: PartKeys,
}

#[derive(Default)]
struct ChunkCache {
    entries: VecDeque<(u32, Arc<Vec<u8>>)>,
    bytes: usize,
}

impl ChunkCache {
    fn get(&mut self, index: u32) -> Option<Arc<Vec<u8>>> {
        let at = self.entries.iter().position(|(i, _)| *i == index)?;
        let entry = self.entries.remove(at)?;
        let chunk = Arc::clone(&entry.1);
        self.entries.push_back(entry);
        Some(chunk)
    }

    fn put(&mut self, index: u32, chunk: Arc<Vec<u8>>) {
        if self.entries.iter().any(|(i, _)| *i == index) {
            return;
        }
        self.bytes += chunk.len();
        self.entries.push_back((index, chunk));
        while self.bytes > CACHE_BYTES && self.entries.len() > 2 {
            if let Some((_, old)) = self.entries.pop_front() {
                self.bytes -= old.len();
            }
        }
    }
}

/// One photo or video, readable at any offset.
pub struct ObjectReader {
    object: CatalogObject,
    object_id: [u8; 16],
    size: u64,
    chunk_size: u32,
    parts: Vec<OpenPart>,
    vault: VaultKey,
    cache: Mutex<ChunkCache>,
}

impl ObjectReader {
    /// Opens an object from all its parts, given in part order.
    ///
    /// Every header is authenticated, the parts must fit together exactly and each source must have
    /// precisely the length its header implies, so truncation is caught before any read.
    pub fn open(sources: Vec<Arc<dyn ReadAt>>, vault: &VaultKey) -> Result<Self> {
        if sources.is_empty() {
            return Err(PtgError::MissingChunk);
        }
        let mut parts: Vec<OpenPart> = Vec::with_capacity(sources.len());
        for (index, source) in sources.into_iter().enumerate() {
            let sealed = SealedHeader::read_from(&mut ReadAtCursor::new(source.as_ref()))?;
            let keys = sealed.part_keys(vault)?;
            let header = &sealed.header;
            let first = parts.first().map(|p| &p.sealed.header);
            let consistent = header.container_type == ContainerType::MediaPart
                && header.category != Category::Catalog
                && header.part_index as usize == index
                && header.part_count as usize == parts.capacity()
                && match first {
                    None => true,
                    Some(f) => {
                        header.object_id == f.object_id
                            && header.vault_id == f.vault_id
                            && header.category == f.category
                            && header.chunk_size == f.chunk_size
                            && header.total_chunks == f.total_chunks
                            && header.total_plaintext_size == f.total_plaintext_size
                    }
                }
                && parts.last().is_none_or(|p| {
                    p.sealed.header.first_chunk + p.sealed.header.part_chunk_count == header.first_chunk
                });
            if !consistent {
                return Err(PtgError::Corrupted);
            }
            let mut expected_length = sealed.data_offset + TRAILER_BYTES as u64;
            for offset in 0..header.part_chunk_count {
                let plain = chunk_length(header.first_chunk + offset, header.total_plaintext_size, header.chunk_size);
                expected_length += (CHUNK_PREFIX_BYTES + NONCE_BYTES + TAG_BYTES) as u64 + u64::from(plain);
            }
            match source.len().cmp(&expected_length) {
                std::cmp::Ordering::Less => return Err(PtgError::MissingChunk),
                std::cmp::Ordering::Greater => return Err(PtgError::Corrupted),
                std::cmp::Ordering::Equal => {}
            }
            parts.push(OpenPart { source, sealed, keys });
        }
        let last = &parts[parts.len() - 1].sealed.header;
        if last.first_chunk + last.part_chunk_count != last.total_chunks {
            return Err(PtgError::MissingChunk);
        }

        let first = &parts[0].sealed;
        let object = CatalogObject::decode_from_part(&first.open_metadata(vault)?)?;
        let header = &first.header;
        let kind_matches = matches!(
            (header.category, object.kind),
            (Category::Photo, crate::MediaKind::Photo) | (Category::Video, crate::MediaKind::Video)
        );
        if !kind_matches
            || object.object_id_bytes() != Some(header.object_id)
            || object.plaintext_size != header.total_plaintext_size
            || object.chunk_size != header.chunk_size
            || object.part_count != header.part_count
        {
            return Err(PtgError::Corrupted);
        }
        Ok(Self {
            object_id: header.object_id,
            size: header.total_plaintext_size,
            chunk_size: header.chunk_size,
            object,
            parts,
            vault: vault.clone(),
            cache: Mutex::new(ChunkCache::default()),
        })
    }

    /// The description stored in the first part.
    pub fn description(&self) -> &CatalogObject {
        &self.object
    }

    /// Size of the original file.
    pub fn size(&self) -> u64 {
        self.size
    }

    /// The embedded thumbnail, if any.
    pub fn preview_jpeg(&self) -> Option<Vec<u8>> {
        self.object.preview.as_ref().and_then(EmbeddedPreview::decode)
    }

    fn load_chunk(&self, index: u32) -> Result<Arc<Vec<u8>>> {
        if let Some(hit) = self.cache.lock().map_err(|_| PtgError::Corrupted)?.get(index) {
            return Ok(hit);
        }
        let part = self
            .parts
            .iter()
            .find(|p| {
                let h = &p.sealed.header;
                index >= h.first_chunk && index - h.first_chunk < h.part_chunk_count
            })
            .ok_or(PtgError::MissingChunk)?;
        let header = &part.sealed.header;
        let plain = chunk_length(index, self.size, self.chunk_size);
        let offset = part.sealed.data_offset + u64::from(index - header.first_chunk) * header.full_record_len();
        let mut record = vec![0u8; CHUNK_PREFIX_BYTES + NONCE_BYTES + plain as usize + TAG_BYTES];
        part.source.read_exact_at(offset, &mut record)?;
        let chunk = Arc::new(part.keys.open_chunk(header, index, &record)?);
        self.cache.lock().map_err(|_| PtgError::Corrupted)?.put(index, Arc::clone(&chunk));
        Ok(chunk)
    }

    /// Reads up to `buf.len()` plaintext bytes from `offset`; returns 0 at or past the end.
    pub fn read_at(&self, offset: u64, buf: &mut [u8]) -> Result<usize> {
        if offset >= self.size {
            return Ok(0);
        }
        let wanted = (buf.len() as u64).min(self.size - offset) as usize;
        let mut done = 0usize;
        while done < wanted {
            let position = offset + done as u64;
            let index = (position / u64::from(self.chunk_size)) as u32;
            let within = (position % u64::from(self.chunk_size)) as usize;
            let chunk = self.load_chunk(index)?;
            let count = (chunk.len() - within).min(wanted - done);
            buf[done..done + count].copy_from_slice(&chunk[within..within + count]);
            done += count;
        }
        Ok(done)
    }

    /// Reads the whole object into memory, authenticated chunk by chunk.
    pub fn read_all(&self) -> Result<Vec<u8>> {
        let size = usize::try_from(self.size).map_err(|_| PtgError::Corrupted)?;
        let mut out = vec![0u8; size];
        let mut filled = 0;
        while filled < size {
            let n = self.read_at(filled as u64, &mut out[filled..])?;
            if n == 0 {
                return Err(PtgError::MissingChunk);
            }
            filled += n;
        }
        Ok(out)
    }

    /// Decrypts every part to `sink` with full verification: each chunk, each part's integrity
    /// MAC, the total size and the SHA-256 recorded for the original file.
    ///
    /// Bytes reach `sink` before the final checks, so on any error the caller must discard them.
    pub fn decrypt_all<W: Write>(&self, sink: &mut W) -> Result<()> {
        struct Tee<'a, W: Write> {
            inner: &'a mut W,
            hash: Sha256,
            count: u64,
        }
        impl<W: Write> Write for Tee<'_, W> {
            fn write(&mut self, data: &[u8]) -> io::Result<usize> {
                let n = self.inner.write(data)?;
                self.hash.update(&data[..n]);
                self.count += n as u64;
                Ok(n)
            }
            fn flush(&mut self) -> io::Result<()> {
                self.inner.flush()
            }
        }
        let mut tee = Tee { inner: sink, hash: Sha256::new(), count: 0 };
        for (index, part) in self.parts.iter().enumerate() {
            let expected = ExpectedPart {
                object_id: self.object_id,
                part_index: index as u32,
                container_type: ContainerType::MediaPart,
            };
            decrypt_part(ReadAtCursor::new(part.source.as_ref()), &self.vault, &mut tee, Some(&expected))?;
        }
        let digest: [u8; 32] = tee.hash.finalize().into();
        let recorded = from_hex(&self.object.plaintext_sha256).ok_or(PtgError::Corrupted)?;
        if tee.count != self.size || recorded.as_slice() != digest.as_slice() {
            return Err(PtgError::Corrupted);
        }
        Ok(())
    }
}
