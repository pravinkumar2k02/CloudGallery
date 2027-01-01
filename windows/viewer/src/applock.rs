//! The optional password asked for when the program opens.
//!
//! It is more than a screen in front of the gallery. What the program saves on this PC (the Telegram
//! sign-in, the remembered backup key, the file list) is always protected by Windows for the
//! signed-in user; with a password set it is first encrypted with a random key that only the
//! password opens. Deleting the password file therefore doesn't open the gallery: it leaves files
//! nothing can read, and the program has to be set up again.

use crate::{config::write_atomic, secure};
use ptg_core::{
    crypto::{Gcm, KEY_BYTES},
    hex::{from_hex, to_hex},
    kdf::{Argon2Settings, argon2id},
};
use serde::{Deserialize, Serialize};
use std::{
    fmt, fs, io,
    path::{Path, PathBuf},
    sync::{Arc, PoisonError, RwLock, RwLockReadGuard, RwLockWriteGuard},
};
use zeroize::Zeroizing;

/// The shortest password accepted.
pub const MIN_LENGTH: usize = 4;

/// Marks data that needs the password's key, inside the Windows protection.
const MAGIC: &[u8] = b"CGPASS1\n";
const KEY_CONTEXT: &[u8] = b"CloudGallery/windows/app-password/key/v1";
const DATA_CONTEXT: &[u8] = b"CloudGallery/windows/app-password/data/v1";
/// About a fifth of a second per guess on a PC, and memory-hard.
const COST: Argon2Settings = Argon2Settings { memory_kib: 64 * 1024, iterations: 3, parallelism: 1 };

type Key = Zeroizing<[u8; KEY_BYTES]>;

/// Why a password was not accepted or could not be changed. The text is shown to the user.
#[derive(Debug, thiserror::Error)]
pub enum PasswordError {
    /// Not the password that was set.
    #[error("That is not the password.")]
    Wrong,
    /// Too short to be set.
    #[error("Use at least {MIN_LENGTH} characters.")]
    TooShort,
    /// The password file cannot be read, so no password can be checked against it.
    #[error("The password file is damaged, so no password can open the program. Use \u{201c}Forgot password?\u{201d} to set it up again.")]
    Damaged,
    /// Reading or writing a file failed.
    #[error("{0}")]
    Io(#[from] io::Error),
}

/// What the settings can do with the password.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PasswordTask {
    /// Set one where there was none.
    Set,
    /// Replace it.
    Change,
    /// Turn it off.
    Remove,
}

/// What is stored about the password: enough to check it, not to learn it.
#[derive(Serialize, Deserialize)]
struct Record {
    version: u32,
    memory_kib: u32,
    iterations: u32,
    parallelism: u32,
    salt: String,
    /// The random key, encrypted with the one derived from the password.
    key: String,
}

impl Record {
    fn new(password: &str, key: &Key) -> Result<Self, PasswordError> {
        if password.chars().count() < MIN_LENGTH {
            return Err(PasswordError::TooShort);
        }
        let salt: [u8; 16] = random()?;
        let wrapping = argon2id(password.as_bytes(), &salt, &COST).map_err(crypto_failed)?;
        let sealed = Gcm::new(&*wrapping).and_then(|gcm| gcm.seal(&**key, KEY_CONTEXT)).map_err(crypto_failed)?;
        Ok(Self {
            version: 1,
            memory_kib: COST.memory_kib,
            iterations: COST.iterations,
            parallelism: COST.parallelism,
            salt: to_hex(&salt),
            key: to_hex(&sealed),
        })
    }

    fn load(path: &Path) -> Result<Self, PasswordError> {
        match fs::read(path) {
            Ok(bytes) => serde_json::from_slice(&bytes).map_err(|_| PasswordError::Damaged),
            Err(error) if error.kind() == io::ErrorKind::NotFound => Err(PasswordError::Damaged),
            Err(error) => Err(error.into()),
        }
    }

    fn save(&self, path: &Path) -> io::Result<()> {
        write_atomic(path, &serde_json::to_vec_pretty(self).map_err(io::Error::other)?)
    }

