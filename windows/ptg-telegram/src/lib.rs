//! Access to a Cloud Gallery backup in the user's own Telegram account.
//!
//! The phone app stores each encrypted part as a document in "Saved Messages" or a private
//! group/channel. This crate signs in as the user (with their own `api_id` / `api_hash`), finds
//! those documents and reads byte ranges from them. The only things it writes are new encrypted
//! parts (see [`SentPart`]) and, to clean up after a failed upload, the messages it just sent
//! itself: it never edits anything and never deletes a message it did not send.

mod blocks;
mod patience;
mod session;
mod upload;

pub use blocks::{BlockFetcher, BlockReader, MAX_BLOCK, MIN_BLOCK};
pub use patience::Throttle;
pub use session::{FileSession, PlainProtector, Protector};
pub use upload::SentPart;

use grammers_client::{
    Client, SenderPool, SignInError,
    client::{LoginToken, PasswordToken},
    media::{Document, Media},
    tl::{self, Deserializable, Serializable},
};
use grammers_session::{
    Session,
    types::{PeerId, PeerRef},
};
use ptg_core::{
    hex::{from_hex, to_hex},
    naming::{self, Parsed},
};
use serde::{Deserialize, Serialize};
use std::{
    collections::VecDeque,
    path::Path,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{
    runtime::Handle,
    task::{JoinHandle, JoinSet},
};

/// Messages asked for in one request; Telegram allows at most 100.
const LOOKUP_BATCH: usize = 100;
/// Lookup requests in flight at once. Few enough not to upset Telegram's flood limits.
const LOOKUP_IN_PARALLEL: usize = 2;

/// Everything that can go wrong while talking to Telegram, in words fit for the user.
#[derive(Debug, thiserror::Error)]
pub enum TgError {
    /// Telegram refused the request.
    #[error("Telegram refused the request: {0}")]
    Rpc(String),
    /// The connection failed.
    #[error("network problem: {0}")]
    Network(String),
    /// The login code is wrong or expired.
    #[error("that code is not right")]
    InvalidCode,
    /// The two-step-verification password is wrong.
    #[error("that password is not right")]
    InvalidPassword,
    /// The step does not fit the login state.
    #[error("no login is in progress")]
    NoLogin,
    /// This phone number has no Telegram account.
    #[error("this phone number has no Telegram account; create one in the official app first")]
    SignUpRequired,
    /// The caller asked to stop.
    #[error("stopped")]
    Cancelled,
    /// Anything else.
    #[error("{0}")]
    Other(String),
}

impl From<grammers_client::InvocationError> for TgError {
    fn from(error: grammers_client::InvocationError) -> Self {
        use grammers_client::InvocationError as E;
        match error {
            E::Rpc(rpc) if rpc.name == "API_ID_INVALID" => {
                Self::Rpc("the api_id / api_hash pair was rejected; check the values from my.telegram.org".into())
            }
            E::Rpc(rpc) if rpc.name == "PHONE_NUMBER_INVALID" => Self::Rpc("that phone number is not valid".into()),
            E::Rpc(rpc) if rpc.name == "PHONE_CODE_EXPIRED" => Self::InvalidCode,
            E::Rpc(rpc) if rpc.code == 420 => {
                let seconds = rpc.value.unwrap_or(0);
                let wait = if seconds >= 120 { format!("about {} minutes", seconds.div_ceil(60)) } else { format!("{seconds} seconds") };
                Self::Rpc(format!("Telegram asks to wait {wait} before trying again; it has asked too many times in a row, so try again later"))
            }
            E::Rpc(rpc) => Self::Rpc(rpc.name),
            E::Io(io) => Self::Network(io.to_string()),
            other => Self::Other(other.to_string()),
        }
    }
}

/// The user's own Telegram application credentials (from https://my.telegram.org).
#[derive(Clone)]
pub struct ApiCredentials {
    /// Numeric application id.
    pub api_id: i32,
    /// Application hash.
    pub api_hash: String,
}

/// A place backups can live.
#[derive(Clone, Debug)]
pub struct Chat {
    /// Stable identifier (Bot API style: negative for groups and channels).
    pub id: i64,
    /// Shown to the user.
    pub title: String,
    /// What it is.
    pub kind: ChatKind,
}

/// The sort of chat.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ChatKind {
    /// The user's own "Saved Messages".
    SavedMessages,
    /// A group.
    Group,
    /// A channel.
    Channel,
}

