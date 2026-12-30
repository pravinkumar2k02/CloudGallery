//! Sending one encrypted part to the chat, and taking back the ones sent for an object that failed.

use crate::{TelegramClient, TgError};
use grammers_client::{InvocationError, media::Media, message::InputMessage};
use ptg_core::naming::MEDIA_CAPTION;
use std::{
    io,
    path::Path,
    pin::Pin,
    sync::atomic::{AtomicBool, Ordering},
    task::{Context, Poll},
    time::Duration,
};
use tokio::io::{AsyncRead, ReadBuf};

/// Longest wait Telegram may ask for before this gives up and tells the person instead.
const LONGEST_FLOOD_WAIT_SECS: u32 = 300;
/// How many times in a row Telegram may ask us to slow down within one part.
const MOST_FLOOD_WAITS: u32 = 6;
/// Pauses before trying again after the connection failed. After the last one the part fails.
const NETWORK_BACKOFF_SECS: [u64; 4] = [2, 6, 15, 30];
/// Messages deleted per request (Telegram's limit is 100).
const DELETE_BATCH: usize = 100;

/// A part that Telegram has stored.
#[derive(Clone, Debug)]
pub struct SentPart {
    /// Message id in the chat (the id the scan reports).
    pub message_id: i32,
    /// Size Telegram reports for the file; checked to equal what was sent.
    pub size: u64,
    /// File name Telegram reports.
    pub name: String,
}

/// What to do about a failed attempt.
#[derive(Debug, PartialEq, Eq)]
enum Next {
    /// Wait, then send the part again.
    Wait(Duration),
    /// Give up and say why.
    Fail,
}

/// Seconds Telegram asks us to wait, if the error is a request to slow down.
fn flood_wait(error: &InvocationError) -> Option<u32> {
    match error {
        InvocationError::Rpc(rpc) if matches!(rpc.name.as_str(), "FLOOD_WAIT" | "FLOOD" | "SLOWMODE_WAIT") => Some(rpc.value.unwrap_or(30)),
        _ => None,
    }
}

/// Decides whether a failed attempt is worth another, and after how long. `network` and `floods`
/// count the earlier ones for this part.
fn plan_retry(error: &InvocationError, network: u32, floods: u32) -> Next {
    if let Some(seconds) = flood_wait(error) {
        return if seconds <= LONGEST_FLOOD_WAIT_SECS && floods < MOST_FLOOD_WAITS {
            Next::Wait(Duration::from_secs(u64::from(seconds) + 1))
        } else {
            Next::Fail
        };
    }
    let transient = match error {
        InvocationError::Io(_) | InvocationError::Dropped(_) => true,
        // Telegram's own trouble (5xx) passes by itself.
        InvocationError::Rpc(rpc) => rpc.code >= 500,
        _ => false,
    };
    match NETWORK_BACKOFF_SECS.get(network as usize) {
        Some(seconds) if transient => Next::Wait(Duration::from_secs(*seconds)),
        _ => Next::Fail,
    }
}

/// What went wrong with one attempt.
enum Attempt {
    Cancelled,
    /// The local file could not be read.
    Local(String),
    Telegram(InvocationError),
    /// Telegram answered, but not with what was sent.
    Mismatch(String),
}

/// `upload_stream` reports its failures as `io::Error`s that wrap the Telegram error; this gets it back.
fn telegram_error_in(error: io::Error) -> Attempt {
    match error.into_inner() {
        Some(inner) => match inner.downcast::<InvocationError>() {
            Ok(telegram) => Attempt::Telegram(*telegram),
            Err(other) => Attempt::Local(other.to_string()),
        },
        None => Attempt::Local("the file could not be read".into()),
    }
}

/// Reads a file and tells `report` how many bytes have been handed over so far.
struct Counting<'a, F> {
    inner: tokio::fs::File,
    done: u64,
    report: &'a F,
}

impl<F: Fn(u64) + Unpin> AsyncRead for Counting<'_, F> {
    fn poll_read(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &mut ReadBuf<'_>) -> Poll<io::Result<()>> {
        let before = buf.filled().len();
        let poll = Pin::new(&mut self.inner).poll_read(cx, buf);
        if let Poll::Ready(Ok(())) = &poll {
            self.done += (buf.filled().len() - before) as u64;
            (self.report)(self.done);
        }
        poll
    }
}

/// Completes when `cancel` is set.
async fn until_cancelled(cancel: &AtomicBool) {
    while !cancel.load(Ordering::Relaxed) {
        tokio::time::sleep(Duration::from_millis(150)).await;
    }
}

