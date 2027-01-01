//! Application state, the login → scan → unlock → gallery flow, and event handling.

use crate::{
    applock::{self, PasswordError, PasswordTask},
    config::{DataDir, Settings, SourceChoice},
    error::{AppError, Res},
    jobs::{self, Event, Jobs, ThumbOutcome},
    library::{self, CatalogRef, Item, Library, Reading, Stage},
    saved::{self, Saver},
    source::{FileEntry, Source},
    thumbs::{self, ThumbCache},
    ui::{gallery::Gallery, viewer::Viewer},
    upload::{self, Candidate, FolderSink, PartSink, TelegramSink},
};
use eframe::egui;
use ptg_core::{PtgError, RecoverySecret, VaultKey, container::SealedHeader, hex::to_hex, recovery_key, vault::unlock};
use ptg_telegram::{ApiCredentials, Chat, LoginStep, ScanProgress, TelegramClient};
use std::{
    collections::{HashMap, HashSet, VecDeque},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
        mpsc::{self, Receiver},
    },
    time::{Duration, Instant},
};

/// What the window shows.
pub enum Screen {
    /// The program's own password is asked for; nothing saved is read before it.
    AppLock(AppLockForm),
    /// Choose where backups come from.
    Welcome,
    /// Telegram application credentials.
    Credentials(CredentialsForm),
    /// Telegram sign-in.
    Login(LoginForm),
    /// Choose the chat that holds the backup.
    Chats(ChatPicker),
    /// Waiting for something.
    Busy(Busy),
    /// Ask for the passphrase or recovery key.
    Unlock(UnlockForm),
    /// The photos and videos.
    Gallery,
    /// Something went wrong that needs a decision.
    Problem(Problem),
}

/// The program's own password being typed to open it.
#[derive(Default)]
pub struct AppLockForm {
    pub text: String,
    pub show: bool,
    pub busy: bool,
    pub error: Option<String>,
    /// The explanation for a forgotten password is shown.
    pub forgot: bool,
}

/// The program's own password being set, changed or turned off in the settings.
pub struct PasswordForm {
    pub task: PasswordTask,
    pub current: String,
    pub new: String,
    pub repeat: String,
    pub show: bool,
    pub busy: bool,
    pub error: Option<String>,
}

impl PasswordForm {
    pub fn new(task: PasswordTask) -> Self {
        Self { task, current: String::new(), new: String::new(), repeat: String::new(), show: false, busy: false, error: None }
    }

    /// What is wrong with what was typed, before anything is checked or saved.
    pub fn problem(&self) -> Option<String> {
        if self.task != PasswordTask::Set && self.current.is_empty() {
            return Some("Enter the current password.".into());
        }
        if self.task == PasswordTask::Remove {
            return None;
        }
        if self.new.chars().count() < applock::MIN_LENGTH {
            return Some(format!("Use at least {} characters for the new password.", applock::MIN_LENGTH));
        }
        (self.new != self.repeat).then(|| "The two new passwords are not the same.".into())
    }
}

/// Telegram credentials being typed.
#[derive(Default)]
pub struct CredentialsForm {
    pub api_id: String,
    pub api_hash: String,
    pub error: Option<String>,
}

/// Where the sign-in is.
#[derive(Clone, Debug, PartialEq)]
pub enum LoginStage {
    /// Asking for the phone number.
    Phone,
    /// Asking for the code Telegram sent.
    Code,
    /// Asking for the two-step password (with Telegram's hint).
    Password(Option<String>),
}

/// Telegram sign-in being typed.
pub struct LoginForm {
    pub stage: LoginStage,
    pub phone: String,
    pub code: String,
    pub password: String,
    pub busy: bool,
    pub error: Option<String>,
}

/// The list of chats to choose from.
pub struct ChatPicker {
    pub chats: Vec<Chat>,
    pub selected: usize,
}

/// A waiting screen.
pub struct Busy {
    pub title: String,
    pub detail: String,
}

/// How the person unlocks.
#[derive(Clone, Copy, PartialEq, Eq)]
pub enum SecretKind {
    Passphrase,
    RecoveryKey,
}

/// The unlock form.
pub struct UnlockForm {
    pub kind: SecretKind,
    pub text: String,
    pub remember: bool,
    pub busy: bool,
    pub error: Option<String>,
    pub show: bool,
}

/// A failure with choices.
pub struct Problem {
    pub title: String,
    pub detail: String,
    pub offer_deep_scan: bool,
}

/// Thumbnail state.
pub enum ThumbSlot {
    /// Being fetched; `failures` earlier attempts did not work.
    Loading { failures: u32 },
    /// Ready to draw.
    Ready { texture: egui::TextureHandle, last_used: u64 },
    /// There is no usable thumbnail, and trying again would not change that. `reason` says why.
    Missing { reason: String },
    /// Reading it failed (Telegram was busy, the connection dropped...); it is tried again at `at`
    /// while the card is on screen.
    Retry { reason: String, failures: u32, at: Instant },
    /// The backup holds no preview, so one is being made from the file itself (or waits its turn).
    /// `seen` is the last frame the card was drawn in; cards scrolled away are skipped.
    Generating { failures: u32, seen: u64 },
}

/// Previews made from the files themselves, at most this many at a time (each downloads a picture
/// or opens a video).
const MAX_GENERATING: usize = 3;
/// A card not drawn for this many frames is no longer worth making a preview for.
const GENERATING_STALE_FRAMES: u64 = 90;

/// Thumbnails that failed to read are tried again this many times, with growing pauses.
const MAX_THUMB_RETRIES: u32 = 4;

/// A batch of copies being saved.
pub struct SaveBatch {
    /// Items finished.
    pub done: usize,
    /// Items in the batch.
    pub total: usize,
    /// The item being saved now.
    pub current: String,
    /// Set to stop the batch.
    pub cancel: Arc<AtomicBool>,
}

/// An upload from this PC that is running.
pub struct UploadBatch {
    /// Set to stop; the file being sent is taken back.
    pub cancel: Arc<AtomicBool>,
    /// Files in the batch.
    pub files: usize,
    /// The latest report from the worker (none until it starts).
    pub progress: Option<upload::Progress>,
    /// When it started, for the speed shown.
    pub started: Instant,
}

/// Files chosen for upload, shown for confirmation before anything is sent.
#[derive(Default)]
pub struct UploadDraft {
    /// What will be uploaded.
    pub files: Vec<Candidate>,
    /// What was chosen but cannot be uploaded, with the reason.
    pub rejected: Vec<(String, String)>,
    /// Album the pictures are put in on the phone; empty for none.
    pub album: String,
}

/// A short message shown at the bottom.
pub struct Toast {
    pub text: String,
    pub error: bool,
    pub until: Instant,
}

/// The program.
pub struct App {
    pub jobs: Jobs,
    rx: Receiver<Event>,
    pub data: DataDir,
    pub settings: Settings,
    pub screen: Screen,
    pub telegram: Option<Arc<TelegramClient>>,
    pub source: Option<Source>,
    pub entries: Arc<Vec<FileEntry>>,
    catalog_header: Option<(CatalogRef, SealedHeader)>,
    pub vault: Option<VaultKey>,
    pub library: Option<Arc<Library>>,
    pub thumb_cache: Option<Arc<ThumbCache>>,
    pub thumbs: HashMap<String, ThumbSlot>,
    pub thumbs_in_flight: usize,
    generating: usize,
    gen_queue: VecDeque<String>,
    live: LiveState,
    pub frame: u64,
    pub gallery: Gallery,
    pub viewer: Option<Viewer>,
    pub toasts: Vec<Toast>,
    /// A batch save that is running.
    pub saving: Option<SaveBatch>,
    /// What the last batch save did, until the user closes the note about it.
    pub save_report: Option<jobs::SaveReport>,
    /// An upload from this PC that is running.
    pub uploading: Option<UploadBatch>,
    /// Files waiting for the user to confirm the upload.
    pub upload_draft: Option<UploadDraft>,
    /// What the last upload did, until the user closes the note about it.
    pub upload_report: Option<upload::Report>,
    /// The file list is the one saved last time, not from a scan in this session.
    from_saved: bool,
    saver: Arc<Saver>,
    pub show_settings: bool,
    /// The program's password being set, changed or turned off in the settings window.
    pub password_form: Option<PasswordForm>,
    pub info_open: bool,
    pub next_token: u64,
    remember_after_unlock: bool,
    #[cfg(debug_assertions)]
    test_hooks_pending: bool,
}


