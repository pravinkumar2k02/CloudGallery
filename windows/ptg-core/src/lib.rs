//! Reader for the Cloud Gallery `.ptg` encrypted container format.
//!
//! This crate is the Windows counterpart of the Android app's `core-crypto` module. It can open
//! everything the phone writes: the key slots in each header, the encrypted index (catalog), the
//! small embedded thumbnails and the chunked media parts. It can also write new media parts
//! ([`writer`]) that the phone opens; it never rewrites or deletes anything that exists.
//!
//! Compatibility with the Kotlin implementation is checked in `tests/interop.rs` against golden
//! files that the Kotlin code writes (see `InteropFixtureTest` in `core-crypto`), and the other
//! way round in `tests/writer_interop.rs` against files this crate writes (see
//! `RustWrittenFixtureTest`).

pub mod catalog;
pub mod container;
pub mod crypto;
pub mod error;
pub mod hex;
pub mod kdf;
pub mod naming;
pub mod object;
pub mod recovery_key;
pub mod vault;
pub mod writer;

pub use catalog::{Catalog, CatalogObject, MediaKind};
pub use error::PtgError;
pub use vault::{RecoverySecret, VaultKey};

/// Result type used throughout the crate.
pub type Result<T> = std::result::Result<T, PtgError>;
