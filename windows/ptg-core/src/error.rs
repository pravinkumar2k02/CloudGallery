use thiserror::Error;

/// Everything that can go wrong while opening a backup.
#[derive(Debug, Error)]
pub enum PtgError {
    /// Authentication failed or the structure is invalid: the data is damaged or was modified.
    #[error("the backup data is damaged or was modified")]
    Corrupted,
    /// A part or chunk is absent or the file ends early.
    #[error("part of the backup is missing")]
    MissingChunk,
    /// The file uses a format version this program does not know.
    #[error("unsupported backup format version {0}")]
    UnsupportedFormat(u32),
    /// The passphrase or recovery key does not open this backup.
    #[error("wrong passphrase or recovery key")]
    WrongSecret,
    /// The backup carries no portable key (it was made in device-bound mode).
    #[error("this backup has no portable key slot; only the phone that made it can open it")]
    NoPortableKey,
    /// The encrypted index failed its checks.
    #[error("the backup index is damaged")]
    CatalogCorrupted,
    /// The file being backed up changed (or ended early) while it was being encrypted.
    #[error("the file changed while it was being read")]
    SourceChanged,
    /// The caller asked to stop.
    #[error("stopped")]
    Cancelled,
    /// A file or stream could not be read.
    #[error("input/output error: {0}")]
    Io(#[from] std::io::Error),
}