/// How often the open gallery looks for uploads the phone made meanwhile.
const LIVE_INTERVAL: Duration = Duration::from_secs(20);

/// Bookkeeping for the look for new uploads.
struct LiveState {
    /// A look is running.
    busy: bool,
    /// When the last one started.
    last: Instant,
    /// The user asked for this one, so say what came of it.
    manual: bool,
    /// Objects already tried, with the number of part files known then.
    attempted: HashMap<String, usize>,
    /// The newest catalog a quiet rebuild was started for, so a damaged one is not tried for ever.
    tried_catalog: i64,
    /// Objects this app uploaded itself; their arrival needs no "new item" popup after the upload's own.
    own_uploads: HashSet<String>,
}

impl LiveState {
    fn new() -> Self {
        Self { busy: false, last: Instant::now(), manual: false, attempted: HashMap::new(), tried_catalog: 0, own_uploads: HashSet::new() }
    }
}

impl App {
    /// Creates the app and starts whatever the saved settings call for.
    pub fn new(cc: &eframe::CreationContext<'_>) -> Self {
        crate::ui::style::apply(&cc.egui_ctx);
        let runtime = Arc::new(
            tokio::runtime::Builder::new_multi_thread()
                .worker_threads(3)
                .enable_all()
                .thread_name("cloudgallery-io")
                .build()
                .expect("the async runtime starts"),
        );
        let (tx, rx) = mpsc::channel();
        let data = DataDir::locate();
        let settings = data.load_settings();
        let mut app = Self {
            jobs: Jobs::new(runtime, tx, cc.egui_ctx.clone()),
            rx,
            data,
            settings,
            screen: Screen::Welcome,
            telegram: None,
            source: None,
            entries: Arc::new(Vec::new()),
            catalog_header: None,
            vault: None,
            library: None,
            thumb_cache: None,
            thumbs: HashMap::new(),
            thumbs_in_flight: 0,
            generating: 0,
            gen_queue: VecDeque::new(),
            live: LiveState::new(),
            frame: 0,
            gallery: Gallery::default(),
            viewer: None,
            toasts: Vec::new(),
            saving: None,
            save_report: None,
            uploading: None,
            upload_draft: None,
            upload_report: None,
            from_saved: false,
            saver: Arc::default(),
            show_settings: false,
            password_form: None,
            info_open: false,
            next_token: 1,
            remember_after_unlock: false,
            #[cfg(debug_assertions)]
            test_hooks_pending: false,
        };
        if app.data.lock().is_locked() {
            app.screen = Screen::AppLock(AppLockForm::default());
        } else {
            app.start();
        }
        app
    }

    /// Chooses the first screen from the saved settings.
    fn start(&mut self) {
        match self.settings.source.clone() {
            SourceChoice::None => self.screen = Screen::Welcome,
            SourceChoice::Folder(path) => {
                if path.is_dir() {
                    if !self.open_saved() {
                        self.source = Some(Source::Folder(path));
                        self.begin_scan(false);
                    }
                } else {
                    self.screen = Screen::Welcome;
                }
            }
            SourceChoice::Telegram => {
                if !self.open_saved() {
                    // Still connected when the window was only locked.
                    if self.telegram.is_some() { self.begin_scan(false) } else { self.connect_telegram() }
                }
            }
        }
    }

    /// Which saved file list belongs to the chosen source: the one of the Telegram chat. A folder
    /// is quick to read as it is, so none is kept for it.
    fn list_key(&self) -> Option<i64> {
        match self.settings.source {
            SourceChoice::Telegram => self.settings.chat_id,
            // Test switch (debug builds only): keep a list for a folder too, to try the whole flow without Telegram.
            SourceChoice::Folder(_) if cfg!(debug_assertions) && std::env::var_os("CLOUDGALLERY_TEST_SAVED_LIST").is_some() => Some(0),
            _ => None,
        }
    }

    /// Opens the gallery (or asks for the passphrase) from the file list saved last time, with
    /// nothing asked of Telegram first. False when there is no usable list, so the backup has to be
    /// read the long way.
    fn open_saved(&mut self) -> bool {
        let Some(key) = self.list_key() else { return false };
        let Some(files) = saved::load(&self.data, key) else { return false };
        let Some(newest) = library::catalogs(&files).into_iter().find(|c| c.entry.kept().is_some()) else { return false };
        let (source, client) = match &self.settings.source {
            SourceChoice::Folder(path) => (Source::Folder(path.clone()), None),
            _ => {
                let Some(client) = self.telegram.clone().or_else(|| self.telegram_client()) else { return false };
                (Source::Telegram { client: Arc::clone(&client), chat: key }, Some(client))
            }
        };
        let Ok(header) = library::read_catalog_header(&source, &newest, &self.jobs.handle()) else { return false };
        self.source = Some(source);
        self.entries = Arc::new(files);
        self.from_saved = true;
        // In place before the gallery opens: if the list turns out unusable, a full scan needs it.
        if let Some(client) = &client {
            self.telegram = Some(Arc::clone(client));
        }
        self.use_header(newest, header);
        if let Some(client) = client {
            // The sign-in may have been ended from another device meanwhile; find out without waiting for it.
            let jobs = self.jobs.clone();
            self.jobs.spawn(async move {
                jobs.send(Event::SignInChecked(client.is_authorized().await.map_err(AppError::from)));
            });
        }
        true
    }

    /// A connection with the saved credentials (made when first used), if there are any.
    fn telegram_client(&self) -> Option<Arc<TelegramClient>> {
        let (api_id, api_hash) = (self.settings.api_id?, self.data.load_api_hash()?);
        let _inside_runtime = self.jobs.runtime.enter();
        Some(Arc::new(TelegramClient::connect(&ApiCredentials { api_id, api_hash }, &self.data.session_file(), Arc::new(self.data.lock().clone()))))
    }

    // ---------------------------------------------------------------- the program's own password

    /// Checks the password typed on the lock screen.
    pub fn enter_password(&mut self, password: String) {
        let data = self.data.clone();
        self.jobs.blocking(move |jobs| jobs.send(Event::AppUnlocked(data.enter_password(&password))));
    }

    fn on_app_unlocked(&mut self, result: Result<(), PasswordError>) {
        let Screen::AppLock(form) = &mut self.screen else { return };
        match result {
            Ok(()) => {
                self.screen = Screen::Welcome;
                self.start();
            }
            Err(error) => {
                form.busy = false;
                form.text.clear();
                form.error = Some(error.to_string());
            }
        }
    }

    /// Sets, changes or turns off the password, as filled in in the settings.
    pub fn submit_password_form(&mut self) {
        let Some(form) = &mut self.password_form else { return };
        form.error = form.problem();
        if form.error.is_some() || form.busy {
            return;
        }
        form.busy = true;
        let (data, task, current, new) = (self.data.clone(), form.task, form.current.clone(), form.new.clone());
        self.jobs.blocking(move |jobs| {
            let result = match task {
                PasswordTask::Set => data.set_password(&new),
                PasswordTask::Change => data.change_password(&current, &new),
                PasswordTask::Remove => data.remove_password(&current),
            };
            jobs.send(Event::AppPassword(result.map(|()| task)));
        });
    }

    fn on_app_password(&mut self, result: Result<PasswordTask, PasswordError>) {
        match result {
            Ok(task) => {
                self.password_form = None;
                self.toast(
                    match task {
                        PasswordTask::Set => "Password set. It is asked for whenever Cloud Gallery opens.",
                        PasswordTask::Change => "Password changed",
                        PasswordTask::Remove => "Password turned off",
                    },
                    false,
                );
            }
            Err(error) => match &mut self.password_form {
                Some(form) => {
                    form.busy = false;
                    form.error = Some(error.to_string());
                }
                None => self.toast(error.to_string(), true),
            },
        }
    }

