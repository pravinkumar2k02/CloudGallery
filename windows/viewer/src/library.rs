//! Turns the scanned files plus the encrypted catalog into the list of photos and videos to show.

use crate::{
    error::{AppError, Res},
    source::{FileEntry, Purpose, Source, read_all, read_prefix},
};
use ptg_core::{
    PtgError, VaultKey,
    catalog::{AlbumView, CatalogObject, CatalogPerson, MediaKind, open_catalog},
    container::SealedHeader,
    hex::to_hex,
    naming::Parsed,
    object::describe_prefix,
};
use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
};
use tokio::runtime::Handle;

/// One photo or video that can be shown.
#[derive(Clone, Debug)]
pub struct Item {
    /// 32 hex digits, unique per version of a file.
    pub id: String,
    /// Name, dates, dimensions, album, favourite flag.
    pub object: CatalogObject,
    /// The files holding its parts, in part order.
    pub parts: Vec<FileEntry>,
    /// False for uploads newer than the newest catalog.
    pub listed: bool,
}

impl Item {
    /// Date shown: when taken, else when backed up.
    pub fn taken_ms(&self) -> i64 {
        self.object.taken_ms()
    }

    /// Photo or video.
    pub fn kind(&self) -> MediaKind {
        self.object.kind
    }

    /// File name.
    pub fn name(&self) -> &str {
        &self.object.metadata.display_name
    }
}

/// What the gallery shows.
pub struct Library {
    /// The unlocked key.
    pub vault: VaultKey,
    /// Vault id in hex.
    pub vault_id: String,
    /// Visible items, newest first.
    pub items: Vec<Arc<Item>>,
    /// Albums with their visible members.
    pub albums: Vec<AlbumView>,
    /// Named people with their visible photos.
    pub people: Vec<CatalogPerson>,
    /// Sequence number of the catalog that was used.
    pub catalog_sequence: i64,
    /// Items found only through part headers (uploaded after the catalog).
    pub unlisted: usize,
    /// Catalog entries whose files could not be found (deleted from the chat or beyond the scan).
    pub missing: usize,
    /// Objects the catalog marks as deleted.
    pub deleted: HashSet<String>,
}

impl Library {
    /// This library plus `fresh` items found later (uploads made while the gallery is open).
    ///
    /// Items already shown are ignored, replaced versions drop out, and each new item joins the
    /// album its metadata names. Everything else is carried over unchanged.
    pub fn with_new_items(&self, fresh: Vec<Item>) -> Library {
        let shown: HashSet<&str> = self.items.iter().map(|i| i.id.as_str()).collect();
        let fresh: Vec<Item> = fresh.into_iter().filter(|i| !shown.contains(i.id.as_str())).collect();
        let added = fresh.len();
        let mut albums = self.albums.clone();
        place_in_albums(&mut albums, fresh.iter());
        let mut all: Vec<Item> = self.items.iter().map(|i| (**i).clone()).collect();
        all.extend(fresh);
        Library {
            vault: self.vault.clone(),
            vault_id: self.vault_id.clone(),
            items: visible(all, &self.deleted).into_iter().map(Arc::new).collect(),
            albums,
            people: self.people.clone(),
            catalog_sequence: self.catalog_sequence,
            unlisted: self.unlisted + added,
            missing: self.missing,
            deleted: self.deleted.clone(),
        }
    }
}

/// New uploads are not in the catalog's album lists yet; place them by album name.
fn place_in_albums<'a>(albums: &mut [AlbumView], items: impl Iterator<Item = &'a Item>) {
    for item in items.filter(|i| !i.listed) {
        let name = &item.object.metadata.album_name;
        if let Some(album) = albums.iter_mut().find(|a| &a.name == name && !name.is_empty()) {
            album.object_ids.push(item.id.clone());
        }
    }
}