/// Sleeps for `pause`, or less if `cancel` is set. Returns whether it was cancelled.
async fn pause(pause: Duration, cancel: &AtomicBool) -> bool {
    tokio::select! {
        () = tokio::time::sleep(pause) => false,
        () = until_cancelled(cancel) => true,
    }
}

impl TelegramClient {
    /// Uploads the file at `path` to `chat` as a document called `name`, with the caption the
    /// phone uses for its parts, and checks that Telegram stored exactly as many bytes.
    ///
    /// A request to slow down is waited out (up to five minutes) and a dropped connection is
    /// tried again a few times; `progress` then starts again from zero. Setting `cancel` stops
    /// the transfer: nothing is posted unless the message had already been sent, in which case
    /// this still returns it, so that the caller can account for it.
    pub async fn send_part(
        &self,
        chat: i64,
        path: &Path,
        name: &str,
        cancel: &AtomicBool,
        progress: impl Fn(u64) + Send + Sync + Unpin,
    ) -> Result<SentPart, TgError> {
        let peer = self.peer_ref(chat).await?;
        let size = tokio::fs::metadata(path).await.map_err(|e| TgError::Other(format!("could not read the part to upload: {e}")))?.len();
        let (mut network, mut floods) = (0u32, 0u32);
        loop {
            if cancel.load(Ordering::Relaxed) {
                return Err(TgError::Cancelled);
            }
            let failure = match self.attempt(peer, path, size, name, cancel, &progress).await {
                Ok(sent) => return Ok(sent),
                Err(Attempt::Cancelled) => return Err(TgError::Cancelled),
                Err(Attempt::Local(reason)) => return Err(TgError::Other(format!("could not read the part to upload: {reason}"))),
                Err(Attempt::Mismatch(reason)) => return Err(TgError::Other(reason)),
                Err(Attempt::Telegram(error)) => error,
            };
            match plan_retry(&failure, network, floods) {
                Next::Wait(wait) => {
                    if flood_wait(&failure).is_some() {
                        floods += 1;
                    } else {
                        network += 1;
                    }
                    log::info!("upload of {name} failed ({failure}); trying again in {} s", wait.as_secs());
                    if pause(wait, cancel).await {
                        return Err(TgError::Cancelled);
                    }
                }
                Next::Fail => return Err(failure.into()),
            }
        }
    }

    async fn attempt(
        &self,
        peer: grammers_session::types::PeerRef,
        path: &Path,
        size: u64,
        name: &str,
        cancel: &AtomicBool,
        progress: &(impl Fn(u64) + Send + Sync + Unpin),
    ) -> Result<SentPart, Attempt> {
        let file = tokio::fs::File::open(path).await.map_err(|e| Attempt::Local(e.to_string()))?;
        let mut reader = Counting { inner: file, done: 0, report: progress };
        let uploaded = tokio::select! {
            result = self.client.upload_stream(&mut reader, size as usize, name.to_owned()) => result.map_err(telegram_error_in)?,
            () = until_cancelled(cancel) => return Err(Attempt::Cancelled),
        };
        // From here on the message is posted whatever happens, so it is not cancelled any more:
        // the caller needs to know about it either way.
        let message = InputMessage::new().text(MEDIA_CAPTION).mime_type("application/octet-stream").file(uploaded);
        let sent = self.client.send_message(peer, message).await.map_err(Attempt::Telegram)?;
        let stored = match sent.media() {
            Some(Media::Document(document)) => Some((document.size().unwrap_or(0) as u64, document.name().unwrap_or("").to_owned())),
            _ => None,
        };
        match stored {
            Some((stored_size, stored_name)) if stored_size == size => Ok(SentPart { message_id: sent.id(), size: stored_size, name: stored_name }),
            other => {
                // Do not leave a part that is not whole in the chat.
                let _ = self.client.delete_messages(peer, &[sent.id()]).await;
                let found = other.map_or_else(|| "something other than a file".to_owned(), |(s, _)| format!("{s} bytes"));
                Err(Attempt::Mismatch(format!("Telegram stored {found} instead of the {size} bytes that were sent; the upload was undone")))
            }
        }
    }