    /// For a forgotten password: erases what is saved on this PC and starts from the beginning.
    /// The backup is not touched.
    pub fn erase_and_start_over(&mut self) {
        self.cancel_uploading();
        self.cancel_saving();
        if let Some(client) = self.telegram.take() {
            self.jobs.spawn(async move {
                let _ = client.sign_out().await;
            });
        }
        self.saver.forget(&self.data);
        match self.data.erase() {
            Ok(()) => {
                self.settings = Settings::default();
                self.reset_session_state();
                self.screen = Screen::Welcome;
            }
            Err(error) => {
                if let Screen::AppLock(form) = &mut self.screen {
                    form.error = Some(format!("Not everything could be erased: {error}"));
                }
            }
        }
    }

    /// Keeps the key of the open backup on this PC, or forgets it.
    pub fn set_remember_unlock(&mut self, remember: bool) {
        if !remember {
            self.data.forget_vault_key();
        } else if let Some(Err(error)) = self.vault.as_ref().map(|vault| self.data.remember_vault_key(vault)) {
            return self.toast(format!("Could not remember the key: {error}"), true);
        }
        self.settings.remember_unlock = remember;
        self.save_settings();
    }

    // ---------------------------------------------------------------- helpers

    pub fn toast(&mut self, text: impl Into<String>, error: bool) {
        self.toasts.push(Toast { text: text.into(), error, until: Instant::now() + Duration::from_secs(if error { 9 } else { 4 }) });
    }

    pub fn save_settings(&mut self) {
        if let Err(error) = self.data.save_settings(&self.settings) {
            self.toast(format!("Could not save settings: {error}"), true);
        }
    }

    pub fn problem(&mut self, title: &str, detail: impl Into<String>, offer_deep_scan: bool) {
        self.screen = Screen::Problem(Problem { title: title.into(), detail: detail.into(), offer_deep_scan });
    }

    pub fn busy(&mut self, title: &str, detail: &str) {
        self.screen = Screen::Busy(Busy { title: title.into(), detail: detail.into() });
    }

    pub fn new_token(&mut self) -> u64 {
        self.next_token += 1;
        self.next_token
    }

    // ---------------------------------------------------------------- choosing a source

    pub fn choose_folder(&mut self, path: std::path::PathBuf) {
        self.settings.source = SourceChoice::Folder(path.clone());
        self.save_settings();
        self.reset_session_state();
        self.source = Some(Source::Folder(path));
        self.begin_scan(false);
    }

    pub fn choose_telegram(&mut self) {
        self.settings.source = SourceChoice::Telegram;
        self.save_settings();
        self.reset_session_state();
        self.connect_telegram();
    }

    /// Back to the start screen, forgetting what is loaded (not the saved credentials).
    pub fn back_to_welcome(&mut self) {
        self.reset_session_state();
        self.settings.source = SourceChoice::None;
        self.save_settings();
        self.screen = Screen::Welcome;
    }

    fn reset_session_state(&mut self) {
        self.viewer = None;
        self.library = None;
        self.vault = None;
        self.catalog_header = None;
        self.thumbs.clear();
        self.thumbs_in_flight = 0;
        self.thumb_cache = None;
        self.entries = Arc::new(Vec::new());
        self.gallery = Gallery::default();
        self.source = None;
        self.from_saved = false;
    }

    // ---------------------------------------------------------------- Telegram

    pub fn connect_telegram(&mut self) {
        let Some(client) = self.telegram_client() else {
            self.screen = Screen::Credentials(CredentialsForm {
                api_id: self.settings.api_id.map(|i| i.to_string()).unwrap_or_default(),
                ..Default::default()
            });
            return;
        };
        self.telegram = Some(Arc::clone(&client));
        self.busy("Connecting to Telegram", "Checking your saved sign-in…");
        let jobs = self.jobs.clone();
        self.jobs.spawn(async move {
            let result = client.is_authorized().await.map_err(AppError::from);
            jobs.send(Event::Authorized(result));
        });
    }

    pub fn save_credentials(&mut self, api_id: i32, api_hash: &str) {
        self.settings.api_id = Some(api_id);
        self.save_settings();
        if let Err(error) = self.data.save_api_hash(api_hash) {
            self.toast(format!("Could not save the credentials: {error}"), true);
        }
        self.connect_telegram();
    }

    pub fn request_code(&mut self, phone: String) {
        let Some(client) = self.telegram.clone() else { return };
        let jobs = self.jobs.clone();
        self.jobs.spawn(async move {
            jobs.send(Event::CodeSent(client.request_code(&phone).await.map_err(AppError::from)));
        });
    }

    pub fn submit_code(&mut self, code: String) {
        let Some(client) = self.telegram.clone() else { return };
        let jobs = self.jobs.clone();
        self.jobs.spawn(async move {
            jobs.send(Event::CodeChecked(client.submit_code(&code).await.map_err(AppError::from)));
        });
    }

    pub fn submit_password(&mut self, password: String) {
        let Some(client) = self.telegram.clone() else { return };
        let jobs = self.jobs.clone();
        self.jobs.spawn(async move {
            jobs.send(Event::PasswordChecked(client.submit_password(&password).await.map_err(AppError::from)));
        });
    }

    fn after_sign_in(&mut self) {
        if self.settings.chat_id.is_some() {
            self.begin_scan(false);
        } else {
            self.load_chats();
        }
    }

    pub fn load_chats(&mut self) {
        let Some(client) = self.telegram.clone() else { return };
        self.busy("Reading your chats", "Looking for places a backup can be stored…");
        let jobs = self.jobs.clone();
        self.jobs.spawn(async move {
            jobs.send(Event::Chats(client.chats().await.map_err(AppError::from)));
        });
    }

    pub fn choose_chat(&mut self, chat: &Chat) {
        self.settings.chat_id = Some(chat.id);
        self.settings.chat_title = Some(chat.title.clone());
        self.save_settings();
        self.begin_scan(false);
    }

    pub fn sign_out_telegram(&mut self) {
        if let Some(client) = self.telegram.take() {
            let jobs = self.jobs.clone();
            self.jobs.spawn(async move {
                let _ = client.sign_out().await;
                drop(jobs);
            });
        }
        self.data.forget_telegram();
        self.data.forget_vault_key();
        self.saver.forget(&self.data);
        self.settings.chat_id = None;
        self.settings.chat_title = None;
        self.settings.remember_unlock = false;
        self.back_to_welcome();
    }

    // ---------------------------------------------------------------- scanning and unlocking

    pub fn begin_scan(&mut self, deep: bool) {
        let source = match (&self.settings.source, &self.telegram) {
            (SourceChoice::Folder(path), _) => Source::Folder(path.clone()),
            (SourceChoice::Telegram, Some(client)) => match self.settings.chat_id {
                Some(chat) => Source::Telegram { client: Arc::clone(client), chat },
                None => return self.load_chats(),
            },
            _ => return,
        };
        self.source = Some(source.clone());
        let detail = match &source {
            Source::Folder(path) => format!("Reading {}", path.display()),
            Source::Telegram { .. } if deep => "Reading the whole chat. This can take a while for large backups.".to_owned(),
            Source::Telegram { .. } => "Finding the newest catalog and any newer uploads…".to_owned(),
        };
        self.busy("Looking for your backup", &detail);
        let jobs = self.jobs.clone();
        self.jobs.spawn(async move {
            let progress_jobs = jobs.clone();
            let result = source.scan(deep, move |p| progress_jobs.send(Event::ScanProgress(p))).await;
            jobs.send(Event::Scanned(result));
        });
    }

    fn on_scanned(&mut self, result: Res<Vec<FileEntry>>) {
        let entries = match result {
            Ok(entries) => entries,
            Err(error) => return self.problem("Could not look for your backup", error.to_string(), false),
        };
        self.entries = Arc::new(entries);
        self.from_saved = false;
        let catalogs = library::catalogs(&self.entries);
        let Some(newest) = catalogs.first().cloned() else {
            let (where_, deep) = match &self.source {
                Some(Source::Folder(_)) => ("this folder", false),
                _ => ("this chat", true),
            };
            return self.problem(
                "No backup found",
                format!("There is no Cloud Gallery catalog in {where_}. Check that you chose the place the phone app backs up to."),
                deep,
            );
        };
        let Some(source) = self.source.clone() else { return };
        self.busy("Opening your backup", "Reading the key information…");
        let jobs = self.jobs.clone();
        self.jobs.blocking(move |jobs2| {
            let result = library::read_catalog_header(&source, &newest, &jobs2.handle()).map(|h| (newest, h));
            drop(jobs);
            match result {
                Ok(pair) => {
                    // Passed through the event as a header; the catalog ref is re-derived on arrival.
                    jobs2.send(Event::CatalogHeader(Ok(pair.1)));
                }
                Err(error) => jobs2.send(Event::CatalogHeader(Err(error))),
            }
        });
    }