/// Progress reported while loading.
#[derive(Clone, Debug)]
pub enum Stage {
    /// Reading the encrypted index.
    ReadingCatalog,
    /// Looking up the files the index lists.
    Locating {
        /// Parts looked up so far.
        done: usize,
        /// Parts to look up.
        total: usize,
    },
    /// Reading headers of uploads newer than the index.
    CheckingNewUploads {
        /// Uploads checked so far.
        done: usize,
        /// Uploads to check.
        total: usize,
    },
}

/// A catalog file found by the scan.
#[derive(Clone, Debug)]
pub struct CatalogRef {
    /// Vault id in hex.
    pub vault_id: String,
    /// Strictly increasing per vault.
    pub sequence: i64,
    /// The file.
    pub entry: FileEntry,
}

/// Newest catalog of each vault found among `entries`, then the rest, best first.
pub fn catalogs(entries: &[FileEntry]) -> Vec<CatalogRef> {
    let mut found: Vec<CatalogRef> = entries
        .iter()
        .filter_map(|e| match &e.parsed {
            Parsed::Catalog { vault_id, sequence } => {
                Some(CatalogRef { vault_id: vault_id.clone(), sequence: *sequence, entry: e.clone() })
            }
            Parsed::MediaPart { .. } => None,
        })
        .collect();
    // The vault with the most recent upload first, then by sequence.
    let newest_per_vault: HashMap<String, i64> = found.iter().fold(HashMap::new(), |mut m, c| {
        let slot = m.entry(c.vault_id.clone()).or_insert(0);
        *slot = (*slot).max(c.entry.date);
        m
    });
    found.sort_by(|a, b| {
        newest_per_vault[&b.vault_id]
            .cmp(&newest_per_vault[&a.vault_id])
            .then_with(|| a.vault_id.cmp(&b.vault_id))
            .then_with(|| b.sequence.cmp(&a.sequence))
    });
    found
}

/// Reads the key slots from the newest catalog's header, without downloading the whole catalog.
pub fn read_catalog_header(source: &Source, catalog: &CatalogRef, handle: &Handle) -> Res<SealedHeader> {
    let file = source.open(&catalog.entry, Purpose::Header, handle)?;
    let prefix = read_prefix(file.as_ref())?;
    Ok(SealedHeader::parse(&prefix)?)
}

fn newest_by_name(entries: &[FileEntry]) -> HashMap<&str, &FileEntry> {
    let mut map: HashMap<&str, &FileEntry> = HashMap::new();
    for entry in entries {
        map.entry(entry.name.as_str())
            .and_modify(|old| {
                if entry.date > old.date {
                    *old = entry;
                }
            })
            .or_insert(entry);
    }
    map
}

/// Hides deleted items and versions replaced by a newer one; newest first.
pub fn visible(mut items: Vec<Item>, deleted: &HashSet<String>) -> Vec<Item> {
    items.retain(|i| !deleted.contains(&i.id));
    let replaced: HashSet<String> = items.iter().filter_map(|i| i.object.previous_object_id.clone()).collect();
    items.retain(|i| !replaced.contains(&i.id));
    items.sort_by(|a, b| b.taken_ms().cmp(&a.taken_ms()).then_with(|| a.id.cmp(&b.id)));
    items
}

/// Where [`load_library_keeping`] may look.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Reading {
    /// Anything that is needed is fetched.
    Everything,
    /// Only what the file list already holds: nothing is downloaded or looked up, so it is instant.
    /// Fails if the list holds no catalog; uploads whose header was never read are left out.
    KeptOnly,
}

/// Loads the library for an unlocked vault. Blocking: run it on a blocking task.
pub fn load_library(
    source: &Source,
    entries: &[FileEntry],
    vault: &VaultKey,
    handle: &Handle,
    progress: impl FnMut(Stage),
) -> Res<Library> {
    load_library_keeping(source, entries, vault, handle, Reading::Everything, progress).map(|(library, _)| library)
}