/// One file in the chat that looks like part of a backup.
#[derive(Clone, Debug)]
pub struct RemoteFile {
    /// File name (carries object id, part index or catalog sequence).
    pub name: String,
    /// What the name says it is.
    pub parsed: Parsed,
    /// Size in bytes.
    pub size: u64,
    /// Message id inside the chat.
    pub message_id: i32,
    /// Upload time, seconds since the epoch.
    pub date: i64,
    peer: PeerRef,
    document: Document,
}

/// A [`RemoteFile`] as it can be written to disk, so a later start needs no lookups in Telegram.
///
/// The file reference inside goes stale after a while; reading such a file then asks Telegram for
/// a fresh one by itself (one small request).
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct SavedFile {
    name: String,
    size: u64,
    message_id: i32,
    date: i64,
    peer: PeerRef,
    /// The message's media as Telegram encodes it, in hex.
    media: String,
}

impl RemoteFile {
    /// This file as a record that can be stored.
    pub fn to_saved(&self) -> SavedFile {
        SavedFile {
            name: self.name.clone(),
            size: self.size,
            message_id: self.message_id,
            date: self.date,
            peer: self.peer,
            media: to_hex(&tl::enums::MessageMedia::Document(self.document.raw.clone()).to_bytes()),
        }
    }

    /// The file a record describes; `None` if the record is damaged.
    pub fn from_saved(saved: &SavedFile) -> Option<Self> {
        let bytes = from_hex(&saved.media)?;
        let tl::enums::MessageMedia::Document(raw) = tl::enums::MessageMedia::from_bytes(&bytes).ok()? else {
            return None;
        };
        Some(Self {
            name: saved.name.clone(),
            parsed: naming::parse(&saved.name)?,
            size: saved.size,
            message_id: saved.message_id,
            date: saved.date,
            peer: saved.peer,
            document: Document::from_raw_media(raw),
        })
    }
}

/// Progress of a scan.
#[derive(Clone, Copy, Debug, Default)]
pub struct ScanProgress {
    /// Messages looked at.
    pub messages: usize,
    /// Backup files recognised.
    pub files: usize,
}

/// A signed-in or signing-in Telegram connection.
pub struct TelegramClient {
    pub(crate) client: Client,
    session: Arc<FileSession>,
    runner: JoinHandle<()>,
    quit: grammers_client::sender::SenderPoolFatHandle,
    throttle: Arc<Throttle>,
    api_hash: String,
    login: Mutex<Option<LoginToken>>,
    password: Mutex<Option<PasswordToken>>,
}

/// Outcome of submitting a login code.
#[derive(Debug)]
pub enum LoginStep {
    /// Signed in.
    Done,
    /// The account has two-step verification; ask for the password (with this hint).
    PasswordNeeded(Option<String>),
}

impl TelegramClient {
    /// Connects (lazily) using the session stored at `session_path`.
    pub fn connect(credentials: &ApiCredentials, session_path: &Path, protector: Arc<dyn Protector>) -> Self {
        let session = Arc::new(FileSession::load(session_path, protector));
        // Telegram sometimes says "wait N seconds" (more often on a big backup): wait it out and carry on.
        let throttle = Arc::new(Throttle::default());
        let params = grammers_client::sender::ConnectionParams {
            retry_policy: Box::new(patience::Patient::new(Arc::clone(&throttle))),
            ..Default::default()
        };
        let pool = SenderPool::with_configuration(Arc::clone(&session), credentials.api_id, params);
        let SenderPool { runner, handle, mut updates } = pool;
        let quit = handle.clone();
        let client = Client::new(handle);
        let runner = tokio::spawn(async move {
            // Updates are never used, but must be drained so the connection never stalls.
            let drain = tokio::spawn(async move { while updates.recv().await.is_some() {} });
            runner.run().await;
            drain.abort();
        });
        Self {
            client,
            session,
            runner,
            quit,
            throttle,
            api_hash: credentials.api_hash.clone(),
            login: Mutex::new(None),
            password: Mutex::new(None),
        }
    }

    /// True when the stored session is still signed in.
    pub async fn is_authorized(&self) -> Result<bool, TgError> {
        Ok(self.client.is_authorized().await?)
    }

    /// Asks Telegram to send a login code to the phone number (international format).
    pub async fn request_code(&self, phone: &str) -> Result<(), TgError> {
        let token = self.client.request_login_code(phone.trim(), &self.api_hash).await?;
        *self.login.lock().map_err(|_| TgError::NoLogin)? = Some(token);
        Ok(())
    }

