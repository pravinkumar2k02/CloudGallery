//! The encrypted index (catalog) and the per-part object description.

use crate::{
    Result,
    container::{Category, ContainerHeader, ContainerType, decrypt_part},
    crypto::sha256,
    error::PtgError,
    hex::{from_hex, to_hex},
    vault::VaultKey,
};
use base64::{Engine, engine::general_purpose::STANDARD};
use flate2::read::GzDecoder;
use serde::{Deserialize, Serialize};
use std::{
    collections::{HashMap, HashSet},
    io::{Cursor, Read},
};

/// Largest accepted decompressed catalog.
const MAX_DECOMPRESSED_BYTES: u64 = 256 * 1024 * 1024;
/// Highest catalog schema this reader understands.
pub const SCHEMA: u32 = 1;

/// Photo or video.
#[derive(Clone, Copy, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "UPPERCASE")]
pub enum MediaKind {
    /// A still image.
    Photo,
    /// A video.
    Video,
}

/// Everything sensitive about a media item.
#[derive(Clone, Debug, Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", default)]
pub struct MediaMetadata {
    /// File name.
    pub display_name: String,
    /// MIME type.
    pub mime_type: String,
    /// Folder on the phone, for example `DCIM/Camera/`.
    pub relative_path: String,
    /// Album name.
    pub album_name: String,
    /// When the photo was taken, in milliseconds since the epoch (0 if unknown).
    pub date_taken_ms: i64,
    /// Last modification time in milliseconds.
    pub date_modified_ms: i64,
    /// Width in pixels.
    pub width: i64,
    /// Height in pixels.
    pub height: i64,
    /// Video length in milliseconds.
    pub duration_ms: i64,
    /// Marked as favourite in the app.
    pub favorite: bool,
    /// Location EXIF was withheld by the phone.
    pub location_may_be_redacted: bool,
    /// Stable backup album id.
    pub album_id: String,
}

/// Where one part lives on Telegram.
#[derive(Clone, Debug, Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", default)]
pub struct CatalogPart {
    /// Part number.
    pub index: u32,
    /// Telegram chat id as TDLib reports it.
    pub chat_id: i64,
    /// Message id as TDLib reports it (the server id shifted left by 20 bits).
    pub message_id: i64,
    /// TDLib file id string.
    pub remote_file_id: String,
    /// TDLib unique id string.
    pub unique_id: String,
    /// Remote file name.
    pub file_name: String,
    /// Size of the uploaded ciphertext.
    pub ciphertext_size: i64,
    /// Hash of the uploaded ciphertext (empty for entries rebuilt by a recovery scan).
    pub ciphertext_sha256: String,
}

/// A JPEG thumbnail padded to a fixed length, so its size says nothing about the picture.
#[derive(Clone, Debug, Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", default)]
pub struct EmbeddedPreview {
    /// Base64 JPEG.
    pub jpeg: String,
    /// Thumbnail width.
    pub width: i64,
    /// Thumbnail height.
    pub height: i64,
    /// Filler that makes every preview the same length.
    pub padding: String,
}

impl EmbeddedPreview {
    /// Largest thumbnail the app embeds.
    pub const MAX_JPEG_BYTES: usize = 30 * 1024;

    /// Wraps a small JPEG the way the phone does: the text is padded to one fixed length, so its
    /// size says nothing about the picture. `None` if `jpeg` is not a JPEG of at most
    /// [`Self::MAX_JPEG_BYTES`] or the dimensions are implausible.
    pub fn of(jpeg: &[u8], width: u32, height: u32) -> Option<Self> {
        const MAX_DIMENSION: u32 = 999_999;
        if jpeg.len() > Self::MAX_JPEG_BYTES || !jpeg.starts_with(&[0xFF, 0xD8, 0xFF]) || width > MAX_DIMENSION || height > MAX_DIMENSION {
            return None;
        }
        // Base64 length of the largest picture plus room for the two written numbers: the
        // picture, its padding and both numbers always add up to exactly this.
        const PADDED_LENGTH: usize = EmbeddedPreview::MAX_JPEG_BYTES.div_ceil(3) * 4 + 12;
        let encoded = STANDARD.encode(jpeg);
        let padding = PADDED_LENGTH.checked_sub(encoded.len() + width.to_string().len() + height.to_string().len())?;
        Some(Self { jpeg: encoded, width: i64::from(width), height: i64::from(height), padding: "0".repeat(padding) })
    }

    /// The thumbnail bytes, or `None` if they are not a plausible JPEG.
    pub fn decode(&self) -> Option<Vec<u8>> {
        let bytes = STANDARD.decode(self.jpeg.as_bytes()).ok()?;
        (bytes.len() >= 4 && bytes.len() <= Self::MAX_JPEG_BYTES && bytes.starts_with(&[0xFF, 0xD8, 0xFF]))
            .then_some(bytes)
    }
}