/// [`load_library`], also returning every file it used (the scan's plus those it looked up) with
/// the catalog and new-upload headers kept in them, ready to be saved for the next start.
pub fn load_library_keeping(
    source: &Source,
    entries: &[FileEntry],
    vault: &VaultKey,
    handle: &Handle,
    reading: Reading,
    mut progress: impl FnMut(Stage),
) -> Res<(Library, Vec<FileEntry>)> {
    let vault_id = to_hex(vault.id());
    let mine: Vec<CatalogRef> = catalogs(entries)
        .into_iter()
        .filter(|c| c.vault_id == vault_id && (reading == Reading::Everything || c.entry.kept().is_some()))
        .collect();
    if mine.is_empty() {
        return Err(AppError::msg("no catalog of this backup was found in the chosen place"));
    }

    progress(Stage::ReadingCatalog);
    let mut opened = None;
    let mut last_error = PtgError::CatalogCorrupted;
    for candidate in &mine {
        let attempt = source
            .open(&candidate.entry, Purpose::Stream, handle)
            .and_then(|file| read_all(file.as_ref()))
            .and_then(|bytes| Ok((open_catalog(&bytes, vault)?, bytes)));
        match attempt {
            Ok((done, bytes)) => {
                candidate.entry.keep(bytes);
                opened = Some(done);
                break;
            }
            Err(AppError::Backup(error)) => last_error = error,
            Err(other) => return Err(other),
        }
    }
    let catalog = opened.ok_or(AppError::Backup(last_error))?.catalog;

    // Files: from the scan, plus anything the catalog lists that the scan did not reach.
    let mut files: Vec<FileEntry> = entries.to_vec();
    let have: HashSet<&str> = entries.iter().map(|e| e.name.as_str()).collect();
    let absent: Vec<_> = catalog
        .objects
        .iter()
        .flat_map(|o| o.parts.iter())
        .filter(|p| !have.contains(p.file_name.as_str()))
        .collect();
    if !absent.is_empty() && reading == Reading::Everything {
        progress(Stage::Locating { done: 0, total: absent.len() });
        let found = handle.block_on(source.fetch_listed(&absent, |done, total| progress(Stage::Locating { done, total })))?;
        progress(Stage::Locating { done: absent.len(), total: absent.len() });
        files.extend(found);
    }
    let listed_ids: HashSet<&str> = catalog.objects.iter().map(|o| o.object_id.as_str()).collect();
    // What gets saved must not grow with every index the phone writes: older catalogs are dropped,
    // and so are the kept headers of uploads this catalog now lists (it says all about them).
    files.retain(|f| !matches!(&f.parsed, Parsed::Catalog { vault_id: v, sequence } if *v == vault_id && *sequence < catalog.sequence));
    for file in &mut files {
        if matches!(&file.parsed, Parsed::MediaPart { object_id, .. } if listed_ids.contains(object_id.as_str())) {
            file.drop_kept();
        }
    }
    let by_name = newest_by_name(&files);

    let mut items: Vec<Item> = Vec::new();
    let mut missing = 0usize;
    for object in &catalog.objects {
        let mut parts: Vec<(u32, FileEntry)> = Vec::new();
        for part in &object.parts {
            if let Some(entry) = by_name.get(part.file_name.as_str()) {
                parts.push((part.index, (*entry).clone()));
            }
        }
        if parts.len() != object.part_count as usize {
            missing += 1;
            continue;
        }
        parts.sort_by_key(|(index, _)| *index);
        let mut object = object.clone();
        object.parts.clear();
        items.push(Item {
            id: object.object_id.clone(),
            object,
            parts: parts.into_iter().map(|(_, e)| e).collect(),
            listed: true,
        });
    }

    // Uploads newer than the catalog: group part files by object and read their headers.
    let mut unlisted_parts: HashMap<String, Vec<(u32, FileEntry)>> = HashMap::new();
    for entry in by_name.values() {
        if let Parsed::MediaPart { object_id, part_index } = &entry.parsed
            && !listed_ids.contains(object_id.as_str())
        {
            unlisted_parts.entry(object_id.clone()).or_default().push((*part_index, (*entry).clone()));
        }
    }
    let deleted: HashSet<String> = catalog.tombstones.iter().map(|t| t.object_id.clone()).collect();
    let candidates: Vec<(String, Vec<(u32, FileEntry)>)> = unlisted_parts
        .into_iter()
        .filter(|(id, _)| !deleted.contains(id))
        .filter(|(_, parts)| parts.iter().any(|(i, part)| *i == 0 && (reading == Reading::Everything || part.kept().is_some())))
        .collect();
    let total = candidates.len();
    progress(Stage::CheckingNewUploads { done: 0, total });
    let discovered = std::thread::scope(|scope| {
        let workers = 4usize.min(total.max(1));
        let chunk = total.div_ceil(workers).max(1);
        let jobs: Vec<_> = candidates
            .chunks(chunk)
            .map(|slice| {
                scope.spawn(move || {
                    slice
                        .iter()
                        .filter_map(|(id, parts)| discover(source, vault, handle, id, parts))
                        .collect::<Vec<Item>>()
                })
            })
            .collect();
        jobs.into_iter().flat_map(|j| j.join().unwrap_or_default()).collect::<Vec<Item>>()
    });
    progress(Stage::CheckingNewUploads { done: total, total });
    let unlisted = discovered.len();
    items.extend(discovered);

    let items = visible(items, &deleted);
    let shown: Vec<&CatalogObject> = items.iter().map(|i| &i.object).collect();
    let mut albums = catalog.albums(&shown);
    place_in_albums(&mut albums, items.iter());
    let present: HashSet<&str> = items.iter().map(|i| i.id.as_str()).collect();
    let people = catalog
        .people
        .iter()
        .map(|p| CatalogPerson {
            name: p.name.clone(),
            object_ids: p.object_ids.iter().filter(|id| present.contains(id.as_str())).cloned().collect(),
        })
        .filter(|p| !p.object_ids.is_empty())
        .collect();

    let library = Library {
        vault: vault.clone(),
        vault_id,
        items: items.into_iter().map(Arc::new).collect(),
        albums,
        people,
        catalog_sequence: catalog.sequence,
        unlisted,
        missing,
        deleted,
    };
    Ok((library, files))
}

