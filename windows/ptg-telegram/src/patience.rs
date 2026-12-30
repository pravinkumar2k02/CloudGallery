//! Waiting out Telegram's "slow down" answers.
//!
//! Telegram limits how fast one account may ask for things and, when it is exceeded, answers
//! `FLOOD_WAIT_n`: try again after `n` seconds. A backup with thousands of files hits that limit
//! while it is being located, so a request that gets such an answer is paused and repeated
//! instead of failing, and the rest of the program can ask [`Throttle::remaining`] why it stopped.

use grammers_client::sender::{InvocationError, RetryContext, RetryPolicy};
use std::{
    ops::ControlFlow,
    sync::{
        Arc,
        atomic::{AtomicU64, Ordering},
    },
    time::{Duration, SystemTime, UNIX_EPOCH},
};

/// The longest single wait that is simply waited out. Telegram sometimes asks for hours; that is
/// reported to the person instead of freezing the window.
const LONGEST_WAIT_SECS: u32 = 600;
/// How many times in a row one request may be told to wait before it gives up.
const MOST_WAITS: u32 = 12;
/// How many times a dropped connection is tried again.
const MOST_NETWORK_RETRIES: u32 = 4;

fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis() as u64)
}

/// When Telegram last asked this program to wait until, shared between the retry policy (which
/// writes it) and the window (which shows it).
#[derive(Default)]
pub struct Throttle {
    until_ms: AtomicU64,
}

impl Throttle {
    /// Notes that no request should be sent for `wait` from now (a later note wins only if it is later).
    pub(crate) fn note(&self, wait: Duration) {
        self.until_ms.fetch_max(now_ms() + wait.as_millis() as u64, Ordering::Relaxed);
    }

    /// How much longer Telegram wants us to wait, or `None` when there is no wait.
    pub fn remaining(&self) -> Option<Duration> {
        let until = self.until_ms.load(Ordering::Relaxed);
        until.checked_sub(now_ms()).filter(|ms| *ms > 0).map(Duration::from_millis)
    }
}

/// Decides what happens to a request that failed: wait and repeat it, or give up.
pub(crate) struct Patient {
    throttle: Arc<Throttle>,
}

impl Patient {
    pub(crate) fn new(throttle: Arc<Throttle>) -> Self {
        Self { throttle }
    }
}

impl RetryPolicy for Patient {
    fn should_retry(&self, ctx: &RetryContext) -> ControlFlow<(), Duration> {
        let failures = ctx.fail_count.get();
        match &ctx.error {
            // FLOOD_WAIT_n, SLOWMODE_WAIT_n and friends.
            InvocationError::Rpc(rpc) if rpc.code == 420 => {
                let seconds = rpc.value.unwrap_or(30);
                if seconds > LONGEST_WAIT_SECS || failures > MOST_WAITS {
                    return ControlFlow::Break(());
                }
                // One second more than asked: asking at the very second is often refused again.
                let wait = Duration::from_secs(u64::from(seconds) + 1);
                self.throttle.note(wait);
                ControlFlow::Continue(wait)
            }
            InvocationError::Io(_) if failures <= MOST_NETWORK_RETRIES => ControlFlow::Continue(Duration::from_secs(u64::from(failures))),
            _ => ControlFlow::Break(()),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use grammers_client::sender::RpcError;
    use std::num::NonZeroU32;

    fn rpc(code: i32, name: &str, value: Option<u32>) -> InvocationError {
        InvocationError::Rpc(RpcError { code, name: name.into(), value, caused_by: None })
    }

    fn decide(policy: &Patient, error: InvocationError, failures: u32) -> ControlFlow<(), Duration> {
        policy.should_retry(&RetryContext { fail_count: NonZeroU32::new(failures).unwrap(), slept_so_far: Duration::ZERO, error })
    }

    #[test]
    fn a_request_to_wait_is_waited_out_and_noted() {
        let throttle = Arc::new(Throttle::default());
        let policy = Patient::new(Arc::clone(&throttle));
        assert!(throttle.remaining().is_none());
        let flow = decide(&policy, rpc(420, "FLOOD_WAIT", Some(31)), 1);
        assert_eq!(flow, ControlFlow::Continue(Duration::from_secs(32)));
        let remaining = throttle.remaining().expect("the wait is on record");
        assert!(remaining > Duration::from_secs(30) && remaining <= Duration::from_secs(32), "{remaining:?}");
    }

    #[test]
    fn a_wait_is_repeated_more_than_once_but_not_forever() {
        let policy = Patient::new(Arc::default());
        assert!(matches!(decide(&policy, rpc(420, "FLOOD_WAIT", Some(5)), 3), ControlFlow::Continue(_)), "the library's own policy gives up after one");
        assert!(matches!(decide(&policy, rpc(420, "FLOOD_WAIT", Some(5)), MOST_WAITS), ControlFlow::Continue(_)));
        assert!(matches!(decide(&policy, rpc(420, "FLOOD_WAIT", Some(5)), MOST_WAITS + 1), ControlFlow::Break(())));
    }

    #[test]
    fn a_wait_of_hours_is_reported_instead() {
        let throttle = Arc::new(Throttle::default());
        let policy = Patient::new(Arc::clone(&throttle));
        assert!(matches!(decide(&policy, rpc(420, "FLOOD_WAIT", Some(3 * 3600)), 1), ControlFlow::Break(())));
        assert!(throttle.remaining().is_none(), "nothing is waiting, so nothing is shown as waiting");
    }

    #[test]
    fn other_refusals_are_not_repeated() {
        let policy = Patient::new(Arc::default());
        assert!(matches!(decide(&policy, rpc(400, "MESSAGE_ID_INVALID", None), 1), ControlFlow::Break(())));
        assert!(matches!(decide(&policy, rpc(401, "AUTH_KEY_UNREGISTERED", None), 1), ControlFlow::Break(())));
    }

    #[test]
    fn a_dropped_connection_is_tried_again_a_few_times() {
        let policy = Patient::new(Arc::default());
        let dropped = || InvocationError::Io(std::io::Error::other("reset"));
        assert_eq!(decide(&policy, dropped(), 1), ControlFlow::Continue(Duration::from_secs(1)));
        assert!(matches!(decide(&policy, dropped(), MOST_NETWORK_RETRIES), ControlFlow::Continue(_)));
        assert!(matches!(decide(&policy, dropped(), MOST_NETWORK_RETRIES + 1), ControlFlow::Break(())));
    }

    #[test]
    fn a_later_wait_is_not_shortened_by_an_earlier_note() {
        let throttle = Throttle::default();
        throttle.note(Duration::from_secs(60));
        throttle.note(Duration::from_secs(5));
        assert!(throttle.remaining().unwrap() > Duration::from_secs(50));
    }
}
