//! The vault master key and the portable key slots that unlock it.

use crate::{
    Result,
    crypto::{KEY_BYTES, NONCE_BYTES, aes_gcm_open, hkdf_sha256},
    error::PtgError,
    kdf::{Argon2Settings, argon2id},
};
use unicode_normalization::UnicodeNormalization;
use zeroize::Zeroizing;

/// Identifier length of a vault.
pub const ID_BYTES: usize = 16;
/// A wrapped 32-byte key: ciphertext plus the GCM tag.
pub const WRAPPED_BYTES: usize = KEY_BYTES + 16;

/// The vault master key and its public identifier.
#[derive(Clone)]
pub struct VaultKey {
    id: [u8; ID_BYTES],
    master: Zeroizing<[u8; KEY_BYTES]>,
}

impl VaultKey {
    /// Builds a key from its parts (used by tests and by unlocking).
    pub fn new(id: [u8; ID_BYTES], master: [u8; KEY_BYTES]) -> Self {
        Self { id, master: Zeroizing::new(master) }
    }

    /// The vault identifier.
    pub fn id(&self) -> &[u8; ID_BYTES] {
        &self.id
    }

    /// A purpose-specific key for this program's own use (never for decrypting backups): the
    /// master key is not used directly for anything but the backup format itself.
    pub fn derive_local_key(&self, purpose: &str) -> Zeroizing<[u8; KEY_BYTES]> {
        let info = format!("cloudgallery-windows/{purpose}");
        hkdf_sha256(&*self.master, info.as_bytes(), &self.id)
    }

    /// The master key bytes, only for sealing under a device-protected wrapper.
    pub fn export_master_key(&self) -> [u8; KEY_BYTES] {
        *self.master
    }

    /// Key that wraps per-part data keys.
    pub(crate) fn data_key_wrapping_key(&self) -> Zeroizing<[u8; KEY_BYTES]> {
        hkdf_sha256(&*self.master, b"ptg/v1/dek-wrap", &self.id)
    }
}

impl std::fmt::Debug for VaultKey {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("VaultKey(redacted)")
    }
}

/// What a key slot is wrapped by.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SlotType {
    /// Derived from a passphrase with Argon2id.
    Passphrase = 1,
    /// A random 160-bit recovery key.
    RecoveryKey = 2,
}

impl SlotType {
    /// Parses the stored identifier.
    pub fn from_id(id: u8) -> Option<Self> {
        match id {
            1 => Some(Self::Passphrase),
            2 => Some(Self::RecoveryKey),
            _ => None,
        }
    }
}

/// A portable copy of the master key, wrapped by a key derived from a user secret.
#[derive(Clone, Debug)]
pub struct KeySlot {
    /// What opens it.
    pub slot_type: SlotType,
    /// Argon2 cost (all zero for a recovery key).
    pub kdf: Argon2Settings,
    /// Salt, 8 to 64 bytes.
    pub salt: Vec<u8>,
    /// GCM nonce.
    pub nonce: [u8; NONCE_BYTES],
    /// The wrapped master key.
    pub wrapped_key: [u8; WRAPPED_BYTES],
}

/// The secret a person types.
pub enum RecoverySecret {
    /// The passphrase.
    Passphrase(String),
    /// The parsed recovery key.
    Key([u8; crate::recovery_key::KEY_BYTES]),
}

/// NFKC, so the same characters typed on different keyboards give the same bytes.
fn encode_passphrase(passphrase: &str) -> Zeroizing<Vec<u8>> {
    Zeroizing::new(passphrase.nfkc().collect::<String>().into_bytes())
}

fn slot_aad(vault_id: &[u8; ID_BYTES], slot_type: SlotType, kdf: &Argon2Settings, salt: &[u8]) -> Vec<u8> {
    let mut aad = Vec::with_capacity(4 + ID_BYTES + 1 + 12 + salt.len());
    aad.extend_from_slice(b"PTGS");
    aad.extend_from_slice(vault_id);
    aad.push(slot_type as u8);
    aad.extend_from_slice(&kdf.memory_kib.to_be_bytes());
    aad.extend_from_slice(&kdf.iterations.to_be_bytes());
    aad.extend_from_slice(&kdf.parallelism.to_be_bytes());
    aad.extend_from_slice(salt);
    aad
}

/// Opens the vault with a passphrase or recovery key using the slots from any container header.
///
/// # Errors
/// [`PtgError::NoPortableKey`] when there are no slots at all, [`PtgError::WrongSecret`] when no
/// slot of the right kind opens, [`PtgError::Corrupted`] for implausible KDF parameters.
pub fn unlock(vault_id: &[u8; ID_BYTES], slots: &[KeySlot], secret: &RecoverySecret) -> Result<VaultKey> {
    if slots.is_empty() {
        return Err(PtgError::NoPortableKey);
    }
    let wanted = match secret {
        RecoverySecret::Passphrase(_) => SlotType::Passphrase,
        RecoverySecret::Key(_) => SlotType::RecoveryKey,
    };
    for slot in slots.iter().filter(|s| s.slot_type == wanted) {
        let secret_key: Zeroizing<Vec<u8>> = match secret {
            RecoverySecret::Passphrase(text) => {
                if !slot.kdf.is_acceptable() {
                    return Err(PtgError::Corrupted);
                }
                Zeroizing::new(argon2id(&encode_passphrase(text), &slot.salt, &slot.kdf)?.to_vec())
            }
            RecoverySecret::Key(bytes) => Zeroizing::new(bytes.to_vec()),
        };
        let wrapping = hkdf_sha256(&secret_key, b"ptg/v1/slot-wrap", &slot.salt);
        let aad = slot_aad(vault_id, slot.slot_type, &slot.kdf, &slot.salt);
        if let Ok(master) = aes_gcm_open(&*wrapping, &slot.nonce, &slot.wrapped_key, &aad) {
            let master: [u8; KEY_BYTES] = master.try_into().map_err(|_| PtgError::Corrupted)?;
            return Ok(VaultKey::new(*vault_id, master));
        }
        // Try the next slot of the same type.
    }
    Err(PtgError::WrongSecret)
}