    fn on_catalog_header(&mut self, result: Res<SealedHeader>) {
        let header = match result {
            Ok(header) => header,
            Err(error) => return self.problem("The backup could not be read", error.to_string(), true),
        };
        let newest = library::catalogs(&self.entries).into_iter().next();
        let Some(newest) = newest else { return };
        self.use_header(newest, header);
    }

    /// Opens the gallery with a key already held, or asks for one.
    fn use_header(&mut self, newest: CatalogRef, header: SealedHeader) {
        let vault_id = header.header.vault_id;
        self.catalog_header = Some((newest, header));

        // Already unlocked in this session (refresh), or remembered on this PC.
        let known = self
            .vault
            .clone()
            .filter(|v| *v.id() == vault_id)
            .or_else(|| if self.settings.remember_unlock { self.data.remembered_vault_key().filter(|v| *v.id() == vault_id) } else { None });
        if let Some(vault) = known {
            return self.begin_library(vault);
        }
        if self.catalog_header.as_ref().is_some_and(|(_, h)| h.header.key_slots.is_empty()) {
            return self.problem(
                "This backup cannot be opened on a PC",
                "It was made in device-bound mode: its key never left the phone that made it. \
                 On the phone, switch the backup to a passphrase (Settings → Security), let it back up again, then try here.",
                false,
            );
        }
        self.screen = Screen::Unlock(UnlockForm {
            kind: SecretKind::Passphrase,
            text: String::new(),
            remember: self.settings.remember_unlock,
            busy: false,
            error: None,
            show: false,
        });
        // Test hook for automated screenshots. Compiled into debug builds only.
        #[cfg(debug_assertions)]
        if let Ok(passphrase) = std::env::var("CLOUDGALLERY_TEST_PASSPHRASE") {
            self.try_unlock(SecretKind::Passphrase, passphrase, false);
        }
    }

    pub fn try_unlock(&mut self, kind: SecretKind, text: String, remember: bool) {
        let Some((_, header)) = self.catalog_header.as_ref().map(|(c, h)| (c.clone(), h.header.clone())) else { return };
        let secret = match kind {
            SecretKind::Passphrase => RecoverySecret::Passphrase(text),
            SecretKind::RecoveryKey => match recovery_key::parse(&text) {
                Some(key) => RecoverySecret::Key(key),
                None => {
                    if let Screen::Unlock(form) = &mut self.screen {
                        form.busy = false;
                        form.error = Some("That is not a valid recovery key. Check for a mistyped character (it has a checksum).".into());
                    }
                    return;
                }
            },
        };
        self.remember_after_unlock = remember;
        let jobs = self.jobs.clone();
        self.jobs.blocking(move |_| {
            let result = unlock(&header.vault_id, &header.key_slots, &secret).map_err(AppError::from);
            jobs.send(Event::Unlocked(result));
        });
    }

    fn on_unlocked(&mut self, result: Res<VaultKey>) {
        match result {
            Ok(vault) => {
                if self.remember_after_unlock {
                    match self.data.remember_vault_key(&vault) {
                        Ok(()) => self.settings.remember_unlock = true,
                        Err(error) => self.toast(format!("Could not remember the key: {error}"), true),
                    }
                } else {
                    self.data.forget_vault_key();
                    self.settings.remember_unlock = false;
                }
                self.save_settings();
                self.begin_library(vault);
            }
            Err(AppError::Backup(PtgError::WrongSecret)) => {
                if let Screen::Unlock(form) = &mut self.screen {
                    form.busy = false;
                    form.error = Some("That passphrase or recovery key does not open this backup.".into());
                }
            }
            Err(error) => {
                if let Screen::Unlock(form) = &mut self.screen {
                    form.busy = false;
                    form.error = Some(error.to_string());
                }
            }
        }
    }

    fn begin_library(&mut self, vault: VaultKey) {
        let Some(source) = self.source.clone() else { return };
        self.vault = Some(vault.clone());
        if self.from_saved {
            // Everything needed is in the saved list, so this takes no time and shows no waiting screen.
            match library::load_library_keeping(&source, &self.entries, &vault, &self.jobs.handle(), Reading::KeptOnly, |_| {}) {
                Ok(loaded) => return self.on_library(Ok(loaded)),
                Err(error) => {
                    log::warn!("the saved file list could not be used: {error}");
                    return self.begin_scan(false);
                }
            }
        }
        self.busy("Opening your gallery", "Decrypting the catalog…");
        let entries = Arc::clone(&self.entries);
        self.jobs.blocking(move |jobs| {
            let progress_jobs = jobs.clone();
            let result = library::load_library_keeping(&source, &entries, &vault, &jobs.handle(), Reading::Everything, move |stage| {
                progress_jobs.send(Event::LibraryStage(stage));
            });
            jobs.send(Event::Library(result));
        });
    }

    fn on_library(&mut self, result: Res<(Library, Vec<FileEntry>)>) {
        match result {
            Ok((library, files)) => {
                self.entries = Arc::new(files);
                self.thumb_cache = ThumbCache::new(&self.data, &library.vault).map(Arc::new);
                self.reset_thumbs();
                self.live = LiveState::new();
                self.gallery = Gallery::default();
                self.library = Some(Arc::new(library));
                self.viewer = None;
                self.screen = Screen::Gallery;
                if self.from_saved {
                    // Look at once for what arrived while the program was closed.
                    self.look_again_soon();
                } else {
                    self.save_file_list();
                }
                #[cfg(debug_assertions)]
                {
                    self.test_hooks_pending = true;
                }
            }
            Err(AppError::Backup(PtgError::CatalogCorrupted)) => self.problem(
                "The backup catalog is damaged",
                "The newest catalog could not be verified, and no older one worked. Searching the whole chat can still find your photos.",
                true,
            ),
            Err(error) => self.problem("The gallery could not be opened", error.to_string(), true),
        }
    }

    /// Closes the gallery until the program's password is entered or, without one, locks the vault
    /// and asks for its secret again.
    pub fn lock(&mut self) {
        self.upload_draft = None;
        if self.data.lock().is_on() {
            self.reset_session_state();
            self.reset_thumbs();
            self.password_form = None;
            self.screen = Screen::AppLock(AppLockForm::default());
            return;
        }
        self.data.forget_vault_key();
        self.settings.remember_unlock = false;
        self.save_settings();
        self.viewer = None;
        self.library = None;
        self.vault = None;
        self.reset_thumbs();
        self.thumb_cache = None;
        if !self.open_saved() {
            self.begin_scan(false);
        }
    }

    /// Saves the file list for the next start, on a background thread.
    fn save_file_list(&self) {
        let (Some(chat), Some(_)) = (self.list_key(), &self.source) else { return };
        let (saver, data, files) = (Arc::clone(&self.saver), self.data.clone(), Arc::clone(&self.entries));
        let ticket = saver.ticket();
        self.jobs.blocking(move |_| {
            if let Err(error) = saver.save(ticket, &data, chat, &files) {
                log::warn!("the file list could not be saved: {error}");
            }
        });
    }

    // ---------------------------------------------------------------- thumbnails and viewing