    /// Submits the code from Telegram.
    pub async fn submit_code(&self, code: &str) -> Result<LoginStep, TgError> {
        let token = self.login.lock().map_err(|_| TgError::NoLogin)?.take().ok_or(TgError::NoLogin)?;
        let result = self.client.sign_in(&token, code.trim()).await;
        match result {
            Ok(_) => Ok(LoginStep::Done),
            Err(SignInError::PasswordRequired(password)) => {
                let hint = password.hint().map(str::to_owned);
                *self.password.lock().map_err(|_| TgError::NoLogin)? = Some(password);
                Ok(LoginStep::PasswordNeeded(hint))
            }
            Err(SignInError::InvalidCode) => {
                *self.login.lock().map_err(|_| TgError::NoLogin)? = Some(token);
                Err(TgError::InvalidCode)
            }
            Err(SignInError::SignUpRequired) => Err(TgError::SignUpRequired),
            Err(SignInError::InvalidPassword(_)) => Err(TgError::InvalidPassword),
            Err(SignInError::Other(error)) => Err(error.into()),
        }
    }

    /// Submits the two-step-verification password.
    pub async fn submit_password(&self, password: &str) -> Result<(), TgError> {
        let token = self.password.lock().map_err(|_| TgError::NoLogin)?.take().ok_or(TgError::NoLogin)?;
        match self.client.check_password(token, password.as_bytes()).await {
            Ok(_) => Ok(()),
            Err(SignInError::InvalidPassword(token)) => {
                *self.password.lock().map_err(|_| TgError::NoLogin)? = Some(token);
                Err(TgError::InvalidPassword)
            }
            Err(SignInError::Other(error)) => Err(error.into()),
            Err(other) => Err(TgError::Other(other.to_string())),
        }
    }

    /// Signs out on Telegram's side and forgets the session on this PC.
    pub async fn sign_out(&self) -> Result<(), TgError> {
        let result = self.client.sign_out().await;
        self.session.wipe();
        result.map(|_| ()).map_err(TgError::from)
    }

    /// Chats that can hold a backup: Saved Messages first, then groups and channels.
    pub async fn chats(&self) -> Result<Vec<Chat>, TgError> {
        use grammers_client::peer::Peer;
        let me = self.client.get_me().await?;
        let mut chats = vec![Chat {
            id: me.id().bot_api_dialog_id().unwrap_or_default(),
            title: "Saved Messages".into(),
            kind: ChatKind::SavedMessages,
        }];
        let mut dialogs = self.client.iter_dialogs();
        while let Some(dialog) = dialogs.next().await? {
            let (kind, title) = match dialog.peer() {
                Peer::Group(group) => (ChatKind::Group, group.title().unwrap_or("Group").to_owned()),
                Peer::Channel(channel) => (ChatKind::Channel, channel.title().to_owned()),
                _ => continue,
            };
            if let Some(id) = dialog.peer_id().bot_api_dialog_id() {
                chats.push(Chat { id, title, kind });
            }
        }
        Ok(chats)
    }

    pub(crate) async fn peer_ref(&self, chat: i64) -> Result<PeerRef, TgError> {
        let me = self.client.get_me().await?;
        let id = if Some(chat) == me.id().bot_api_dialog_id() {
            me.id()
        } else {
            PeerId::from_bot_api_dialog_id(chat).ok_or_else(|| TgError::Other("unknown chat".into()))?
        };
        self.session
            .peer_ref(id)
            .await
            .map_err(|e| TgError::Other(e.to_string()))?
            .ok_or_else(|| TgError::Other("this chat is not known to the session; pick it again".into()))
    }

    /// Lists backup files in `chat`, newest first.
    ///
    /// With `stop_after_catalogs = Some(n)` the scan ends once `n` catalogs were seen: everything
    /// newer than the newest catalog is uploaded-but-not-yet-indexed material, everything older is
    /// already in the catalog. `None` reads the whole chat (needed if the catalog is damaged).
    pub async fn scan(
        &self,
        chat: i64,
        stop_after_catalogs: Option<usize>,
        mut progress: impl FnMut(ScanProgress) + Send,
    ) -> Result<Vec<RemoteFile>, TgError> {
        let peer = self.peer_ref(chat).await?;
        let mut messages = self
            .client
            .search_messages(peer)
            .filter(tl::enums::MessagesFilter::InputMessagesFilterDocument);
        let mut files = Vec::new();
        let mut state = ScanProgress::default();
        let mut catalogs = 0usize;
        while let Some(message) = messages.next().await? {
            state.messages += 1;
            if let Some(Media::Document(document)) = message.media()
                && let Some(name) = document.name()
                && let Some(parsed) = naming::parse(name)
            {
                if matches!(parsed, Parsed::Catalog { .. }) {
                    catalogs += 1;
                }
                files.push(RemoteFile {
                    name: name.to_owned(),
                    parsed,
                    size: document.size().unwrap_or(0) as u64,
                    message_id: message.id(),
                    date: message.date().as_second(),
                    peer,
                    document,
                });
                state.files = files.len();
            }
            if state.messages % 50 == 0 {
                progress(state);
            }
            if stop_after_catalogs.is_some_and(|limit| catalogs >= limit) {
                break;
            }
        }
        progress(state);
        Ok(files)
    }