    fn open(&self, password: &str) -> Result<Key, PasswordError> {
        let cost = Argon2Settings { memory_kib: self.memory_kib, iterations: self.iterations, parallelism: self.parallelism };
        let (Some(salt), Some(sealed)) = (from_hex(&self.salt), from_hex(&self.key)) else { return Err(PasswordError::Damaged) };
        if self.version != 1 || !cost.is_acceptable() || salt.len() != 16 {
            return Err(PasswordError::Damaged);
        }
        let wrapping = argon2id(password.as_bytes(), &salt, &cost).map_err(crypto_failed)?;
        let gcm = Gcm::new(&*wrapping).map_err(crypto_failed)?;
        let plain = Zeroizing::new(gcm.open_sealed(&sealed, KEY_CONTEXT).map_err(|_| PasswordError::Wrong)?);
        let mut key = Key::default();
        if plain.len() != key.len() {
            return Err(PasswordError::Damaged);
        }
        key.copy_from_slice(&plain);
        Ok(key)
    }
}

fn crypto_failed(error: ptg_core::PtgError) -> PasswordError {
    PasswordError::Io(io::Error::other(error.to_string()))
}

fn random<const N: usize>() -> io::Result<[u8; N]> {
    let mut bytes = [0u8; N];
    getrandom::fill(&mut bytes).map_err(|e| io::Error::other(e.to_string()))?;
    Ok(bytes)
}

enum State {
    /// No password is set.
    Off,
    /// A password is set and has not been entered yet.
    Locked,
    /// The password was entered.
    Open(Key),
}

impl State {
    fn seal(&self, plain: &[u8]) -> io::Result<Vec<u8>> {
        match self {
            State::Off => secure::protect(plain),
            State::Locked => Err(locked()),
            State::Open(key) => {
                let sealed = Gcm::new(&**key).and_then(|gcm| gcm.seal(plain, DATA_CONTEXT)).map_err(|e| io::Error::other(e.to_string()))?;
                secure::protect(&[MAGIC, &sealed].concat())
            }
        }
    }

    fn open(&self, sealed: &[u8]) -> io::Result<Vec<u8>> {
        // Nothing saved is read before the password, not even what is not encrypted with it yet.
        if matches!(self, State::Locked) {
            return Err(locked());
        }
        let data = Zeroizing::new(secure::unprotect(sealed)?);
        match (data.strip_prefix(MAGIC), self) {
            (None, _) => Ok(data.to_vec()),
            (Some(inner), State::Open(key)) => {
                Gcm::new(&**key).and_then(|gcm| gcm.open_sealed(inner, DATA_CONTEXT)).map_err(|e| io::Error::other(e.to_string()))
            }
            (Some(_), _) => Err(locked()),
        }
    }
}

fn locked() -> io::Error {
    io::Error::new(io::ErrorKind::PermissionDenied, "protected by the program's password")
}

/// The password of one data folder. Clones share the same state.
#[derive(Clone)]
pub struct AppLock {
    file: PathBuf,
    state: Arc<RwLock<State>>,
}

impl fmt::Debug for AppLock {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("AppLock").field("on", &self.is_on()).finish_non_exhaustive()
    }
}

impl AppLock {
    /// The password whose record is `file`; locked if there is one (or if that can't be found out).
    pub fn new(file: PathBuf) -> Self {
        let state = if matches!(file.try_exists(), Ok(false)) { State::Off } else { State::Locked };
        Self { file, state: Arc::new(RwLock::new(state)) }
    }