    /// Starts loading thumbnails: first the items drawn this frame, then (in spare slots) `ahead`,
    /// the ones just beyond the screen, so they are ready by the time they scroll into view.
    pub fn request_thumbs(&mut self, ctx: &egui::Context, wanted: &[Arc<Item>], ahead: &[Arc<Item>]) {
        let (Some(source), Some(library)) = (self.source.clone(), self.library.clone()) else { return };
        // While Telegram asks for patience, more requests only queue up behind the wait.
        if let Some(pause) = self.telegram.as_ref().and_then(|t| t.throttled_for()) {
            ctx.request_repaint_after(pause.min(Duration::from_secs(1)));
            return;
        }
        let slots = if matches!(source, Source::Telegram { .. }) { thumbs::SLOTS_TELEGRAM } else { thumbs::SLOTS_FOLDER };
        let plan: Vec<Arc<Item>> = thumbs::plan_loads(wanted, ahead, self.thumbs_in_flight, slots, |item| self.thumb_needed(&item.id))
            .into_iter()
            .cloned()
            .collect();
        for item in plan {
            let failures = match self.thumbs.get(&item.id) {
                Some(ThumbSlot::Retry { failures, .. }) => *failures,
                _ => 0,
            };
            self.thumbs.insert(item.id.clone(), ThumbSlot::Loading { failures });
            self.thumbs_in_flight += 1;
            let (source, vault, cache) = (source.clone(), library.vault.clone(), self.thumb_cache.clone());
            self.jobs.blocking(move |jobs| jobs::load_thumbnail(jobs, &source, &item, &vault, cache.as_ref()));
        }
    }

    // ---------------------------------------------------------------- new uploads while open

    /// Looks for new uploads right now instead of waiting for the timer.
    pub fn check_now(&mut self) {
        self.live.manual = true;
        self.look_again_soon();
        if self.live.busy {
            self.toast("Already looking for new uploads…", false);
        }
    }

    /// Makes the next look for new uploads due now.
    fn look_again_soon(&mut self) {
        self.live.last = Instant::now().checked_sub(LIVE_INTERVAL).unwrap_or_else(Instant::now);
    }

    fn tick_live(&mut self, ctx: &egui::Context) {
        if !matches!(self.screen, Screen::Gallery) {
            return;
        }
        let (Some(source), Some(library)) = (self.source.clone(), self.library.clone()) else { return };
        // Keep the clock running while the window is otherwise idle.
        ctx.request_repaint_after(LIVE_INTERVAL);
        if self.live.busy || self.live.last.elapsed() < LIVE_INTERVAL {
            return;
        }
        self.live.busy = true;
        self.live.last = Instant::now();
        let entries = Arc::clone(&self.entries);
        let attempted = self.live.attempted.clone();
        let base = Arc::as_ptr(&library) as usize;
        self.jobs.blocking(move |jobs| {
            let result = library::check_for_new(&source, &library, &jobs.handle(), &entries, &attempted);
            jobs.send(Event::Live { base, result });
        });
    }

    fn on_live(&mut self, base: usize, result: Res<library::LiveUpdate>) {
        self.live.busy = false;
        let manual = std::mem::take(&mut self.live.manual);
        let current = self.library.as_ref().map(|l| Arc::as_ptr(l) as usize);
        if current != Some(base) {
            return; // the gallery was reloaded or closed meanwhile
        }
        let update = match result {
            Ok(update) => update,
            Err(error) => {
                log::warn!("looking for new uploads failed: {error}");
                if manual {
                    self.toast(format!("Could not look for new uploads: {error}"), true);
                }
                return;
            }
        };
        self.live.attempted.extend(update.attempted);
        let changed = !update.new_entries.is_empty() || !update.items.is_empty();
        if !update.new_entries.is_empty() {
            Arc::make_mut(&mut self.entries).extend(update.new_entries);
        }
        if changed {
            self.save_file_list();
        }
        let found = update.items.len();
        // The upload popup already told about files sent from this PC; only others are news.
        let from_elsewhere = update.items.iter().filter(|i| !self.live.own_uploads.contains(&i.id)).count();
        if found > 0
            && let Some(library) = self.library.clone()
        {
            self.library = Some(Arc::new(library.with_new_items(update.items)));
            if from_elsewhere > 0 {
                self.toast(
                    if from_elsewhere == 1 { "1 new item in the backup".to_owned() } else { format!("{from_elsewhere} new items in the backup") },
                    false,
                );
            }
        } else if manual {
            self.toast("No new uploads", false);
        }
        self.apply_newer_catalog();
    }

    /// When the phone has written a catalog newer than the one in use, rebuilds the gallery from it
    /// behind the one on screen, which applies the phone's edits, deletions and albums.
    fn apply_newer_catalog(&mut self) {
        let (Some(source), Some(library)) = (self.source.clone(), self.library.clone()) else { return };
        let newest = library::catalogs(&self.entries).into_iter().filter(|c| c.vault_id == library.vault_id).map(|c| c.sequence).max();
        let Some(newest) = newest.filter(|s| *s > library.catalog_sequence && *s > self.live.tried_catalog) else { return };
        self.live.tried_catalog = newest;
        // No look for new uploads runs beside this one; its answer would be for the old gallery.
        self.live.busy = true;
        let entries = Arc::clone(&self.entries);
        let base = Arc::as_ptr(&library) as usize;
        self.jobs.blocking(move |jobs| {
            let handle = jobs.handle();
            let result = library::load_library_keeping(&source, &entries, &library.vault, &handle, Reading::Everything, |_| {})
                .and_then(|(loaded, files)| {
                    let used = library::catalogs(&files)
                        .into_iter()
                        .find(|c| c.vault_id == loaded.vault_id && c.sequence == loaded.catalog_sequence)
                        .ok_or_else(|| AppError::msg("the catalog that was read is not in the list"))?;
                    let header = library::read_catalog_header(&source, &used, &handle)?;
                    Ok(Box::new((loaded, files, header)))
                });
            jobs.send(Event::Reloaded { base, result });
        });
    }

    fn on_reloaded(&mut self, base: usize, result: Res<Box<(Library, Vec<FileEntry>, SealedHeader)>>) {
        self.live.busy = false;
        if self.library.as_ref().map(|l| Arc::as_ptr(l) as usize) != Some(base) {
            return; // locked, or loaded again by hand, meanwhile
        }
        match result {
            Ok(loaded) => {
                let (library, files, header) = *loaded;
                self.entries = Arc::new(files);
                // Uploads from this PC use the newest key slots (the passphrase may have changed).
                let used = library::catalogs(&self.entries)
                    .into_iter()
                    .find(|c| c.vault_id == library.vault_id && c.sequence == library.catalog_sequence);
                if let Some(used) = used {
                    self.catalog_header = Some((used, header));
                }
                self.library = Some(Arc::new(library));
                // Uploads the new catalog does not list yet are read again by the next look.
                self.live.attempted.clear();
                self.look_again_soon();
                self.save_file_list();
            }
            Err(error) => {
                log::warn!("reading the newer catalog failed: {error}");
                self.live.tried_catalog = 0; // try again at the next look
            }
        }
    }

    /// Whether the thumbnail of `id` should be requested now: never tried, or a retry that is due.
    pub fn thumb_needed(&self, id: &str) -> bool {
        match self.thumbs.get(id) {
            None => true,
            Some(ThumbSlot::Retry { at, .. }) => Instant::now() >= *at,
            _ => false,
        }
    }

    /// A sentence about why `id` has no picture, for the tooltip; `None` when it has one or is loading.
    pub fn thumb_note(&self, id: &str) -> Option<String> {
        match self.thumbs.get(id)? {
            ThumbSlot::Missing { reason } => Some(reason.clone()),
            ThumbSlot::Retry { reason, .. } => Some(format!("The preview could not be read yet ({reason}). Trying again.")),
            ThumbSlot::Generating { .. } => Some("The backup holds no preview for this item, so one is being made from the file.".to_owned()),
            _ => None,
        }
    }

    /// Forgets thumbnails that failed, so the visible ones are requested afresh.
    pub fn retry_failed_thumbs(&mut self) {
        self.thumbs.retain(|_, slot| matches!(slot, ThumbSlot::Ready { .. } | ThumbSlot::Loading { .. } | ThumbSlot::Generating { .. }));
    }

    /// Forgets every thumbnail and all work on them (a new library, locking, a cleared cache).
    pub fn reset_thumbs(&mut self) {
        self.thumbs.clear();
        self.thumbs_in_flight = 0;
        self.generating = 0;
        self.gen_queue.clear();
    }

