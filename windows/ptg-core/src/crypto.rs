//! Thin wrappers over the primitives the format uses: AES-256-GCM, HKDF-SHA-256, HMAC-SHA-256.

use crate::error::PtgError;
use aes_gcm::{
    Aes256Gcm, Nonce,
    aead::{Aead, KeyInit, Payload},
};
use hkdf::Hkdf;
use hmac::{Hmac, Mac};
use sha2::{Digest, Sha256};
use zeroize::Zeroizing;

/// AES-256 key length.
pub const KEY_BYTES: usize = 32;
/// GCM nonce length.
pub const NONCE_BYTES: usize = 12;
/// GCM tag length.
pub const TAG_BYTES: usize = 16;

/// SHA-256 over the concatenation of `pieces`.
pub fn sha256(pieces: &[&[u8]]) -> [u8; 32] {
    let mut hasher = Sha256::new();
    for piece in pieces {
        hasher.update(piece);
    }
    hasher.finalize().into()
}

/// HKDF-SHA-256 (RFC 5869) producing one 32-byte key. An empty `salt` means "no salt".
pub fn hkdf_sha256(ikm: &[u8], info: &[u8], salt: &[u8]) -> Zeroizing<[u8; KEY_BYTES]> {
    let hkdf = Hkdf::<Sha256>::new(if salt.is_empty() { None } else { Some(salt) }, ikm);
    let mut out = Zeroizing::new([0u8; KEY_BYTES]);
    hkdf.expand(info, out.as_mut_slice()).expect("32 bytes is a valid HKDF-SHA-256 output length");
    out
}

/// A keyed HMAC-SHA-256 that is fed incrementally.
pub struct HmacSha256(Hmac<Sha256>);

impl HmacSha256 {
    /// Starts a MAC under `key`.
    pub fn new(key: &[u8]) -> Self {
        Self(<Hmac<Sha256> as KeyInit>::new_from_slice(key).expect("HMAC accepts any key length"))
    }

    /// Adds data.
    pub fn update(&mut self, data: &[u8]) {
        Mac::update(&mut self.0, data);
    }

    /// The finished MAC.
    pub fn finalize(self) -> [u8; 32] {
        self.0.finalize().into_bytes().into()
    }

    /// Checks `expected` against the MAC in constant time.
    pub fn verify(self, expected: &[u8]) -> bool {
        self.0.verify_slice(expected).is_ok()
    }
}

/// AES-256-GCM opener with a fixed key (96-bit nonce, 128-bit tag).
pub struct Gcm(Aes256Gcm);

impl Gcm {
    /// Builds a cipher from a 32-byte key.
    pub fn new(key: &[u8]) -> Result<Self, PtgError> {
        Aes256Gcm::new_from_slice(key).map(Self).map_err(|_| PtgError::Corrupted)
    }

    /// Encrypts `plaintext` under a fresh random nonce and returns `nonce || ciphertext || tag`.
    ///
    /// Used for this program's own local cache and for writing new backup parts; existing
    /// containers are never rewritten.
    pub fn seal(&self, plaintext: &[u8], aad: &[u8]) -> Result<Vec<u8>, PtgError> {
        let mut nonce_bytes = [0u8; NONCE_BYTES];
        getrandom::fill(&mut nonce_bytes).map_err(|_| PtgError::Corrupted)?;
        let nonce = Nonce::try_from(&nonce_bytes[..]).map_err(|_| PtgError::Corrupted)?;
        let sealed = self
            .0
            .encrypt(&nonce, Payload { msg: plaintext, aad })
            .map_err(|_| PtgError::Corrupted)?;
        let mut out = Vec::with_capacity(NONCE_BYTES + sealed.len());
        out.extend_from_slice(&nonce_bytes);
        out.extend_from_slice(&sealed);
        Ok(out)
    }

    /// Opens what [`Gcm::seal`] produced.
    pub fn open_sealed(&self, sealed: &[u8], aad: &[u8]) -> Result<Vec<u8>, PtgError> {
        if sealed.len() < NONCE_BYTES + TAG_BYTES {
            return Err(PtgError::Corrupted);
        }
        self.open(&sealed[..NONCE_BYTES], &sealed[NONCE_BYTES..], aad)
    }

    /// Verifies the tag and returns the plaintext; any failure is [`PtgError::Corrupted`].
    pub fn open(&self, nonce: &[u8], ciphertext_and_tag: &[u8], aad: &[u8]) -> Result<Vec<u8>, PtgError> {
        let nonce = Nonce::try_from(nonce).map_err(|_| PtgError::Corrupted)?;
        self.0
            .decrypt(&nonce, Payload { msg: ciphertext_and_tag, aad })
            .map_err(|_| PtgError::Corrupted)
    }
}

/// One-shot AES-256-GCM open.
pub fn aes_gcm_open(key: &[u8], nonce: &[u8], ciphertext_and_tag: &[u8], aad: &[u8]) -> Result<Vec<u8>, PtgError> {
    Gcm::new(key)?.open(nonce, ciphertext_and_tag, aad)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::hex::{from_hex, to_hex};

    /// RFC 5869, test case 1 (the same vector the Kotlin tests use).
    #[test]
    fn hkdf_matches_rfc_5869_case_1() {
        let ikm = from_hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b").unwrap();
        let salt = from_hex("000102030405060708090a0b0c").unwrap();
        let info = from_hex("f0f1f2f3f4f5f6f7f8f9").unwrap();
        let hkdf = Hkdf::<Sha256>::new(Some(&salt), &ikm);
        let mut okm = [0u8; 42];
        hkdf.expand(&info, &mut okm).unwrap();
        assert_eq!(
            to_hex(&okm),
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"
        );
    }

    #[test]
    fn empty_salt_equals_zero_salt() {
        let a = hkdf_sha256(b"input", b"info", &[]);
        let b = hkdf_sha256(b"input", b"info", &[0u8; 32]);
        assert_eq!(*a, *b);
    }

    #[test]
    fn sealed_data_round_trips_and_detects_changes() {
        let gcm = Gcm::new(&[9u8; 32]).unwrap();
        let sealed = gcm.seal(b"thumbnail bytes", b"object-1").unwrap();
        assert_eq!(gcm.open_sealed(&sealed, b"object-1").unwrap(), b"thumbnail bytes");
        assert!(gcm.open_sealed(&sealed, b"object-2").is_err(), "bound to its context");
        let mut flipped = sealed.clone();
        *flipped.last_mut().unwrap() ^= 1;
        assert!(gcm.open_sealed(&flipped, b"object-1").is_err());
        assert_ne!(sealed, gcm.seal(b"thumbnail bytes", b"object-1").unwrap(), "fresh nonce each time");
    }

    #[test]
    fn gcm_rejects_a_flipped_bit() {
        // NIST GCM test case 14 style round trip is covered by the interop tests; here we only
        // check that authentication failures are reported.
        let key = [7u8; 32];
        let gcm = Gcm::new(&key).unwrap();
        assert!(matches!(gcm.open(&[0u8; 12], &[0u8; 16], b""), Err(PtgError::Corrupted)));
    }
}