/// What a look for new uploads turned up.
#[derive(Default)]
pub struct LiveUpdate {
    /// Files that were not known before.
    pub new_entries: Vec<FileEntry>,
    /// New items, read from their part headers.
    pub items: Vec<Item>,
    /// Objects tried and how many of their part files were known then, so a half-uploaded object is
    /// tried again only when more of its parts arrive.
    pub attempted: Vec<(String, usize)>,
    /// The sequence of a catalog newer than the one in use, if the phone wrote one.
    pub newer_catalog: Option<i64>,
}

/// Looks for uploads made since `known` was read, and reads their headers.
///
/// Cheap when nothing changed (one small request for Telegram). Blocking: run it on a blocking task.
pub fn check_for_new(
    source: &Source,
    library: &Library,
    handle: &Handle,
    known: &[FileEntry],
    attempted: &HashMap<String, usize>,
) -> Res<LiveUpdate> {
    let new_entries = handle.block_on(source.scan_new(known))?;
    let newer_catalog = catalogs(&new_entries)
        .into_iter()
        .filter(|c| c.vault_id == library.vault_id && c.sequence > library.catalog_sequence)
        .map(|c| c.sequence)
        .max();

    let shown: HashSet<&str> = library.items.iter().map(|i| i.id.as_str()).collect();
    let replaced: HashSet<&str> = library.items.iter().filter_map(|i| i.object.previous_object_id.as_deref()).collect();
    let mut groups: HashMap<String, Vec<(u32, FileEntry)>> = HashMap::new();
    for entry in known.iter().chain(new_entries.iter()) {
        if let Parsed::MediaPart { object_id, part_index } = &entry.parsed
            && !shown.contains(object_id.as_str())
            && !replaced.contains(object_id.as_str())
            && !library.deleted.contains(object_id)
        {
            groups.entry(object_id.clone()).or_default().push((*part_index, entry.clone()));
        }
    }
    let candidates: Vec<(String, Vec<(u32, FileEntry)>)> = groups
        .into_iter()
        .filter(|(id, parts)| parts.iter().any(|(i, _)| *i == 0) && attempted.get(id) != Some(&parts.len()))
        .collect();

    let mut update = LiveUpdate { new_entries, newer_catalog, ..LiveUpdate::default() };
    update.attempted = candidates.iter().map(|(id, parts)| (id.clone(), parts.len())).collect();
    let vault = &library.vault;
    update.items = std::thread::scope(|scope| {
        let workers = 4usize.min(candidates.len().max(1));
        let chunk = candidates.len().div_ceil(workers).max(1);
        let jobs: Vec<_> = candidates
            .chunks(chunk)
            .map(|slice| {
                scope.spawn(move || {
                    slice.iter().filter_map(|(id, parts)| discover(source, vault, handle, id, parts)).collect::<Vec<Item>>()
                })
            })
            .collect();
        jobs.into_iter().flat_map(|j| j.join().unwrap_or_default()).collect()
    });
    Ok(update)
}