    /// Starts making previews for queued cards that are still on screen, a few at a time.
    fn pump_generation(&mut self) {
        let (Some(source), Some(library)) = (self.source.clone(), self.library.clone()) else { return };
        while self.generating < MAX_GENERATING {
            let Some(id) = self.gen_queue.pop_front() else { break };
            match self.thumbs.get(&id) {
                Some(ThumbSlot::Generating { seen, .. }) if self.frame.saturating_sub(*seen) <= GENERATING_STALE_FRAMES => {}
                Some(ThumbSlot::Generating { .. }) => {
                    // Scrolled away meanwhile: forget it, and it is asked for again if it comes back.
                    self.thumbs.remove(&id);
                    continue;
                }
                _ => continue,
            }
            let Some(item) = library.items.iter().find(|i| i.id == id).cloned() else {
                self.thumbs.remove(&id);
                continue;
            };
            self.generating += 1;
            let (source, vault, cache) = (source.clone(), library.vault.clone(), self.thumb_cache.clone());
            self.jobs.blocking(move |jobs| jobs::generate_thumbnail(jobs, &source, &item, &vault, cache.as_ref()));
        }
    }

    fn evict_thumbs(&mut self) {
        const KEEP: usize = 1200;
        if self.thumbs.len() <= KEEP {
            return;
        }
        let frame = self.frame;
        let mut stale: Vec<(String, u64)> = self
            .thumbs
            .iter()
            .filter_map(|(id, slot)| match slot {
                ThumbSlot::Ready { last_used, .. } if frame.saturating_sub(*last_used) > 30 => Some((id.clone(), *last_used)),
                _ => None,
            })
            .collect();
        stale.sort_by_key(|(_, used)| *used);
        for (id, _) in stale.into_iter().take(self.thumbs.len() - KEEP + 200) {
            self.thumbs.remove(&id);
        }
    }

    // ---------------------------------------------------------------- events

    fn handle(&mut self, ctx: &egui::Context, event: Event) {
        // Work that was still running when the window was locked must not open it again.
        if matches!(self.screen, Screen::AppLock(_)) && !event.concerns_a_locked_window() {
            return;
        }
        match event {
            Event::AppUnlocked(result) => self.on_app_unlocked(result),
            Event::AppPassword(result) => self.on_app_password(result),
            Event::Authorized(Ok(true)) => self.after_sign_in(),
            Event::Authorized(Ok(false)) => {
                self.screen = Screen::Login(LoginForm {
                    stage: LoginStage::Phone,
                    phone: String::new(),
                    code: String::new(),
                    password: String::new(),
                    busy: false,
                    error: None,
                });
            }
            Event::Authorized(Err(error)) => self.problem("Could not reach Telegram", error.to_string(), false),
            Event::CodeSent(result) => {
                if let Screen::Login(form) = &mut self.screen {
                    form.busy = false;
                    match result {
                        Ok(()) => {
                            form.stage = LoginStage::Code;
                            form.error = None;
                        }
                        Err(error) => form.error = Some(error.to_string()),
                    }
                }
            }
            Event::CodeChecked(result) => match result {
                Ok(LoginStep::Done) => self.after_sign_in(),
                Ok(LoginStep::PasswordNeeded(hint)) => {
                    if let Screen::Login(form) = &mut self.screen {
                        form.busy = false;
                        form.error = None;
                        form.stage = LoginStage::Password(hint);
                    }
                }
                Err(error) => {
                    if let Screen::Login(form) = &mut self.screen {
                        form.busy = false;
                        form.error = Some(error.to_string());
                    }
                }
            },
            Event::PasswordChecked(result) => match result {
                Ok(()) => self.after_sign_in(),
                Err(error) => {
                    if let Screen::Login(form) = &mut self.screen {
                        form.busy = false;
                        form.error = Some(error.to_string());
                    }
                }
            },
            Event::Chats(Ok(chats)) => {
                let selected = self
                    .settings
                    .chat_id
                    .and_then(|id| chats.iter().position(|c| c.id == id))
                    .unwrap_or(0);
                self.screen = Screen::Chats(ChatPicker { chats, selected });
            }
            Event::Chats(Err(error)) => self.problem("Could not read your chats", error.to_string(), false),
            Event::ScanProgress(ScanProgress { messages, files }) => {
                if let Screen::Busy(busy) = &mut self.screen {
                    busy.detail = format!("Looked at {messages} messages, found {files} backup files…");
                }
            }
            Event::Scanned(result) => self.on_scanned(result),
            Event::CatalogHeader(result) => self.on_catalog_header(result),
            Event::Unlocked(result) => self.on_unlocked(result),
            Event::LibraryStage(stage) => {
                if let Screen::Busy(busy) = &mut self.screen {
                    busy.detail = match stage {
                        Stage::ReadingCatalog => "Decrypting the catalog…".into(),
                        Stage::Locating { done, total } => format!("Locating {total} files ({done} done)… A big backup can take a few minutes."),
                        Stage::CheckingNewUploads { done, total } => format!("Checking {total} new uploads ({done} done)…"),
                    };
                }
            }
            Event::Library(result) => self.on_library(result),
            Event::Reloaded { base, result } => self.on_reloaded(base, result),
            Event::SignInChecked(Ok(true)) => {}
            Event::SignInChecked(Ok(false)) => {
                // Signed out from another device: nothing saved is shown to someone no longer signed in.
                self.reset_session_state();
                self.handle(ctx, Event::Authorized(Ok(false)));
            }
            Event::SignInChecked(Err(error)) => {
                log::warn!("could not reach Telegram: {error}");
                if self.from_saved {
                    self.toast("Telegram cannot be reached, so this is the list saved on this PC", false);
                }
            }
            Event::Live { base, result } => self.on_live(base, result),
            Event::Thumb { id, outcome, generated } => {
                if generated {
                    self.generating = self.generating.saturating_sub(1);
                } else {
                    self.thumbs_in_flight = self.thumbs_in_flight.saturating_sub(1);
                }
                let earlier = match self.thumbs.get(&id) {
                    Some(ThumbSlot::Loading { failures } | ThumbSlot::Generating { failures, .. }) => *failures,
                    _ => 0,
                };
                let slot = match outcome {
                    ThumbOutcome::Ready(image) => ThumbSlot::Ready {
                        texture: ctx.load_texture(format!("thumb-{id}"), image, egui::TextureOptions::LINEAR),
                        last_used: self.frame,
                    },
                    ThumbOutcome::Final(reason) => ThumbSlot::Missing { reason },
                    ThumbOutcome::Generate => {
                        self.gen_queue.push_back(id.clone());
                        ThumbSlot::Generating { failures: earlier, seen: self.frame }
                    }
                    ThumbOutcome::Retry(reason) if earlier < MAX_THUMB_RETRIES => {
                        // 3 s, 9 s, 27 s, 81 s: long enough for Telegram to calm down.
                        let pause = Duration::from_secs(3 * 3u64.pow(earlier));
                        ctx.request_repaint_after(pause);
                        ThumbSlot::Retry { reason, failures: earlier + 1, at: Instant::now() + pause }
                    }
                    ThumbOutcome::Retry(reason) => ThumbSlot::Missing { reason: format!("Could not be read from the backup: {reason}") },
                };
                self.thumbs.insert(id, slot);
            }
            Event::Picture { token, result } => self.on_picture(ctx, token, result),
            Event::VideoReady { token, reader } => self.on_video_ready(ctx, token, reader),
            Event::Saved(result) => match result {
                Ok(path) => self.toast(format!("Saved a verified copy to {}", path.display()), false),
                Err(error) => self.toast(format!("Could not save the copy: {error}"), true),
            },
            Event::SaveProgress { done, total, name } => {
                if let Some(batch) = &mut self.saving {
                    batch.done = done;
                    batch.total = total;
                    batch.current = name;
                }
            }
            Event::UploadProgress(progress) => {
                if let Some(batch) = &mut self.uploading {
                    batch.progress = Some(progress);
                }
            }
            Event::Uploaded(report) => {
                self.uploading = None;
                if !report.uploaded.is_empty() {
                    // Show the new files in the gallery now instead of at the next timer tick.
                    self.live.own_uploads.extend(report.uploaded.iter().map(|u| u.object_id.clone()));
                    self.live.last = Instant::now().checked_sub(LIVE_INTERVAL).unwrap_or_else(Instant::now);
                }
                // A clean batch only needs a short popup; failures keep the full report with reasons.
                match report.popup_text() {
                    Some(text) => self.toast(text, false),
                    None => self.upload_report = Some(report),
                }
            }
            Event::SavedMany(report) => {
                self.saving = None;
                if report.failed.is_empty() && !report.cancelled {
                    let n = report.saved.len();
                    self.toast(format!("Saved {n} verified cop{} to {}", if n == 1 { "y" } else { "ies" }, report.folder.display()), false);
                    self.gallery.clear_selection();
                } else {
                    self.save_report = Some(report);
                }
            }
        }
    }

