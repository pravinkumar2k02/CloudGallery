//! Random access to a remote file through fixed-size, aligned blocks.
//!
//! Telegram only serves a file in pieces whose offset is a multiple of their size, and whose
//! size is a power of two between 4 KiB and 1 MiB. [`BlockReader`] turns that into plain
//! "read these bytes" calls with a small cache, so the container reader can seek freely.

use crate::TgError;
use ptg_core::object::ReadAt;
use std::{
    collections::VecDeque,
    future::Future,
    io,
    pin::Pin,
    sync::{Arc, Mutex},
};
use tokio::runtime::Handle;

/// Smallest block Telegram serves.
pub const MIN_BLOCK: u32 = 4 * 1024;
/// Largest block this client requests.
pub const MAX_BLOCK: u32 = 512 * 1024;
const CACHE_BLOCKS: usize = 24;

/// Boxed future returned by fetchers.
pub type Fetch<'a> = Pin<Box<dyn Future<Output = Result<Vec<u8>, TgError>> + Send + 'a>>;

/// Fetches one aligned block of a remote file.
pub trait BlockFetcher: Send + Sync + 'static {
    /// Bytes `[index * block_size, (index + 1) * block_size)`, shorter only at the end of the file.
    fn fetch(&self, block_size: u32, index: u64) -> Fetch<'_>;
}

/// A remote file of known size read in aligned blocks.
pub struct BlockReader {
    fetcher: Arc<dyn BlockFetcher>,
    size: u64,
    block_size: u32,
    cache: Mutex<VecDeque<(u64, Arc<Vec<u8>>)>>,
    handle: Handle,
}

impl BlockReader {
    /// `block_size` must be a power of two in `MIN_BLOCK..=MAX_BLOCK`; `handle` runs the fetches
    /// when the synchronous [`ReadAt`] interface is used.
    pub fn new(fetcher: Arc<dyn BlockFetcher>, size: u64, block_size: u32, handle: Handle) -> Self {
        assert!(block_size.is_power_of_two() && (MIN_BLOCK..=MAX_BLOCK).contains(&block_size));
        Self { fetcher, size, block_size, cache: Mutex::new(VecDeque::new()), handle }
    }

    /// Size of the remote file.
    pub fn size(&self) -> u64 {
        self.size
    }

    fn cached(&self, index: u64) -> Option<Arc<Vec<u8>>> {
        let mut cache = self.cache.lock().ok()?;
        let at = cache.iter().position(|(i, _)| *i == index)?;
        let entry = cache.remove(at)?;
        let block = Arc::clone(&entry.1);
        cache.push_back(entry);
        Some(block)
    }

    async fn block(&self, index: u64) -> Result<Arc<Vec<u8>>, TgError> {
        if let Some(hit) = self.cached(index) {
            return Ok(hit);
        }
        let start = index * u64::from(self.block_size);
        let expected = (self.size - start).min(u64::from(self.block_size)) as usize;
        let bytes = self.fetcher.fetch(self.block_size, index).await?;
        if bytes.len() < expected {
            return Err(TgError::Other(format!("Telegram returned {} of {expected} bytes", bytes.len())));
        }
        let block = Arc::new(bytes);
        if let Ok(mut cache) = self.cache.lock() {
            cache.push_back((index, Arc::clone(&block)));
            while cache.len() > CACHE_BLOCKS {
                cache.pop_front();
            }
        }
        Ok(block)
    }

    /// Reads exactly `len` bytes from `offset`.
    pub async fn read(&self, offset: u64, len: usize) -> Result<Vec<u8>, TgError> {
        let end = offset
            .checked_add(len as u64)
            .filter(|e| *e <= self.size)
            .ok_or_else(|| TgError::Other("read past the end of the file".into()))?;
        let mut out = Vec::with_capacity(len);
        let mut position = offset;
        while position < end {
            let index = position / u64::from(self.block_size);
            let within = (position % u64::from(self.block_size)) as usize;
            let block = self.block(index).await?;
            let take = (block.len() - within).min((end - position) as usize);
            out.extend_from_slice(&block[within..within + take]);
            position += take as u64;
        }
        Ok(out)
    }
}

impl ReadAt for BlockReader {
    fn len(&self) -> u64 {
        self.size
    }

    /// Blocks the calling thread. Never call this from inside the tokio runtime's own threads.
    fn read_exact_at(&self, offset: u64, buf: &mut [u8]) -> io::Result<()> {
        let bytes = self
            .handle
            .block_on(self.read(offset, buf.len()))
            .map_err(|e| io::Error::other(e.to_string()))?;
        buf.copy_from_slice(&bytes);
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};

    struct Fake {
        data: Vec<u8>,
        calls: AtomicUsize,
    }

    impl BlockFetcher for Fake {
        fn fetch(&self, block_size: u32, index: u64) -> Fetch<'_> {
            Box::pin(async move {
                self.calls.fetch_add(1, Ordering::SeqCst);
                // The rules Telegram enforces.
                assert!(block_size.is_power_of_two() && (4096..=1 << 20).contains(&block_size));
                let start = (index * u64::from(block_size)) as usize;
                if start >= self.data.len() {
                    return Ok(Vec::new());
                }
                let end = (start + block_size as usize).min(self.data.len());
                Ok(self.data[start..end].to_vec())
            })
        }
    }

    fn reader(size: usize, block: u32) -> (Arc<Fake>, BlockReader) {
        let data: Vec<u8> = (0..size).map(|i| (i * 31 % 251) as u8).collect();
        let fake = Arc::new(Fake { data, calls: AtomicUsize::new(0) });
        let reader = BlockReader::new(fake.clone(), size as u64, block, Handle::current());
        (fake, reader)
    }

    #[tokio::test]
    async fn reads_match_the_source_across_block_boundaries() {
        let (fake, reader) = reader(100_000, 4096);
        for (offset, len) in [(0, 1), (4095, 2), (4096, 4096), (1, 99_999), (99_990, 10), (50_000, 0)] {
            let got = reader.read(offset, len).await.unwrap();
            assert_eq!(got, fake.data[offset as usize..offset as usize + len], "{offset}+{len}");
        }
        assert!(reader.read(99_999, 2).await.is_err());
        assert!(reader.read(u64::MAX, 2).await.is_err());
    }

    #[tokio::test]
    async fn repeated_reads_hit_the_cache() {
        let (fake, reader) = reader(20_000, 8192);
        reader.read(0, 100).await.unwrap();
        reader.read(50, 100).await.unwrap();
        reader.read(8000, 300).await.unwrap(); // blocks 0 and 1
        assert_eq!(fake.calls.load(Ordering::SeqCst), 2);
    }

    #[test]
    fn the_blocking_interface_works_from_a_plain_thread() {
        let runtime = tokio::runtime::Builder::new_multi_thread().worker_threads(1).enable_all().build().unwrap();
        let data: Vec<u8> = (0..30_000usize).map(|i| i as u8).collect();
        let fake = Arc::new(Fake { data: data.clone(), calls: AtomicUsize::new(0) });
        let reader = BlockReader::new(fake, data.len() as u64, 4096, runtime.handle().clone());
        let mut buf = vec![0u8; 5000];
        reader.read_exact_at(4000, &mut buf).unwrap();
        assert_eq!(buf, data[4000..9000]);
        assert!(reader.read_exact_at(29_999, &mut buf).is_err());
    }
}
