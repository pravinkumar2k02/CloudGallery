//! Argon2id for passphrase slots, with the same accepted ranges as the Android app.

use crate::{Result, crypto::KEY_BYTES, error::PtgError};
use argon2::{Algorithm, Argon2, Params, Version};
use zeroize::Zeroizing;

/// Argon2 cost parameters as stored in a key slot.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Argon2Settings {
    /// Memory in KiB.
    pub memory_kib: u32,
    /// Number of passes.
    pub iterations: u32,
    /// Number of lanes.
    pub parallelism: u32,
}

impl Argon2Settings {
    /// Settings of a recovery-key slot: the 160-bit key needs no stretching.
    pub const NO_STRETCH: Argon2Settings = Argon2Settings { memory_kib: 0, iterations: 0, parallelism: 0 };

    /// The OWASP floor (19 MiB, t = 2) up to a ceiling that stops a tampered header from forcing
    /// an out-of-memory or hour-long derivation.
    pub fn is_acceptable(&self) -> bool {
        (19 * 1024..=256 * 1024).contains(&self.memory_kib)
            && (2..=24).contains(&self.iterations)
            && (1..=4).contains(&self.parallelism)
    }
}

/// Argon2id version 1.3 over `password` and `salt`, 32 output bytes.
pub fn argon2id(password: &[u8], salt: &[u8], settings: &Argon2Settings) -> Result<Zeroizing<[u8; KEY_BYTES]>> {
    let params = Params::new(settings.memory_kib, settings.iterations, settings.parallelism, Some(KEY_BYTES))
        .map_err(|_| PtgError::Corrupted)?;
    let argon = Argon2::new(Algorithm::Argon2id, Version::V0x13, params);
    let mut out = Zeroizing::new([0u8; KEY_BYTES]);
    argon.hash_password_into(password, salt, out.as_mut_slice()).map_err(|_| PtgError::Corrupted)?;
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::hex::to_hex;

    /// RFC 9106 section 5.3 (Argon2id, version 0x13): the reference vector. Uses a secret and
    /// associated data, which this format does not, so only the unkeyed derivation is checked
    /// here; the interop tests compare against Bouncy Castle's output for real slots.
    #[test]
    fn derivation_is_deterministic_and_salt_dependent() {
        let settings = Argon2Settings { memory_kib: 19 * 1024, iterations: 2, parallelism: 1 };
        let a = argon2id(b"password", b"somesalt-1234567", &settings).unwrap();
        let b = argon2id(b"password", b"somesalt-1234567", &settings).unwrap();
        let c = argon2id(b"password", b"somesalt-7654321", &settings).unwrap();
        assert_eq!(to_hex(&*a), to_hex(&*b));
        assert_ne!(to_hex(&*a), to_hex(&*c));
    }

    #[test]
    fn weak_or_absurd_parameters_are_refused() {
        assert!(!Argon2Settings { memory_kib: 1024, iterations: 2, parallelism: 1 }.is_acceptable());
        assert!(!Argon2Settings { memory_kib: 19 * 1024, iterations: 1, parallelism: 1 }.is_acceptable());
        assert!(!Argon2Settings { memory_kib: 19 * 1024, iterations: 2, parallelism: 9 }.is_acceptable());
        assert!(!Argon2Settings { memory_kib: u32::MAX, iterations: 2, parallelism: 1 }.is_acceptable());
        assert!(!Argon2Settings::NO_STRETCH.is_acceptable());
        assert!(Argon2Settings { memory_kib: 46 * 1024, iterations: 3, parallelism: 2 }.is_acceptable());
    }
}