    /// Lists the backup files in messages newer than `after_id`, newest first.
    ///
    /// Telegram returns a chat newest first, so this reads only as far back as the first message
    /// the caller already knows: one small request when nothing is new.
    pub async fn scan_since(&self, chat: i64, after_id: i32) -> Result<Vec<RemoteFile>, TgError> {
        let peer = self.peer_ref(chat).await?;
        let mut messages = self
            .client
            .search_messages(peer)
            .filter(tl::enums::MessagesFilter::InputMessagesFilterDocument);
        let mut files = Vec::new();
        while let Some(message) = messages.next().await? {
            if message.id() <= after_id {
                break;
            }
            if let Some(Media::Document(document)) = message.media()
                && let Some(name) = document.name()
                && let Some(parsed) = naming::parse(name)
            {
                files.push(RemoteFile {
                    name: name.to_owned(),
                    parsed,
                    size: document.size().unwrap_or(0) as u64,
                    message_id: message.id(),
                    date: message.date().as_second(),
                    peer,
                    document,
                });
            }
        }
        Ok(files)
    }

    /// Fetches specific messages (as listed by a catalog) and returns the backup files in them.
    ///
    /// Ids may be TDLib ids (server id shifted left by 20 bits, as the Android app stores them) or
    /// plain server ids. Deleted or unrelated messages are skipped silently.
    ///
    /// Telegram answers at most 100 messages per request, so a big backup needs many requests. A
    /// few run at once, and `progress(done, total)` is called as each one finishes (in ids, not
    /// files) so the caller can show that something is happening.
    pub async fn fetch_files(
        &self,
        chat: i64,
        message_ids: &[i64],
        mut progress: impl FnMut(usize, usize),
    ) -> Result<Vec<RemoteFile>, TgError> {
        let peer = self.peer_ref(chat).await?;
        let mut ids: Vec<i32> = message_ids
            .iter()
            .filter_map(|id| {
                let server = if *id > i64::from(i32::MAX) || (*id != 0 && id % (1 << 20) == 0) { id >> 20 } else { *id };
                i32::try_from(server).ok().filter(|v| *v > 0)
            })
            .collect();
        ids.sort_unstable();
        ids.dedup();
        let total = ids.len();
        let mut files = Vec::new();
        let mut waiting: VecDeque<Vec<i32>> = ids.chunks(LOOKUP_BATCH).map(<[i32]>::to_vec).collect();
        let mut running = JoinSet::new();
        let mut done = 0usize;
        progress(0, total);
        loop {
            // Nothing new is started while Telegram is asking for a pause.
            if let Some(pause) = self.throttle.remaining() {
                tokio::time::sleep(pause.min(Duration::from_secs(5))).await;
            }
            while running.len() < LOOKUP_IN_PARALLEL
                && self.throttle.remaining().is_none()
                && let Some(batch) = waiting.pop_front()
            {
                let client = self.client.clone();
                running.spawn(async move {
                    let messages = client.get_messages_by_id(peer, &batch).await?;
                    Ok::<_, grammers_client::InvocationError>((batch.len(), messages))
                });
            }
            if running.is_empty() {
                if waiting.is_empty() {
                    break;
                }
                continue; // paused: try to start the next batch again
            }
            let Some(finished) = running.join_next().await else { break };
            let (count, messages) = finished.map_err(|e| TgError::Other(format!("lookup task failed: {e}")))??;
            done += count;
            progress(done, total);
            for message in messages.into_iter().flatten() {
                if let Some(Media::Document(document)) = message.media()
                    && let Some(name) = document.name()
                    && let Some(parsed) = naming::parse(name)
                {
                    files.push(RemoteFile {
                        name: name.to_owned(),
                        parsed,
                        size: document.size().unwrap_or(0) as u64,
                        message_id: message.id(),
                        date: message.date().as_second(),
                        peer,
                        document,
                    });
                }
            }
        }
        Ok(files)
    }

