//! One error type with messages written for the person using the program.

use ptg_core::PtgError;
use ptg_telegram::TgError;

/// Anything that can go wrong while loading or showing a backup.
#[derive(Debug, thiserror::Error)]
pub enum AppError {
    /// The backup format reader refused something.
    #[error("{0}")]
    Backup(#[from] PtgError),
    /// Telegram failed.
    #[error("{0}")]
    Telegram(#[from] TgError),
    /// A file or the OS failed.
    #[error("{0}")]
    Io(#[from] std::io::Error),
    /// A picture could not be decoded.
    #[error("this picture cannot be displayed here: {0}")]
    Image(String),
    /// Anything else, already in plain words.
    #[error("{0}")]
    Message(String),
}

impl AppError {
    /// Shorthand for a plain-words error.
    pub fn msg(text: impl Into<String>) -> Self {
        Self::Message(text.into())
    }
}

/// Result alias for this crate.
pub type Res<T> = Result<T, AppError>;