    /// Asks for a folder and saves verified copies of the selected items into it.
    pub fn save_selected(&mut self) {
        if self.saving.is_some() {
            self.toast("Already saving; wait for it to finish or cancel it", false);
            return;
        }
        let (Some(source), Some(library)) = (self.source.clone(), self.library.clone()) else { return };
        let items = self.gallery.selected_items();
        if items.is_empty() {
            return;
        }
        let title = if items.len() == 1 { "Save the selected file to…".to_owned() } else { format!("Save the {} selected files to…", items.len()) };
        // Test switch (debug builds only): save here without asking, so a script can drive the window.
        #[cfg(debug_assertions)]
        let preset = std::env::var_os("CLOUDGALLERY_TEST_SAVE_DIR").map(std::path::PathBuf::from);
        #[cfg(not(debug_assertions))]
        let preset: Option<std::path::PathBuf> = None;
        let Some(folder) = preset.or_else(|| rfd::FileDialog::new().set_title(title).pick_folder()) else { return };
        let cancel = Arc::new(AtomicBool::new(false));
        self.saving = Some(SaveBatch { done: 0, total: items.len(), current: String::new(), cancel: Arc::clone(&cancel) });
        self.save_report = None;
        let vault = library.vault.clone();
        self.jobs.blocking(move |j| jobs::save_many(j, &source, &items, &vault, folder, &cancel));
    }

    /// Stops the batch save; the file being written is deleted and the rest are not started.
    pub fn cancel_saving(&mut self) {
        if let Some(batch) = &self.saving {
            batch.cancel.store(true, Ordering::Relaxed);
        }
    }

    /// How much longer Telegram has asked us to wait, as words for the window (`None` when it hasn't).
    ///
    /// Requests that hit the limit pause and repeat by themselves; this only says why things stopped.
    pub fn telegram_wait_note(&self, ctx: &egui::Context) -> Option<String> {
        let remaining = self.telegram.as_ref()?.throttled_for()?;
        ctx.request_repaint_after(Duration::from_millis(500));
        Some(format!("Telegram asked this program to slow down; continuing in {}.", wait_words(remaining)))
    }

    // ---------------------------------------------------------------- uploading from this PC

    /// Why files cannot be uploaded right now (in plain words), or `None` when they can.
    pub fn upload_blocker(&self) -> Option<String> {
        if self.uploading.is_some() {
            return Some("An upload is already running".into());
        }
        if self.source.is_none() || self.library.is_none() {
            return Some("Open a backup first".into());
        }
        if self.key_slots().is_empty() {
            return Some("This backup has no passphrase or recovery key stored in it, so files added here could not be opened with it".into());
        }
        None
    }

    /// The key slots that go into every uploaded part, taken from the backup's newest index.
    fn key_slots(&self) -> Vec<ptg_core::vault::KeySlot> {
        self.catalog_header.as_ref().map(|(_, h)| h.header.key_slots.clone()).unwrap_or_default()
    }

    /// Where uploaded files go, in words for the confirmation.
    pub fn upload_destination(&self) -> String {
        match &self.source {
            Some(Source::Folder(dir)) => format!("the folder {}", dir.display()),
            Some(Source::Telegram { .. }) => match &self.settings.chat_title {
                Some(title) => format!("your Telegram chat \u{201c}{title}\u{201d}"),
                None => "your Telegram backup chat".to_owned(),
            },
            None => "the backup".to_owned(),
        }
    }

    /// Asks for pictures and videos to upload.
    pub fn pick_files_to_upload(&mut self) {
        if let Some(reason) = self.upload_blocker() {
            self.toast(reason, true);
            return;
        }
        // Test switch (debug builds only): use these files without asking, `;` between paths.
        #[cfg(debug_assertions)]
        let preset = std::env::var_os("CLOUDGALLERY_TEST_UPLOAD_FILES")
            .map(|v| v.to_string_lossy().split(';').filter(|p| !p.is_empty()).map(std::path::PathBuf::from).collect::<Vec<_>>());
        #[cfg(not(debug_assertions))]
        let preset: Option<Vec<std::path::PathBuf>> = None;
        let paths = preset.or_else(|| {
            rfd::FileDialog::new()
                .set_title("Choose pictures and videos to add to the backup")
                .add_filter("Pictures and videos", &upload::known_extensions())
                .add_filter("All files", &["*"])
                .pick_files()
        });
        if let Some(paths) = paths {
            self.add_to_upload_draft(paths);
        }
    }

    /// Asks for a folder and adds the pictures and videos in it (and its sub-folders) to the confirmation window.
    pub fn pick_folder_to_upload(&mut self) {
        if let Some(reason) = self.upload_blocker() {
            self.toast(reason, true);
            return;
        }
        // Test switch (debug builds only): use this folder without asking.
        #[cfg(debug_assertions)]
        let preset = std::env::var_os("CLOUDGALLERY_TEST_UPLOAD_FOLDER").map(std::path::PathBuf::from);
        #[cfg(not(debug_assertions))]
        let preset: Option<std::path::PathBuf> = None;
        let folder = preset
            .or_else(|| rfd::FileDialog::new().set_title("Choose a folder: every picture and video in it is added to the backup").pick_folder());
        if let Some(folder) = folder {
            self.add_to_upload_draft(vec![folder]);
        }
    }

    /// Changes the thumbnail size; it is written to the settings file once it stops changing.
    pub fn set_thumb_size(&mut self, size: f32) {
        let size = size.clamp(crate::ui::toolbar::MIN_THUMB, crate::ui::toolbar::MAX_THUMB);
        if (size - self.settings.thumb_size).abs() > f32::EPSILON {
            self.settings.thumb_size = size;
            self.gallery.size_saver.touch();
        }
    }

    /// Adds files (or the pictures and videos inside folders) to the confirmation window.
    pub fn add_to_upload_draft(&mut self, paths: Vec<std::path::PathBuf>) {
        if let Some(reason) = self.upload_blocker() {
            self.toast(reason, true);
            return;
        }
        let (files, rejected) = upload::gather(&paths);
        let draft = self.upload_draft.get_or_insert_with(UploadDraft::default);
        for file in files {
            if !draft.files.iter().any(|f| f.path == file.path) {
                draft.files.push(file);
            }
        }
        draft.rejected.extend(rejected);
        if draft.files.is_empty() && draft.rejected.is_empty() {
            self.upload_draft = None;
        }
    }

    /// Starts uploading what the confirmation window lists.
    pub fn start_upload(&mut self) {
        if let Some(reason) = self.upload_blocker() {
            self.toast(reason, true);
            return;
        }
        let (Some(source), Some(library)) = (self.source.clone(), self.library.clone()) else { return };
        let Some(draft) = self.upload_draft.take() else { return };
        if draft.files.is_empty() {
            return;
        }
        let slots = self.key_slots();
        let destination = self.upload_destination();
        let sink: Box<dyn PartSink> = match &source {
            Source::Folder(dir) => Box::new(FolderSink(dir.clone())),
            Source::Telegram { client, chat } => Box::new(TelegramSink {
                client: Arc::clone(client),
                chat: *chat,
                handle: self.jobs.handle(),
                scratch: self.data.path().join("upload-tmp"),
            }),
        };
        let options = upload::Options { album: draft.album.trim().to_owned(), ..upload::Options::default() };
        let known: HashSet<String> = library.items.iter().map(|i| i.object.plaintext_sha256.to_ascii_lowercase()).collect();
        let cancel = Arc::new(AtomicBool::new(false));
        self.uploading = Some(UploadBatch { cancel: Arc::clone(&cancel), files: draft.files.len(), progress: None, started: Instant::now() });
        self.upload_report = None;
        let vault = library.vault.clone();
        let files = draft.files;
        self.jobs.blocking(move |j| {
            let env = upload::Env { vault: &vault, slots: &slots, sink: sink.as_ref(), cancel: &cancel };
            jobs::upload_files(j, &env, &files, &options, known, &destination);
        });
    }