fn discover(source: &Source, vault: &VaultKey, handle: &Handle, id: &str, parts: &[(u32, FileEntry)]) -> Option<Item> {
    let first = &parts.iter().find(|(i, _)| *i == 0)?.1;
    let file = source.open(first, Purpose::Header, handle).ok()?;
    let prefix = read_prefix(file.as_ref()).ok()?;
    let described = describe_prefix(&prefix, vault).ok()?;
    if described.object.object_id != id {
        return None;
    }
    first.keep(prefix);
    let mut ordered: Vec<Option<FileEntry>> = vec![None; described.header.part_count as usize];
    for (index, entry) in parts {
        if let Some(slot) = ordered.get_mut(*index as usize) {
            // Retries leave several files for one part; the newest wins.
            if slot.as_ref().is_none_or(|old| entry.date > old.date) {
                *slot = Some(entry.clone());
            }
        }
    }
    let parts: Option<Vec<FileEntry>> = ordered.into_iter().collect();
    let mut object = described.object;
    object.parts.clear();
    Some(Item { id: id.to_owned(), object, parts: parts?, listed: false })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn item(id: &str, taken: i64, previous: Option<&str>) -> Item {
        let json = format!(
            r#"{{"objectId":"{id}","version":1,"previousObjectId":{},"kind":"PHOTO","plaintextSize":1,"plaintextSha256":"{}","chunkSize":4096,"partPlaintextSize":1,"partCount":1,"metadata":{{"dateTakenMs":{taken}}}}}"#,
            previous.map_or("null".to_owned(), |p| format!("\"{p}\"")),
            "0".repeat(64),
        );
        Item { id: id.into(), object: CatalogObject::decode_from_part(json.as_bytes()).unwrap(), parts: vec![], listed: true }
    }

    #[test]
    fn replaced_and_deleted_items_are_hidden_and_the_rest_is_newest_first() {
        let a = "a".repeat(32);
        let b = "b".repeat(32);
        let c = "c".repeat(32);
        let d = "d".repeat(32);
        let items = vec![item(&a, 100, None), item(&b, 300, Some(&a)), item(&c, 200, None), item(&d, 400, None)];
        let deleted: HashSet<String> = [d.clone()].into();
        let shown: Vec<String> = visible(items, &deleted).into_iter().map(|i| i.id).collect();
        assert_eq!(shown, vec![b, c]);
    }
}