/// One version of one media object.
#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CatalogObject {
    /// 32 lower-case hex digits.
    pub object_id: String,
    /// Starts at 1; a changed file becomes a new version.
    pub version: i64,
    /// The version this one replaced.
    #[serde(default)]
    pub previous_object_id: Option<String>,
    /// Photo or video.
    pub kind: MediaKind,
    /// Size of the original file.
    pub plaintext_size: u64,
    /// SHA-256 of the original file, hex.
    pub plaintext_sha256: String,
    /// Chunk size of the encryption.
    pub chunk_size: u32,
    /// Plaintext size of every part but the last.
    pub part_plaintext_size: u64,
    /// Number of parts.
    pub part_count: u32,
    /// Name, dates, dimensions and album.
    #[serde(default)]
    pub metadata: MediaMetadata,
    /// When the backup was made.
    #[serde(default)]
    pub created_at_ms: i64,
    /// Where each part is (empty inside a part header).
    #[serde(default)]
    pub parts: Vec<CatalogPart>,
    /// Only in the encrypted header of the first part: a small thumbnail.
    #[serde(default)]
    pub preview: Option<EmbeddedPreview>,
}

fn is_lower_hex(text: &str, len: usize) -> bool {
    text.len() == len && text.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

impl CatalogObject {
    /// The description as stored in a part's metadata (no part list: that lives in the catalog).
    pub fn encode_for_part(&self) -> Result<Vec<u8>> {
        let mut stored = self.clone();
        stored.parts.clear();
        serde_json::to_vec(&stored).map_err(|_| PtgError::Corrupted)
    }

    /// Parses the description stored in a part's authenticated metadata.
    pub fn decode_from_part(bytes: &[u8]) -> Result<Self> {
        serde_json::from_slice(bytes).map_err(|_| PtgError::Corrupted)
    }

    /// Plausibility checks on identifiers and counts.
    pub fn is_structurally_valid(&self) -> bool {
        is_lower_hex(&self.object_id, 32)
            && self.version >= 1
            && self.part_count >= 1
            && is_lower_hex(&self.plaintext_sha256, 64)
    }

    /// True when the part list is exactly `0 until part_count`.
    pub fn has_all_parts(&self) -> bool {
        let mut indexes: Vec<u32> = self.parts.iter().map(|p| p.index).collect();
        indexes.sort_unstable();
        self.parts.len() == self.part_count as usize && indexes.iter().copied().eq(0..self.part_count)
    }

    /// The 16 identifier bytes.
    pub fn object_id_bytes(&self) -> Option<[u8; 16]> {
        from_hex(&self.object_id)?.try_into().ok()
    }

    /// Date shown in the gallery: when taken, else when backed up.
    pub fn taken_ms(&self) -> i64 {
        if self.metadata.date_taken_ms > 0 { self.metadata.date_taken_ms } else { self.created_at_ms }
    }
}

/// An item removed on another device.
#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Tombstone {
    /// The removed object.
    pub object_id: String,
    /// When it was removed.
    #[serde(default)]
    pub deleted_at_ms: i64,
}

/// A named person and the photos they appear in.
#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CatalogPerson {
    /// The name the user gave.
    pub name: String,
    /// Photos they appear in.
    #[serde(default)]
    pub object_ids: Vec<String>,
}

/// One backed-up album.
#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CatalogAlbum {
    /// Stable id.
    pub id: String,
    /// Display name.
    pub name: String,
    /// Folder on the phone.
    #[serde(default)]
    pub relative_path: String,
    /// Creation time.
    #[serde(default)]
    pub created_at_ms: i64,
    /// Last change.
    #[serde(default)]
    pub updated_at_ms: i64,
    /// Members.
    #[serde(default)]
    pub object_ids: Vec<String>,
}

impl CatalogAlbum {
    /// The id for an album known only by name and folder (backups made before ids existed).
    pub fn legacy_id(relative_path: &str, name: &str) -> String {
        let text = format!("ptg-legacy-album\n{relative_path}\n{name}");
        to_hex(&sha256(&[text.as_bytes()]))[..32].to_owned()
    }
}

/// The index of every backed-up object.
#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Catalog {
    /// Schema version.
    #[serde(default = "default_schema")]
    pub schema: u32,
    /// Vault id, hex.
    pub vault_id: String,
    /// Strictly increasing per vault.
    pub sequence: i64,
    /// When it was written.
    #[serde(default)]
    pub created_at_ms: i64,
    /// Hash of the previous catalog container.
    #[serde(default)]
    pub previous_sha256: Option<String>,
    /// The objects.
    pub objects: Vec<CatalogObject>,
    /// Objects removed elsewhere.
    #[serde(default)]
    pub tombstones: Vec<Tombstone>,
    /// Named people.
    #[serde(default)]
    pub people: Vec<CatalogPerson>,
    /// Redundant count checked after decoding.
    #[serde(default)]
    pub object_count: Option<usize>,
    /// Albums and their members.
    #[serde(default)]
    pub albums: Vec<CatalogAlbum>,
}

fn default_schema() -> u32 {
    SCHEMA
}