    /// Stops the upload; the file being sent is taken back and the rest are not started.
    pub fn cancel_uploading(&mut self) {
        if let Some(batch) = &self.uploading {
            batch.cancel.store(true, Ordering::Relaxed);
        }
    }

    /// Stops a running upload or batch save and waits (up to 20 seconds) for it to clean up after itself.
    fn finish_background_work(&mut self) {
        if self.uploading.is_none() && self.saving.is_none() {
            return;
        }
        self.cancel_uploading();
        self.cancel_saving();
        let deadline = Instant::now() + Duration::from_secs(20);
        while (self.uploading.is_some() || self.saving.is_some()) && Instant::now() < deadline {
            match self.rx.recv_timeout(Duration::from_millis(100)) {
                Ok(Event::Uploaded(_)) => self.uploading = None,
                Ok(Event::SavedMany(_)) => self.saving = None,
                Ok(_) => {}
                Err(mpsc::RecvTimeoutError::Timeout) => {}
                Err(mpsc::RecvTimeoutError::Disconnected) => break,
            }
        }
    }

    fn poll_events(&mut self, ctx: &egui::Context) {
        while let Ok(event) = self.rx.try_recv() {
            self.handle(ctx, event);
        }
    }
}

impl eframe::App for App {
    fn logic(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        self.frame += 1;
        self.poll_events(ctx);
        self.toasts.retain(|t| t.until > Instant::now());
        if !self.toasts.is_empty() {
            ctx.request_repaint_after(Duration::from_millis(500));
        }
        self.evict_thumbs();
        self.pump_generation();
        self.tick_live(ctx);
        self.update_video(ctx);
        #[cfg(debug_assertions)]
        self.run_test_hooks(ctx);
    }

    fn ui(&mut self, ui: &mut egui::Ui, _frame: &mut eframe::Frame) {
        crate::ui::draw(self, ui);
    }

    /// Closing the window during an upload or a batch save stops it cleanly: the object being
    /// sent is taken back and the file being written is deleted, instead of being left half done.
    fn on_exit(&mut self, _gl: Option<&eframe::glow::Context>) {
        self.finish_background_work();
        if let Some(client) = self.telegram.take() {
            client.shutdown();
        }
    }
}

/// Short text for a vault id, for display.
pub fn short_id(id: &[u8; 16]) -> String {
    to_hex(&id[..4])
}

#[cfg(debug_assertions)]
impl App {
    /// Debug-only: lets a script put the window in a known state for screenshots.
    /// `CLOUDGALLERY_TEST_FILTER` = photos|videos|favorites|album:<name>, `CLOUDGALLERY_TEST_SEARCH`,
    /// `CLOUDGALLERY_TEST_OPEN` = index in the visible list, `CLOUDGALLERY_TEST_INFO` = 1.
    fn run_test_hooks(&mut self, ctx: &egui::Context) {
        if !self.test_hooks_pending || self.library.is_none() {
            return;
        }
        self.test_hooks_pending = false;
        use crate::ui::gallery::Filter;
        if let Ok(filter) = std::env::var("CLOUDGALLERY_TEST_FILTER") {
            self.gallery.filter = match filter.as_str() {
                "photos" => Filter::Photos,
                "videos" => Filter::Videos,
                "favorites" => Filter::Favorites,
                other => match other.strip_prefix("album:") {
                    Some(name) => self
                        .library
                        .as_ref()
                        .and_then(|l| l.albums.iter().find(|a| a.name == name))
                        .map_or(Filter::All, |a| Filter::Album(a.id.clone())),
                    None => Filter::All,
                },
            };
        }
        if let Ok(search) = std::env::var("CLOUDGALLERY_TEST_SEARCH") {
            self.gallery.search = search;
        }
        if let Ok(size) = std::env::var("CLOUDGALLERY_TEST_THUMB") {
            self.settings.thumb_size = size.parse().unwrap_or(150.0);
        }
        if std::env::var("CLOUDGALLERY_TEST_INFO").is_ok() {
            self.info_open = true;
        }
        // `file,files,done,total`: shows an upload at that point without sending anything.
        if let Ok(spec) = std::env::var("CLOUDGALLERY_TEST_FAKE_UPLOAD") {
            let n: Vec<u64> = spec.split(',').filter_map(|v| v.trim().parse().ok()).collect();
            if let [file, files, done, total] = n[..] {
                self.uploading = Some(UploadBatch {
                    cancel: Arc::default(),
                    files: files as usize,
                    progress: Some(upload::Progress {
                        file: file as usize,
                        files: files as usize,
                        name: "Beach sunset.jpg".into(),
                        step: upload::Step::Sending,
                        part: 0,
                        parts: 1,
                        done,
                        total,
                    }),
                    started: Instant::now(),
                });
            }
        }
        if let Ok(index) = std::env::var("CLOUDGALLERY_TEST_OPEN")
            && let Ok(index) = index.parse::<usize>()
            && let Some(library) = self.library.clone()
        {
            let oldest = self.settings.oldest_first;
            self.gallery.refresh(&library, oldest);
            self.open_viewer(ctx, index);
        }
    }
}

/// A wait as short words: seconds up to two minutes, whole minutes after that.
fn wait_words(remaining: Duration) -> String {
    let seconds = remaining.as_secs() + 1;
    if seconds >= 120 { format!("{} minutes", seconds.div_ceil(60)) } else { format!("{seconds} s") }
}

#[cfg(test)]
mod wait_words_tests {
    use super::*;

    #[test]
    fn short_waits_are_in_seconds_and_long_ones_in_minutes() {
        assert_eq!(wait_words(Duration::from_secs(30)), "31 s");
        assert_eq!(wait_words(Duration::from_millis(400)), "1 s");
        assert_eq!(wait_words(Duration::from_secs(119)), "2 minutes");
        assert_eq!(wait_words(Duration::from_secs(600)), "11 minutes");
    }
}

#[cfg(test)]
mod password_form_tests {
    use super::*;

    #[test]
    fn only_a_complete_form_is_carried_out() {
        let filled = |task, current: &str, new: &str, repeat: &str| {
            let mut form = PasswordForm::new(task);
            (form.current, form.new, form.repeat) = (current.into(), new.into(), repeat.into());
            form.problem()
        };
        assert!(filled(PasswordTask::Set, "", "", "").is_some());
        assert!(filled(PasswordTask::Set, "", "abc", "abc").unwrap().contains("at least 4"));
        assert!(filled(PasswordTask::Set, "", "abcd", "abce").unwrap().contains("not the same"));
        assert_eq!(filled(PasswordTask::Set, "", "abcd", "abcd"), None);
        assert!(filled(PasswordTask::Change, "", "abcd", "abcd").unwrap().contains("current"));
        assert_eq!(filled(PasswordTask::Change, "old1", "abcd", "abcd"), None);
        assert!(filled(PasswordTask::Remove, "", "", "").is_some());
        assert_eq!(filled(PasswordTask::Remove, "old1", "", ""), None);
    }

    #[test]
    fn results_from_the_closed_gallery_cannot_open_a_locked_window() {
        // Each of these would replace the screen that asks for the password.
        for event in [
            Event::Authorized(Ok(true)),
            Event::Authorized(Ok(false)),
            Event::SignInChecked(Ok(false)),
            Event::Scanned(Ok(Vec::new())),
            Event::Chats(Ok(Vec::new())),
            Event::Library(Err(AppError::msg("x"))),
            Event::Unlocked(Ok(VaultKey::new([1; 16], [2; 32]))),
        ] {
            assert!(!event.concerns_a_locked_window());
        }
        assert!(Event::AppUnlocked(Ok(())).concerns_a_locked_window());
        assert!(Event::AppPassword(Ok(PasswordTask::Set)).concerns_a_locked_window());
    }
}
