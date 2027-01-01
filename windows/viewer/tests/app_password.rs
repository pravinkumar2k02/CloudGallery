//! The program's own password: what it protects, and that nothing opens without it.

use cloudgallery_app::{
    applock::PasswordError,
    config::{DataDir, Settings, SourceChoice},
    saved::{self, Saver},
    secure,
    source::{FileEntry, SavedEntry},
};
use ptg_core::VaultKey;
use ptg_telegram::Protector;
use std::{
    fs,
    path::{Path, PathBuf},
    sync::Arc,
};

const HASH: &str = "0123456789abcdef0123456789abcdef";

struct Folder(PathBuf);

impl Folder {
    fn new(name: &str) -> Self {
        let dir = std::env::temp_dir().join(format!("cg-password-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        Self(dir)
    }

    /// The data folder as a program started now sees it.
    fn start(&self) -> DataDir {
        DataDir::at(self.0.clone())
    }

    fn file(&self, name: &str) -> PathBuf {
        self.0.join(name)
    }

    /// Saves one of everything that is secret.
    fn fill(&self) -> DataDir {
        let data = self.start();
        data.save_api_hash(HASH).unwrap();
        data.remember_vault_key(&VaultKey::new([3; 16], [4; 32])).unwrap();
        data.lock().store(&data.session_file(), b"the telegram sign-in").unwrap();
        let saver = Saver::default();
        saver.save(saver.ticket(), &data, 7, &[entry()]).unwrap();
        data
    }
}

impl Drop for Folder {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn entry() -> FileEntry {
    let name = format!("ptg_{}_0_{}.ptg", "a".repeat(32), "b".repeat(16));
    FileEntry::from_saved(SavedEntry::Path { path: Path::new("Z:/gone").join(&name), name, size: 1, date: 2 }).unwrap()
}

fn session(data: &DataDir) -> Option<Vec<u8>> {
    data.lock().open(&fs::read(data.session_file()).ok()?).ok()
}

#[track_caller]
fn everything_opens(data: &DataDir) {
    assert_eq!(data.load_api_hash().as_deref(), Some(HASH));
    assert_eq!(data.remembered_vault_key().expect("the remembered key").export_master_key()[..], [4u8; 32]);
    assert_eq!(saved::load(data, 7).expect("the file list").len(), 1);
    assert_eq!(session(data).as_deref(), Some(&b"the telegram sign-in"[..]));
}

#[track_caller]
fn nothing_opens(data: &DataDir) {
    assert_eq!(data.load_api_hash(), None);
    assert!(data.remembered_vault_key().is_none());
    assert!(saved::load(data, 7).is_none());
    assert_eq!(session(data), None);
}

#[test]
fn with_a_password_nothing_saved_opens_before_it_is_entered() {
    let folder = Folder::new("basic");
    let data = folder.fill();
    assert!(!data.lock().is_on() && !data.lock().is_locked());
    data.set_password("open sesame").unwrap();
    assert!(data.lock().is_on() && !data.lock().is_locked(), "the running program stays open");
    everything_opens(&data);

    let next = folder.start();
    assert!(next.lock().is_locked());
    nothing_opens(&next);
    for wrong in ["", "open", "Open sesame", "open sesame "] {
        assert!(matches!(next.enter_password(wrong), Err(PasswordError::Wrong)), "{wrong:?}");
    }
    assert!(next.lock().is_locked());
    nothing_opens(&next);
    next.enter_password("open sesame").unwrap();
    everything_opens(&next);
}

#[test]
fn the_password_is_not_in_any_file() {
    let folder = Folder::new("leak");
    let data = folder.fill();
    data.set_password("correct horse").unwrap();
    for file in fs::read_dir(data.path()).unwrap().flatten().filter(|f| f.path().is_file()) {
        let bytes = fs::read(file.path()).unwrap();
        assert!(!bytes.windows(13).any(|w| w == b"correct horse"), "{:?}", file.path());
    }
}

#[test]
fn deleting_or_replacing_the_password_file_does_not_open_anything() {
    let folder = Folder::new("delete");
    folder.fill().set_password("open sesame").unwrap();
    let record = folder.file("app-password.json");

    // Someone sets a password of their own in another copy of the program and brings that file.
    let other = Folder::new("delete-other");
    other.start().set_password("mine").unwrap();
    let original = fs::read(&record).unwrap();
    fs::copy(other.file("app-password.json"), &record).unwrap();
    let swapped = folder.start();
    swapped.enter_password("mine").unwrap();
    nothing_opens(&swapped);

    fs::remove_file(&record).unwrap();
    let without = folder.start();
    assert!(!without.lock().is_on());
    nothing_opens(&without);

    // What a program that knows nothing of passwords reads (an older version) is no use either.
    let raw = secure::unprotect(&fs::read(folder.file("telegram-api-hash.bin")).unwrap()).unwrap();
    assert!(!raw.windows(HASH.len()).any(|w| w == HASH.as_bytes()));

    fs::write(&record, original).unwrap();
    let back = folder.start();
    back.enter_password("open sesame").unwrap();
    everything_opens(&back);
}

#[test]
fn changing_needs_the_current_password_and_keeps_everything() {
    let folder = Folder::new("change");
    let data = folder.fill();
    data.set_password("first one").unwrap();
    assert!(matches!(data.change_password("wrong", "second one"), Err(PasswordError::Wrong)));
    assert!(matches!(data.change_password("first one", "abc"), Err(PasswordError::TooShort)));
    data.change_password("first one", "second one").unwrap();
    everything_opens(&data);

    let next = folder.start();
    assert!(matches!(next.enter_password("first one"), Err(PasswordError::Wrong)));
    next.enter_password("second one").unwrap();
    everything_opens(&next);
}

#[test]
fn turning_it_off_needs_the_current_password_and_keeps_everything() {
    let folder = Folder::new("off");
    let data = folder.fill();
    data.set_password("open sesame").unwrap();
    assert!(matches!(data.remove_password("wrong"), Err(PasswordError::Wrong)));
    assert!(folder.start().lock().is_locked());
    data.remove_password("open sesame").unwrap();
    assert!(!data.lock().is_on());
    everything_opens(&data);
    let next = folder.start();
    assert!(!next.lock().is_on());
    everything_opens(&next);
    next.set_password("another one").unwrap();
    everything_opens(&next);
}

#[test]
fn nothing_is_written_while_locked_so_nothing_is_lost() {
    let folder = Folder::new("locked-write");
    folder.fill().set_password("open sesame").unwrap();
    let locked = folder.start();
    assert!(locked.save_api_hash("ffffffffffffffffffffffffffffffff").is_err());
    assert!(locked.lock().store(&locked.session_file(), b"an empty session").is_err());
    locked.enter_password("open sesame").unwrap();
    everything_opens(&locked);
}

#[test]
fn files_an_interrupted_change_left_unprotected_are_protected_after_the_password() {
    let folder = Folder::new("interrupted");
    folder.fill().set_password("open sesame").unwrap();
    // As if the program had stopped before it got to this file.
    let path = folder.file("telegram-api-hash.bin");
    fs::write(&path, secure::protect(HASH.as_bytes()).unwrap()).unwrap();

    let next = folder.start();
    assert_eq!(next.load_api_hash(), None, "not read before the password either");
    next.enter_password("open sesame").unwrap();
    everything_opens(&next);
    fs::remove_file(folder.file("app-password.json")).unwrap();
    assert_eq!(folder.start().load_api_hash(), None, "it was encrypted with the password now");
}

#[test]
fn a_damaged_password_file_keeps_the_program_locked() {
    let folder = Folder::new("damaged");
    folder.fill().set_password("open sesame").unwrap();
    let record = folder.file("app-password.json");
    let good = fs::read_to_string(&record).unwrap();
    for bad in [
        String::new(),
        "{ nonsense".to_owned(),
        good.replace("\"version\": 1", "\"version\": 9"),
        // A cost that would take all memory or hours must be refused, not tried.
        good.replace("\"memory_kib\": 65536", "\"memory_kib\": 4000000000"),
        good.replace("\"iterations\": 3", "\"iterations\": 4000000000"),
    ] {
        assert_ne!(bad, good);
        fs::write(&record, &bad).unwrap();
        let data = folder.start();
        assert!(data.lock().is_locked());
        assert!(matches!(data.enter_password("open sesame"), Err(PasswordError::Damaged)), "{bad}");
        nothing_opens(&data);
    }
}

#[test]
fn a_short_password_is_refused_and_changes_nothing() {
    let folder = Folder::new("short");
    let data = folder.fill();
    assert!(matches!(data.set_password("abc"), Err(PasswordError::TooShort)));
    assert!(!data.lock().is_on() && !folder.start().lock().is_on());
    data.set_password("ab\u{e9}\u{1f512}").unwrap(); // four characters, not bytes
    folder.start().enter_password("ab\u{e9}\u{1f512}").unwrap();
}

#[test]
fn a_forgotten_password_erases_what_the_program_saved_and_nothing_else() {
    let folder = Folder::new("forgot");
    let data = folder.fill();
    data.save_settings(&Settings { source: SourceChoice::Telegram, chat_id: Some(7), ..Settings::default() }).unwrap();
    fs::create_dir_all(data.cache_for("aa").join("thumbs")).unwrap();
    fs::write(folder.file("my notes.txt"), b"not the program's").unwrap();
    data.set_password("open sesame").unwrap();

    let locked = folder.start();
    locked.erase().unwrap();
    assert!(!locked.lock().is_on());
    let left: Vec<_> = fs::read_dir(locked.path()).unwrap().flatten().map(|f| f.file_name()).collect();
    assert_eq!(left, ["my notes.txt"]);
    let fresh = folder.start();
    assert_eq!(fresh.load_settings().source, SourceChoice::None);
    nothing_opens(&fresh);
    // And it can be used and protected again.
    folder.fill().set_password("a new one").unwrap();
    assert!(folder.start().lock().is_locked());
}

#[test]
fn a_sign_in_saved_while_the_password_changes_is_never_left_unreadable() {
    let folder = Folder::new("race");
    let data = folder.fill();
    let stop = Arc::new(std::sync::atomic::AtomicBool::new(false));
    // The Telegram connection saves its sign-in from its own thread whenever it likes.
    let writer = std::thread::spawn({
        let (stop, protector, path) = (Arc::clone(&stop), data.lock().clone(), data.session_file());
        move || {
            while !stop.load(std::sync::atomic::Ordering::Relaxed) {
                Protector::store(&protector, Path::new(&path), b"the telegram sign-in").unwrap();
            }
        }
    });
    for _ in 0..3 {
        data.set_password("open sesame").unwrap();
        everything_opens(&data);
        data.remove_password("open sesame").unwrap();
        everything_opens(&data);
    }
    data.set_password("open sesame").unwrap();
    stop.store(true, std::sync::atomic::Ordering::Relaxed);
    writer.join().unwrap();
    let next = folder.start();
    next.enter_password("open sesame").unwrap();
    everything_opens(&next);
}