    /// Deletes messages this program sent (the parts of an object whose upload failed).
    pub async fn delete_sent(&self, chat: i64, message_ids: &[i32]) -> Result<(), TgError> {
        let peer = self.peer_ref(chat).await?;
        for batch in message_ids.chunks(DELETE_BATCH) {
            self.client.delete_messages(peer, batch).await?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use grammers_client::{sender::RpcError, tl};
    use tokio::io::AsyncReadExt;

    fn rpc(message: &str, code: i32) -> InvocationError {
        InvocationError::Rpc(RpcError::from(tl::types::RpcError { error_code: code, error_message: message.into() }))
    }

    #[test]
    fn a_request_to_slow_down_is_waited_out_once_it_is_reasonable() {
        assert_eq!(plan_retry(&rpc("FLOOD_WAIT_7", 420), 0, 0), Next::Wait(Duration::from_secs(8)));
        assert_eq!(plan_retry(&rpc("FLOOD_WAIT_300", 420), 0, 0), Next::Wait(Duration::from_secs(301)));
        assert_eq!(plan_retry(&rpc("FLOOD_WAIT_301", 420), 0, 0), Next::Fail, "too long to sit through");
        assert_eq!(plan_retry(&rpc("FLOOD_WAIT_7", 420), 0, MOST_FLOOD_WAITS), Next::Fail, "asked too many times in a row");
        assert_eq!(plan_retry(&rpc("SLOWMODE_WAIT_12", 420), 3, 0), Next::Wait(Duration::from_secs(13)));
    }

    #[test]
    fn dropped_connections_are_retried_a_few_times_and_real_refusals_are_not() {
        let dropped = || InvocationError::Io(io::Error::from(io::ErrorKind::ConnectionReset));
        assert_eq!(plan_retry(&dropped(), 0, 0), Next::Wait(Duration::from_secs(2)));
        assert_eq!(plan_retry(&dropped(), 3, 0), Next::Wait(Duration::from_secs(30)));
        assert_eq!(plan_retry(&dropped(), 4, 0), Next::Fail);
        assert_eq!(plan_retry(&InvocationError::Dropped("closed"), 1, 0), Next::Wait(Duration::from_secs(6)));
        assert_eq!(plan_retry(&rpc("INTERNAL", 500), 0, 0), Next::Wait(Duration::from_secs(2)));
        assert_eq!(plan_retry(&rpc("CHAT_WRITE_FORBIDDEN", 403), 0, 0), Next::Fail);
        assert_eq!(plan_retry(&rpc("FILE_PARTS_INVALID", 400), 0, 0), Next::Fail);
    }

    #[test]
    fn the_telegram_error_inside_an_io_error_is_found_again() {
        let wrapped = io::Error::other(rpc("FLOOD_WAIT_9", 420));
        match telegram_error_in(wrapped) {
            Attempt::Telegram(e) => assert_eq!(flood_wait(&e), Some(9)),
            _ => panic!("the Telegram error was lost"),
        }
        assert!(matches!(telegram_error_in(io::Error::from(io::ErrorKind::PermissionDenied)), Attempt::Local(_)));
        assert!(matches!(telegram_error_in(io::Error::other("disk gone")), Attempt::Local(reason) if reason.contains("disk gone")));
    }

    #[tokio::test]
    async fn reading_reports_the_running_total() {
        let path = std::env::temp_dir().join(format!("ptg-upload-count-{}", std::process::id()));
        std::fs::write(&path, vec![7u8; 100_000]).unwrap();
        let seen = std::sync::Mutex::new(Vec::new());
        let report = |done: u64| seen.lock().unwrap().push(done);
        let mut reader = Counting { inner: tokio::fs::File::open(&path).await.unwrap(), done: 0, report: &report };
        let mut sink = Vec::new();
        reader.read_to_end(&mut sink).await.unwrap();
        assert_eq!(sink.len(), 100_000);
        let seen = seen.into_inner().unwrap();
        assert_eq!(*seen.last().unwrap(), 100_000);
        assert!(seen.windows(2).all(|w| w[0] <= w[1]), "never goes backwards");
        let _ = std::fs::remove_file(&path);
    }

    #[tokio::test]
    async fn waiting_stops_when_cancelled() {
        let cancel = AtomicBool::new(false);
        assert!(!pause(Duration::from_millis(30), &cancel).await);
        let cancel = std::sync::Arc::new(AtomicBool::new(false));
        let flag = std::sync::Arc::clone(&cancel);
        tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(100)).await;
            flag.store(true, Ordering::Relaxed);
        });
        let started = std::time::Instant::now();
        assert!(pause(Duration::from_secs(30), &cancel).await);
        assert!(started.elapsed() < Duration::from_secs(5));
    }
}