/// A catalog together with the header of the container it came from.
#[derive(Debug)]
pub struct OpenedCatalog {
    /// The index.
    pub catalog: Catalog,
    /// Header of its container (carries the key slots).
    pub header: ContainerHeader,
}

/// An album as shown: id, name and the visible members.
#[derive(Clone, Debug)]
pub struct AlbumView {
    /// Stable id.
    pub id: String,
    /// Display name.
    pub name: String,
    /// Visible members.
    pub object_ids: Vec<String>,
}

impl Catalog {
    /// What the gallery shows: objects that were not deleted elsewhere and were not replaced by a
    /// newer version, newest first.
    pub fn library(&self) -> Vec<&CatalogObject> {
        let deleted: HashSet<&str> = self.tombstones.iter().map(|t| t.object_id.as_str()).collect();
        let live: Vec<&CatalogObject> = self.objects.iter().filter(|o| !deleted.contains(o.object_id.as_str())).collect();
        let replaced: HashSet<&str> = live.iter().filter_map(|o| o.previous_object_id.as_deref()).collect();
        let mut shown: Vec<&CatalogObject> =
            live.into_iter().filter(|o| !replaced.contains(o.object_id.as_str())).collect();
        shown.sort_by(|a, b| b.taken_ms().cmp(&a.taken_ms()).then_with(|| a.object_id.cmp(&b.object_id)));
        shown
    }

    /// Albums among `visible`: from the catalog's album list, or derived from names for older
    /// backups, always with stable ids.
    pub fn albums(&self, visible: &[&CatalogObject]) -> Vec<AlbumView> {
        let present: HashSet<&str> = visible.iter().map(|o| o.object_id.as_str()).collect();
        let listed: Vec<&CatalogAlbum> = self
            .albums
            .iter()
            .filter(|a| is_lower_hex(&a.id, 32))
            .collect();
        let mut views: Vec<AlbumView> = if !listed.is_empty() {
            listed
                .into_iter()
                .map(|a| AlbumView {
                    id: a.id.clone(),
                    name: a.name.clone(),
                    object_ids: a.object_ids.iter().filter(|id| present.contains(id.as_str())).cloned().collect(),
                })
                .collect()
        } else {
            let mut by_id: HashMap<String, AlbumView> = HashMap::new();
            for object in visible {
                let meta = &object.metadata;
                let name = if meta.album_name.is_empty() {
                    meta.relative_path.trim_end_matches('/').rsplit('/').next().unwrap_or("").to_owned()
                } else {
                    meta.album_name.clone()
                };
                if name.is_empty() {
                    continue;
                }
                let id = if is_lower_hex(&meta.album_id, 32) {
                    meta.album_id.clone()
                } else {
                    CatalogAlbum::legacy_id(&meta.relative_path, &meta.album_name)
                };
                by_id
                    .entry(id.clone())
                    .or_insert_with(|| AlbumView { id, name, object_ids: Vec::new() })
                    .object_ids
                    .push(object.object_id.clone());
            }
            by_id.into_values().collect()
        };
        views.retain(|v| !v.object_ids.is_empty());
        views.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()).then_with(|| a.id.cmp(&b.id)));
        views
    }
}

fn gunzip_bounded(bytes: &[u8]) -> Result<Vec<u8>> {
    let mut out = Vec::new();
    GzDecoder::new(bytes)
        .take(MAX_DECOMPRESSED_BYTES + 1)
        .read_to_end(&mut out)
        .map_err(|_| PtgError::CatalogCorrupted)?;
    if out.len() as u64 > MAX_DECOMPRESSED_BYTES { Err(PtgError::CatalogCorrupted) } else { Ok(out) }
}

/// Decrypts and validates a downloaded catalog container.
pub fn open_catalog(bytes: &[u8], vault: &VaultKey) -> Result<OpenedCatalog> {
    let mut plain = Vec::new();
    let part = decrypt_part(Cursor::new(bytes), vault, &mut plain, None).map_err(|e| match e {
        PtgError::Corrupted | PtgError::MissingChunk => PtgError::CatalogCorrupted,
        other => other,
    })?;
    if part.header.container_type != ContainerType::Catalog
        || part.header.category != Category::Catalog
        || part.header.part_count != 1
    {
        return Err(PtgError::CatalogCorrupted);
    }
    let text = gunzip_bounded(&plain)?;
    let catalog: Catalog = serde_json::from_slice(&text).map_err(|_| PtgError::CatalogCorrupted)?;
    if catalog.schema > SCHEMA {
        return Err(PtgError::UnsupportedFormat(catalog.schema));
    }
    let mut ids = HashSet::new();
    let valid = from_hex(&catalog.vault_id).is_some_and(|id| id == part.header.vault_id)
        && catalog.object_count.is_none_or(|n| n == catalog.objects.len())
        && catalog.objects.iter().all(|o| o.is_structurally_valid() && o.has_all_parts() && ids.insert(o.object_id.clone()));
    if !valid {
        return Err(PtgError::CatalogCorrupted);
    }
    Ok(OpenedCatalog { catalog, header: part.header })
}
