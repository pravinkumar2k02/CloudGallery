//! Windows data protection (DPAPI): secrets are readable only by the same Windows user on this PC.

use std::io;
use windows::Win32::{
    Foundation::{HLOCAL, LocalFree},
    Security::Cryptography::{CRYPT_INTEGER_BLOB, CryptProtectData, CryptUnprotectData},
};

/// Application-specific extra entropy, so other programs of the same user cannot trivially reuse the blobs.
const ENTROPY: &[u8] = b"CloudGallery/windows/v1";

fn blob(bytes: &[u8]) -> CRYPT_INTEGER_BLOB {
    CRYPT_INTEGER_BLOB { cbData: bytes.len() as u32, pbData: bytes.as_ptr() as *mut u8 }
}

fn take(out: CRYPT_INTEGER_BLOB) -> Vec<u8> {
    // SAFETY: DPAPI allocated `cbData` bytes at `pbData`; they are copied out and then freed.
    unsafe {
        let bytes = std::slice::from_raw_parts(out.pbData, out.cbData as usize).to_vec();
        let _ = LocalFree(Some(HLOCAL(out.pbData.cast())));
        bytes
    }
}

/// Encrypts `plain` for the current Windows user.
pub fn protect(plain: &[u8]) -> io::Result<Vec<u8>> {
    let input = blob(plain);
    let entropy = blob(ENTROPY);
    let mut output = CRYPT_INTEGER_BLOB::default();
    // SAFETY: the blobs point at live slices for the duration of the call.
    unsafe { CryptProtectData(&input, None, Some(&entropy), None, None, 0, &mut output) }
        .map_err(|e| io::Error::other(e.to_string()))?;
    Ok(take(output))
}

/// Decrypts what [`protect`] produced (fails for another user or another PC).
pub fn unprotect(sealed: &[u8]) -> io::Result<Vec<u8>> {
    let input = blob(sealed);
    let entropy = blob(ENTROPY);
    let mut output = CRYPT_INTEGER_BLOB::default();
    // SAFETY: as above.
    unsafe { CryptUnprotectData(&input, None, Some(&entropy), None, None, 0, &mut output) }
        .map_err(|e| io::Error::other(e.to_string()))?;
    Ok(take(output))
}

/// [`ptg_telegram::Protector`] backed by DPAPI.
pub struct Dpapi;

impl ptg_telegram::Protector for Dpapi {
    fn protect(&self, plain: &[u8]) -> io::Result<Vec<u8>> {
        protect(plain)
    }
    fn unprotect(&self, sealed: &[u8]) -> io::Result<Vec<u8>> {
        unprotect(sealed)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_and_tamper() {
        let sealed = protect(b"api hash").unwrap();
        assert_ne!(sealed, b"api hash");
        assert_eq!(unprotect(&sealed).unwrap(), b"api hash");
        let mut broken = sealed.clone();
        let last = broken.len() - 1;
        broken[last] ^= 1;
        assert!(unprotect(&broken).is_err());
        assert!(unprotect(b"short").is_err());
    }
}