    fn read(&self) -> RwLockReadGuard<'_, State> {
        self.state.read().unwrap_or_else(PoisonError::into_inner)
    }

    fn write(&self) -> RwLockWriteGuard<'_, State> {
        self.state.write().unwrap_or_else(PoisonError::into_inner)
    }

    /// Whether a password is set.
    pub fn is_on(&self) -> bool {
        !matches!(*self.read(), State::Off)
    }

    /// Whether a password is set and has not been entered since the program started.
    pub fn is_locked(&self) -> bool {
        matches!(*self.read(), State::Locked)
    }

    /// Encrypts `plain` for this Windows user, and with the password's key when one is set.
    pub fn seal(&self, plain: &[u8]) -> io::Result<Vec<u8>> {
        self.read().seal(plain)
    }

    /// Reverses [`AppLock::seal`]; fails until the password was entered.
    pub fn open(&self, sealed: &[u8]) -> io::Result<Vec<u8>> {
        self.read().open(sealed)
    }

    /// Seals `plain` into `path`. The password can't be changed between the two steps, so no file
    /// is left behind that was sealed the old way.
    pub fn store(&self, path: &Path, plain: &[u8]) -> io::Result<()> {
        let state = self.read();
        write_atomic(path, &state.seal(plain)?)
    }

    /// Checks `password` and, if it is right, makes the saved files readable. `files` are the ones
    /// it protects: any that an interrupted change left without it are encrypted now.
    pub fn unlock(&self, password: &str, files: &[PathBuf]) -> Result<(), PasswordError> {
        let key = Record::load(&self.file)?.open(password)?;
        let mut state = self.write();
        *state = State::Open(key);
        if let Err(error) = seal_leftovers(&state, files) {
            log::warn!("a saved file could not be protected with the password: {error}");
        }
        Ok(())
    }

    /// Sets a password where there was none, and encrypts `files` with it.
    pub fn set(&self, password: &str, files: &[PathBuf]) -> Result<(), PasswordError> {
        let key = Zeroizing::new(random()?);
        let record = Record::new(password, &key)?;
        let mut state = self.write();
        if !matches!(*state, State::Off) {
            return Err(PasswordError::Io(io::Error::other("A password is already set.")));
        }
        // The record comes first: if the program stops here, the password is asked for and the
        // remaining files are encrypted after it.
        record.save(&self.file)?;
        let open = State::Open(key);
        let result = reseal(&state, &open, files);
        *state = open;
        result.map_err(|e| PasswordError::Io(io::Error::other(format!("The password is set, but a saved file could not be updated: {e}"))))
    }

    /// Replaces the password. The saved files stay as they are, since their key doesn't change.
    pub fn change(&self, current: &str, new: &str) -> Result<(), PasswordError> {
        let key = Record::load(&self.file)?.open(current)?;
        let record = Record::new(new, &key)?;
        let _state = self.write();
        Ok(record.save(&self.file)?)
    }

    /// Turns the password off and returns `files` to Windows' protection alone.
    pub fn remove(&self, current: &str, files: &[PathBuf]) -> Result<(), PasswordError> {
        let key = Record::load(&self.file)?.open(current)?;
        let mut state = self.write();
        // The record goes last: until every file can be read without it, the password stays.
        reseal(&State::Open(key), &State::Off, files)?;
        fs::remove_file(&self.file)?;
        *state = State::Off;
        Ok(())
    }

    /// Forgets the password without knowing it. What it protected can't be read any more, so the
    /// caller deletes those files as well.
    pub fn reset(&self) -> io::Result<()> {
        let mut state = self.write();
        match fs::remove_file(&self.file) {
            Err(error) if error.kind() != io::ErrorKind::NotFound => return Err(error),
            _ => {}
        }
        *state = State::Off;
        Ok(())
    }
}

/// Re-encrypts `files` from one state to another. A file that can't be read is left alone: it was
/// no use before either, and the program asks for what it held.
fn reseal(from: &State, to: &State, files: &[PathBuf]) -> io::Result<()> {
    for path in files {
        let Ok(sealed) = fs::read(path) else { continue };
        let Ok(plain) = from.open(&sealed).map(Zeroizing::new) else { continue };
        write_atomic(path, &to.seal(&plain)?)?;
    }
    Ok(())
}

/// Encrypts those of `files` that only Windows protects so far.
fn seal_leftovers(state: &State, files: &[PathBuf]) -> io::Result<()> {
    for path in files {
        let Ok(data) = fs::read(path).and_then(|sealed| secure::unprotect(&sealed)).map(Zeroizing::new) else { continue };
        if !data.starts_with(MAGIC) {
            write_atomic(path, &state.seal(&data)?)?;
        }
    }
    Ok(())
}

/// Lets the Telegram session file be protected the same way as everything else.
impl ptg_telegram::Protector for AppLock {
    fn protect(&self, plain: &[u8]) -> io::Result<Vec<u8>> {
        self.seal(plain)
    }
    fn unprotect(&self, sealed: &[u8]) -> io::Result<Vec<u8>> {
        self.open(sealed)
    }
    fn store(&self, path: &Path, plain: &[u8]) -> io::Result<()> {
        AppLock::store(self, path, plain)
    }
}