    /// A reader for `file` that fetches `block_size` bytes at a time (a power of two, 4 KiB to 512 KiB).
    pub fn open(&self, file: &RemoteFile, block_size: u32, handle: Handle) -> BlockReader {
        let fetcher = Arc::new(TelegramFetcher {
            client: self.client.clone(),
            peer: file.peer,
            message_id: file.message_id,
            document: Mutex::new(file.document.clone()),
        });
        BlockReader::new(fetcher, file.size, block_size, handle)
    }

    /// How much longer Telegram has asked us to wait before the next request, if it did.
    ///
    /// Requests that hit such a limit are paused and repeated by themselves; this is only for
    /// telling the person why things have stopped for a moment.
    pub fn throttled_for(&self) -> Option<Duration> {
        self.throttle.remaining()
    }

    /// Stops the background connection.
    pub fn shutdown(&self) {
        self.quit.quit();
        self.runner.abort();
    }
}

impl Drop for TelegramClient {
    fn drop(&mut self) {
        self.shutdown();
    }
}

struct TelegramFetcher {
    client: Client,
    peer: PeerRef,
    message_id: i32,
    document: Mutex<Document>,
}

impl TelegramFetcher {
    async fn download(&self, block_size: u32, index: u64) -> Result<Vec<u8>, grammers_client::InvocationError> {
        let document = self.document.lock().map(|d| d.clone()).expect("document lock");
        let mut download = self
            .client
            .iter_download(&document)
            .chunk_size(block_size as i32)
            .skip_chunks(index as i32);
        Ok(download.next().await?.unwrap_or_default())
    }

    /// Telegram invalidates file references after a while; the message holds a fresh one.
    async fn refresh(&self) -> Result<(), TgError> {
        let messages = self.client.get_messages_by_id(self.peer, &[self.message_id]).await?;
        match messages.into_iter().next().flatten().and_then(|m| m.media()) {
            Some(Media::Document(fresh)) => {
                *self.document.lock().map_err(|_| TgError::Other("lock".into()))? = fresh;
                Ok(())
            }
            _ => Err(TgError::Other("the file was deleted from Telegram".into())),
        }
    }
}

impl BlockFetcher for TelegramFetcher {
    fn fetch(&self, block_size: u32, index: u64) -> blocks::Fetch<'_> {
        Box::pin(async move {
            match self.download(block_size, index).await {
                Err(grammers_client::InvocationError::Rpc(rpc)) if rpc.name.starts_with("FILE_REFERENCE") => {
                    self.refresh().await?;
                    Ok(self.download(block_size, index).await?)
                }
                other => Ok(other?),
            }
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_saved_file_comes_back_as_it_was_and_damage_is_refused() {
        let name = naming::media_file_name(&"ab".repeat(16), 0, &"0".repeat(16));
        let raw = tl::types::MessageMediaDocument {
            nopremium: false,
            spoiler: false,
            video: false,
            round: false,
            voice: false,
            document: Some(tl::enums::Document::Document(tl::types::Document {
                id: 7,
                access_hash: -9,
                file_reference: vec![1, 2, 3, 250],
                date: 1_700_000_000,
                mime_type: "application/octet-stream".into(),
                size: 1234,
                thumbs: None,
                video_thumbs: None,
                dc_id: 5,
                attributes: vec![],
            })),
            alt_documents: None,
            video_cover: None,
            video_timestamp: None,
            ttl_seconds: None,
        };
        let file = RemoteFile {
            name: name.clone(),
            parsed: naming::parse(&name).unwrap(),
            size: 1234,
            message_id: 42,
            date: 1_700_000_000,
            peer: PeerRef { id: PeerId::from_bot_api_dialog_id(-1_001_234_567_890).unwrap(), auth: Default::default() },
            document: Document::from_raw_media(raw),
        };
        let text = serde_json::to_string(&file.to_saved()).unwrap();
        let mut saved: SavedFile = serde_json::from_str(&text).unwrap();
        let back = RemoteFile::from_saved(&saved).unwrap();
        assert_eq!((back.name, back.parsed, back.size), (file.name, file.parsed, file.size));
        assert_eq!((back.message_id, back.date, back.peer), (file.message_id, file.date, file.peer));
        assert_eq!(back.document, file.document);

        saved.media.truncate(12);
        assert!(RemoteFile::from_saved(&saved).is_none());
    }
}
