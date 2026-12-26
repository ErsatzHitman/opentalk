//! The paste itself, shared by every platform: what happens in which order, what is undone when it
//! fails, and the clipboard backup around it. The platform supplies the clipboard, the focus and the
//! keyboard through [`PasteEnv`] and [`ClipSource`].

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use super::{PasteOptions, PasteOutcome, Snapshot, SystemClip, SystemPaste, Target, apply_smart_spacing};

const HELD_REASON: &str = "Release the hotkey to paste";
const CLIPBOARD_BUSY_REASON: &str = "Text could not be placed on the clipboard";
const NO_FOCUS_REASON: &str = "Text copied \u{2014} could not return to the original window";
pub(super) const SEND_FAILED_REASON: &str = "Text copied \u{2014} the paste keystroke was blocked";

/// How long we wait for the user to let go of Ctrl/Alt/Shift/Win before giving up.
const MODIFIER_WAIT: Duration = Duration::from_millis(1500);
/// Delay before the previous clipboard contents are put back.
pub(super) const RESTORE_DELAY: Duration = Duration::from_millis(500);
/// Clipboard snapshots above this size are not taken; automatic paste with restore enabled
/// preserves the clipboard instead of destroying data it cannot back up.
pub(super) const SNAPSHOT_CAP: usize = 64 << 20;
/// The prefetch taken at recording start keeps data only up to this size: it sits in memory for
/// the whole recording and transcription, against the daemon's RAM budget (PLAN §1). A larger
/// clipboard keeps only its sequence number, and the paste path reads it itself (still bounded by
/// [`SNAPSHOT_CAP`]); that read is cheap because the prefetch pass already made a delay-rendering
/// owner render every format.
const PREFETCH_CAP: usize = 8 << 20;

/// Poll interval of the modifier wait (the only polling in the paste path).
const MODIFIER_POLL: Duration = Duration::from_millis(5);

#[derive(Debug, PartialEq, Eq)]
enum ModifierWait {
    Released,
    /// Still held after the wait.
    TimedOut,
    /// The dictation was cancelled while waiting.
    Cancelled,
}

/// Wait until `held()` turns false, polling every `poll` for at most `wait`. `cancelled()` is
/// checked before the first probe and after every sleep, so a cancel ends the wait within one
/// poll interval.
fn wait_modifiers(held: &dyn Fn() -> bool, cancelled: &dyn Fn() -> bool, wait: Duration, poll: Duration) -> ModifierWait {
    if cancelled() {
        return ModifierWait::Cancelled;
    }
    if !held() {
        return ModifierWait::Released;
    }
    let deadline = Instant::now() + wait;
    while Instant::now() < deadline {
        thread::sleep(poll);
        if cancelled() {
            return ModifierWait::Cancelled;
        }
        if !held() {
            return ModifierWait::Released;
        }
    }
    ModifierWait::TimedOut
}

const BACKUP_DENIED_REASON: &str = "Text copied. To have it pasted, allow OpenTalk under Privacy & Security > Paste from Other Apps.";

/// Why the text could not be handed to the app (user-facing).
pub(super) struct SendError(pub(super) &'static str);

/// What one pass over the clipboard found.
#[derive(Debug, PartialEq, Eq)]
pub(crate) enum ClipRead {
    Data(Snapshot),
    /// More than the caller's keep cap but within [`SNAPSHOT_CAP`]: nothing was copied.
    Unkept,
    /// More than [`SNAPSHOT_CAP`]: cannot be backed up for automatic paste.
    TooBig,
}

fn copied_only(reason: &str) -> PasteOutcome {
    PasteOutcome::CopiedOnly { reason: reason.to_owned() }
}

/// Everything [`paste_with`] does to the outside world, so tests can stub the keyboard, the
/// clipboard and the focus (see the `FakeEnv` in the tests).
pub(super) trait PasteEnv: Send + Sync {
    fn capture_foreground(&self) -> Option<Target>;
    /// Why the system would drop our keystrokes to `target` (user-facing); `None`: it will not.
    fn blocked(&self, target: Option<&Target>) -> Option<String>;
    /// Put the text on the clipboard for the target to read.
    fn write_text(&self, text: &str) -> bool;
    /// The text stays on the clipboard for good (nothing will be restored over it).
    fn keep_text(&self) {}
    fn sequence(&self) -> u32;
    /// A Ctrl/Alt/Shift/Win key is physically down.
    fn modifiers_held(&self) -> bool;
    fn ensure_foreground(&self, target: &Target) -> bool;
    /// Does the focused element take text? `None` when that cannot be told (see `focus`).
    fn takes_text(&self) -> Option<bool>;
    /// Inject the paste chord (the key injector).
    fn send_paste(&self, target: Option<&Target>) -> Result<(), SendError>;
    /// After the chord: how long until the user's clipboard may come back. `None`: the system can
    /// tell that no app read the text, so it was pasted nowhere.
    fn delivered(&self) -> Option<Duration> {
        Some(RESTORE_DELAY)
    }
    /// The text has to be typed into `target` instead of pasted (macOS only: a browser that loses
    /// the chord, or a clipboard we may not read and so could not put back).
    fn types_instead(&self, _target: Option<&Target>, _text: &str, _restore_clipboard: bool) -> bool {
        false
    }
    /// The system does not let us read the clipboard, so it can never be backed up (macOS only).
    fn backup_denied(&self) -> bool {
        false
    }
    /// Insert the text as keyboard input.
    fn type_text(&self, _target: Option<&Target>, _text: &str) -> Result<(), SendError> {
        Err(SendError(SEND_FAILED_REASON))
    }
    fn acquire_pending(&self) -> Option<(u64, Arc<Snapshot>)> {
        acquire_pending()
    }
    fn take_pending(&self, gen_id: u64) -> bool {
        take_pending(gen_id)
    }
    fn restore_if_unchanged(&self, snap: &Snapshot, expected: u32) -> bool;
    fn discard_snapshot(&self) {
        discard_clipboard_snapshot();
    }
}

/// Put the user's clipboard back after `delay`, on its own thread, unless a newer paste took the
/// snapshot over or somebody touched the clipboard since our write (`seq`). `None` when no thread
/// could be started: the snapshot is abandoned and the dictation text stays on the clipboard.
fn spawn_restore(env: Arc<dyn PasteEnv>, gen_id: u64, snap: Arc<Snapshot>, seq: u32, delay: Duration) -> Option<JoinHandle<()>> {
    let worker = env.clone();
    let spawned = thread::Builder::new().name("clipboard-restore".into()).spawn(move || {
        if !delay.is_zero() {
            thread::sleep(delay);
        }
        // A newer paste took over this snapshot (or abandoned it): nothing to do here.
        if !worker.take_pending(gen_id) {
            return;
        }
        // Only if nobody (user, other app) has touched the clipboard since our write.
        if !worker.restore_if_unchanged(&snap, seq) {
            crate::log_warn!("paste: could not restore the previous clipboard contents");
        }
    });
    match spawned {
        Ok(h) => Some(h),
        Err(_) => {
            env.take_pending(gen_id);
            env.keep_text();
            crate::log_warn!("paste: could not start the clipboard restore thread");
            None
        }
    }
}

/// Core of [`paste_text_cancellable`]; also returns the clipboard-restore thread so tests can
/// join it.
pub(crate) fn paste_inner(
    text: &str,
    target: Option<&Target>,
    opts: PasteOptions,
    cancelled: &dyn Fn() -> bool,
) -> (PasteOutcome, Option<JoinHandle<()>>) {
    paste_with(Arc::new(SystemPaste), text, target, opts, cancelled)
}

fn paste_with(
    env: Arc<dyn PasteEnv>,
    text: &str,
    target: Option<&Target>,
    opts: PasteOptions,
    cancelled: &dyn Fn() -> bool,
) -> (PasteOutcome, Option<JoinHandle<()>>) {
    let text = if opts.smart_spacing { apply_smart_spacing(text) } else { text.to_owned() };
    if text.is_empty() {
        return (PasteOutcome::Pasted, None);
    }
    // Nothing has been touched yet: a cancel that already happened costs nothing to honour.
    if cancelled() {
        return (PasteOutcome::Cancelled, None);
    }
    let owned;
    let target = match target {
        Some(t) => Some(t),
        None => {
            owned = env.capture_foreground();
            owned.as_ref()
        }
    };

    // The system would silently drop our keystrokes: leave the text for a manual paste.
    if let Some(reason) = env.blocked(target) {
        env.discard_snapshot();
        return (leave_on_clipboard(&*env, &text, PasteOutcome::CopiedOnly { reason }), None);
    }
    if env.types_instead(target, &text, opts.restore_clipboard) {
        env.discard_snapshot();
        return (type_with(&*env, &text, target, opts, cancelled), None);
    }

    let pending = if opts.restore_clipboard {
        env.acquire_pending()
    } else {
        env.discard_snapshot();
        None
    };
    if opts.restore_clipboard && pending.is_none() {
        if env.backup_denied() {
            return (leave_on_clipboard(&*env, &text, copied_only(BACKUP_DENIED_REASON)), None);
        }
        return (PasteOutcome::ClipboardPreserved, None);
    }
    // Any outcome other than a completed paste or a cancel leaves our text on the clipboard on
    // purpose, so the user's previous contents are not put back over it.
    let fail = |reason: &str| {
        if let Some((gen_id, _)) = &pending {
            env.take_pending(*gen_id);
        }
        env.keep_text();
        (copied_only(reason), None)
    };
    if !env.write_text(&text) {
        return fail(CLIPBOARD_BUSY_REASON);
    }
    let seq = env.sequence();
    // A cancel after the clipboard write: nothing will be pasted, so put the user's clipboard back
    // through the normal restore path, without the post-paste delay (no target is reading it).
    // With no snapshot (restore off, or the clipboard too large) the text stays on the clipboard.
    let cancel = || {
        let restore = match pending.clone() {
            Some((gen_id, snap)) => spawn_restore(env.clone(), gen_id, snap, seq, Duration::ZERO),
            None => {
                env.keep_text();
                None
            }
        };
        (PasteOutcome::Cancelled, restore)
    };

    match wait_modifiers(&|| env.modifiers_held(), cancelled, MODIFIER_WAIT, MODIFIER_POLL) {
        ModifierWait::Released => {}
        ModifierWait::TimedOut => return fail(HELD_REASON),
        ModifierWait::Cancelled => return cancel(),
    }
    if let Some(t) = target {
        if !env.ensure_foreground(t) {
            return fail(NO_FOCUS_REASON);
        }
    }
    // Nowhere to paste: the text stays on the clipboard on purpose (no restore) and the pill says so.
    let nowhere = || {
        if let Some((gen_id, _)) = &pending {
            env.take_pending(*gen_id);
        }
        env.keep_text();
        (PasteOutcome::NoTextField, None)
    };
    if env.takes_text() == Some(false) {
        return nowhere();
    }
    // Give the clipboard-owner change a moment to settle before the target reads it.
    thread::sleep(Duration::from_millis(10));
    // Last chance to honour Esc: after this the keystroke is out and cannot be recalled.
    if cancelled() {
        return cancel();
    }

    if let Err(SendError(reason)) = env.send_paste(target) {
        return fail(reason);
    }
    let Some(delay) = env.delivered() else { return nowhere() };

    let restore = match pending {
        Some((gen_id, snap)) => spawn_restore(env.clone(), gen_id, snap, seq, delay),
        None => {
            env.keep_text();
            None
        }
    };
    (PasteOutcome::Pasted, restore)
}

/// Put `text` on the clipboard for a manual paste and report `outcome`, or that even this failed.
fn leave_on_clipboard(env: &dyn PasteEnv, text: &str, outcome: PasteOutcome) -> PasteOutcome {
    if !env.write_text(text) {
        return copied_only(CLIPBOARD_BUSY_REASON);
    }
    env.keep_text();
    outcome
}

/// Insert the text as keyboard input: the same steps as a paste, but the clipboard is only written
/// when the user wants the text there or it cannot be typed.
fn type_with(env: &dyn PasteEnv, text: &str, target: Option<&Target>, opts: PasteOptions, cancelled: &dyn Fn() -> bool) -> PasteOutcome {
    match wait_modifiers(&|| env.modifiers_held(), cancelled, MODIFIER_WAIT, MODIFIER_POLL) {
        ModifierWait::Released => {}
        ModifierWait::TimedOut => return leave_on_clipboard(env, text, copied_only(HELD_REASON)),
        ModifierWait::Cancelled => return PasteOutcome::Cancelled,
    }
    if target.is_some_and(|t| !env.ensure_foreground(t)) {
        return leave_on_clipboard(env, text, copied_only(NO_FOCUS_REASON));
    }
    if env.takes_text() == Some(false) {
        return leave_on_clipboard(env, text, PasteOutcome::NoTextField);
    }
    if cancelled() {
        return PasteOutcome::Cancelled;
    }
    if let Err(SendError(reason)) = env.type_text(target, text) {
        return leave_on_clipboard(env, text, copied_only(reason));
    }
    if !opts.restore_clipboard && env.write_text(text) {
        env.keep_text();
    }
    PasteOutcome::Pasted
}

/// The user's clipboard as it was before the first of possibly several back-to-back pastes, with
/// the generation of the paste currently responsible for restoring it.
pub(super) static PENDING: Mutex<Option<(u64, Arc<Snapshot>)>> = Mutex::new(None);
static GENERATION: AtomicU64 = AtomicU64::new(1);

/// Snapshot to restore after this paste. If an earlier paste has not restored yet, the clipboard
/// holds its dictation text rather than the user's data, so that earlier snapshot is reused and
/// the earlier restore is cancelled. Otherwise the snapshot taken at recording start is used when
/// the clipboard has not changed since, keeping the clipboard read off the paste's critical path.
/// `None` when the clipboard could not be snapshotted.
pub(super) fn acquire_pending() -> Option<(u64, Arc<Snapshot>)> {
    acquire_pending_with(&PENDING, &PREFETCH, &SystemClip)
}

fn acquire_pending_with(
    pending: &Mutex<Option<(u64, Arc<Snapshot>)>>,
    prefetch: &Prefetch,
    src: &dyn ClipSource,
) -> Option<(u64, Arc<Snapshot>)> {
    let mut slot = pending.lock().unwrap_or_else(|e| e.into_inner());
    let gen_id = GENERATION.fetch_add(1, Ordering::Relaxed);
    let snap = match slot.take() {
        Some((_, prev)) => {
            // The clipboard holds our own text: a prefetch is not the user's data.
            prefetch.clear();
            prev
        }
        None => match prefetch.take_fresh(src, PREFETCH_WAIT) {
            Prefetched::Usable(s) => s,
            Prefetched::TooBig => return None,
            // Read at paste time: bounded by SNAPSHOT_CAP, not the smaller prefetch cap.
            Prefetched::Miss => match src.snapshot(SNAPSHOT_CAP)?.0 {
                ClipRead::Data(s) => Arc::new(s),
                ClipRead::Unkept | ClipRead::TooBig => return None,
            },
        },
    };
    *slot = Some((gen_id, snap.clone()));
    Some((gen_id, snap))
}

// ---------------------------------------------------------------------------------------------
// Clipboard prefetch (snapshot at recording start, off the paste's critical path)
// ---------------------------------------------------------------------------------------------

/// How long a paste waits for a prefetch that is still reading before it reads the clipboard
/// itself (reading twice at once would only make both slower).
const PREFETCH_WAIT: Duration = Duration::from_secs(5);

/// Where clipboard state comes from (injectable for tests).
pub(super) trait ClipSource: Send + Sync {
    fn sequence(&self) -> u32;
    /// One pass over the clipboard, keeping data only up to `keep_cap` bytes, with the sequence
    /// number it was read at. `None`: it could not be read, or not be put back.
    fn snapshot(&self, keep_cap: usize) -> Option<(ClipRead, u32)>;
}

pub(super) enum PrefetchState {
    Empty,
    /// A worker with this epoch is reading the clipboard.
    Running(u64),
    Ready { seq: u32, snap: PrefetchData },
}

/// What a finished prefetch holds.
pub(super) enum PrefetchData {
    Snapshot(Arc<Snapshot>),
    /// More than [`PREFETCH_CAP`]: the data was dropped and only the sequence number is kept, so
    /// the paste path reads the clipboard itself.
    Unkept,
    /// More than [`SNAPSHOT_CAP`]: never restorable.
    TooBig,
}

enum Prefetched {
    Usable(Arc<Snapshot>),
    /// The clipboard (unchanged) is too large to snapshot: paste without restoring.
    TooBig,
    /// Nothing usable: read the clipboard now.
    Miss,
}

pub(super) struct PrefetchInner {
    /// Bumped by every clear so a worker that finishes late drops its result.
    epoch: u64,
    pub(super) state: PrefetchState,
}

/// The clipboard snapshot taken when recording starts, kept until the paste uses it.
pub(super) struct Prefetch {
    inner: Mutex<PrefetchInner>,
    done: Condvar,
}

pub(super) static PREFETCH: Prefetch = Prefetch::new();

impl Prefetch {
    const fn new() -> Prefetch {
        Prefetch { inner: Mutex::new(PrefetchInner { epoch: 0, state: PrefetchState::Empty }), done: Condvar::new() }
    }

    pub(super) fn lock(&self) -> std::sync::MutexGuard<'_, PrefetchInner> {
        self.inner.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// Claim the right to prefetch. `None` when a worker is already reading or the stored
    /// snapshot is still current.
    fn begin(&self, src: &dyn ClipSource) -> Option<u64> {
        let mut g = self.lock();
        match &g.state {
            PrefetchState::Running(_) => return None,
            PrefetchState::Ready { seq, .. } if *seq == src.sequence() => return None,
            _ => {}
        }
        g.epoch += 1;
        let epoch = g.epoch;
        g.state = PrefetchState::Running(epoch);
        Some(epoch)
    }

    fn finish(&self, epoch: u64, result: Option<(ClipRead, u32)>) {
        let mut g = self.lock();
        if !matches!(g.state, PrefetchState::Running(e) if e == epoch) {
            return; // cleared meanwhile: drop the data
        }
        g.state = match result {
            Some((read, seq)) => PrefetchState::Ready {
                seq,
                snap: match read {
                    ClipRead::Data(s) => PrefetchData::Snapshot(Arc::new(s)),
                    ClipRead::Unkept => PrefetchData::Unkept,
                    ClipRead::TooBig => PrefetchData::TooBig,
                },
            },
            None => PrefetchState::Empty,
        };
        self.done.notify_all();
    }

    /// Drop the stored snapshot, or make a worker still reading drop its result.
    fn clear(&self) {
        let mut g = self.lock();
        g.epoch += 1;
        g.state = PrefetchState::Empty;
        self.done.notify_all();
    }

    /// Consume the prefetch if the clipboard is unchanged since it was read, waiting up to `wait`
    /// for a worker still reading.
    fn take_fresh(&self, src: &dyn ClipSource, wait: Duration) -> Prefetched {
        let deadline = Instant::now() + wait;
        let mut g = self.lock();
        while matches!(g.state, PrefetchState::Running(_)) {
            let left = deadline.saturating_duration_since(Instant::now());
            if left.is_zero() {
                g.epoch += 1; // the late result is dropped
                g.state = PrefetchState::Empty;
                return Prefetched::Miss;
            }
            g = self.done.wait_timeout(g, left).unwrap_or_else(|e| e.into_inner()).0;
        }
        match std::mem::replace(&mut g.state, PrefetchState::Empty) {
            PrefetchState::Ready { seq, snap } if seq == src.sequence() => match snap {
                PrefetchData::Snapshot(s) => Prefetched::Usable(s),
                PrefetchData::TooBig => Prefetched::TooBig,
                PrefetchData::Unkept => Prefetched::Miss,
            },
            _ => Prefetched::Miss,
        }
    }
}

/// Start reading the clipboard on a worker thread, unless a current prefetch exists.
fn prepare_with(prefetch: &'static Prefetch, src: Arc<dyn ClipSource>) -> Option<JoinHandle<()>> {
    let epoch = prefetch.begin(&*src)?;
    let spawned = thread::Builder::new().name("clipboard-prefetch".into()).spawn(move || {
        // A panic must still end the `Running` state, or the paste would wait out PREFETCH_WAIT.
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| src.snapshot(PREFETCH_CAP))).ok().flatten();
        prefetch.finish(epoch, result);
    });
    match spawned {
        Ok(h) => Some(h),
        Err(_) => {
            prefetch.clear();
            None
        }
    }
}

/// Snapshot the user's clipboard now, on a worker thread, so [`paste_text`] does not read it on
/// the critical path (a delay-rendering owner such as an Excel range renders every format
/// synchronously when it is read: hundreds of ms to seconds). Call it when recording
/// starts, from a helper thread. The paste reuses the snapshot only while
/// the clipboard's sequence number is unchanged and otherwise reads the clipboard itself. Returns
/// at once.
pub fn prepare_clipboard_snapshot() {
    // While an earlier paste has not restored yet, the clipboard holds its dictation text. A
    // paste holding the lock (it may wait for a prefetch) means the same: never block here, this
    // runs on the recording start path.
    let busy = match PENDING.try_lock() {
        Ok(g) => g.is_some(),
        Err(std::sync::TryLockError::Poisoned(e)) => e.into_inner().is_some(),
        Err(std::sync::TryLockError::WouldBlock) => true,
    };
    if busy {
        return;
    }
    let _ = prepare_with(&PREFETCH, Arc::new(SystemClip));
}

/// Drop the snapshot taken by [`prepare_clipboard_snapshot`] (dictation cancelled or failed), so
/// large clipboard data is not kept in memory.
pub fn discard_clipboard_snapshot() {
    PREFETCH.clear();
}

/// Claim the restore for `gen_id`; false if a newer paste owns it or it was abandoned.
fn take_pending(gen_id: u64) -> bool {
    let mut slot = PENDING.lock().unwrap_or_else(|e| e.into_inner());
    match slot.as_ref() {
        Some((g, _)) if *g == gen_id => {
            *slot = None;
            true
        }
        _ => false,
    }
}

/// Take over whatever restore is outstanding (the process is about to end).
#[cfg(target_os = "macos")]
pub(super) fn take_any_pending() -> Option<Arc<Snapshot>> {
    PENDING.lock().unwrap_or_else(|e| e.into_inner()).take().map(|(_, snap)| snap)
}

#[cfg(test)]
pub(super) fn abandon_pending(gen_id: u64) {
    take_pending(gen_id);
}

/// Paste `text` into `target` (or the current foreground window). Not cancellable.
#[allow(dead_code)] // public entry point for callers without a cancel flag; the dictation worker uses the cancellable one
pub fn paste_text(text: &str, target: Option<&Target>, opts: PasteOptions) -> PasteOutcome {
    paste_text_cancellable(text, target, opts, &|| false)
}

/// Like [`paste_text`], but `cancelled` is polled while waiting for held modifier keys and once
/// more right before the paste keystroke: when it turns true the keystroke is not sent, the
/// user's clipboard is put back and [`PasteOutcome::Cancelled`] is returned. A paste whose
/// keystroke is already out cannot be recalled.
pub fn paste_text_cancellable(text: &str, target: Option<&Target>, opts: PasteOptions, cancelled: &dyn Fn() -> bool) -> PasteOutcome {
    paste_inner(text, target, opts, cancelled).0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pending_restore_ownership() {
        *PENDING.lock().unwrap() = Some((100, Arc::new(Snapshot::default())));
        assert!(!take_pending(99), "wrong generation");
        assert!(take_pending(100));
        assert!(!take_pending(100), "already taken");
        *PENDING.lock().unwrap() = Some((7, Arc::new(Snapshot::default())));
        abandon_pending(7);
        assert!(PENDING.lock().unwrap().is_none());
    }

    /// Clipboard stand-in that counts how often it is read.
    struct FakeClip {
        seq: std::sync::atomic::AtomicU32,
        reads: std::sync::atomic::AtomicUsize,
        delay: Duration,
        too_big: bool,
        /// Pretend clipboard size, compared with the cap the caller passes.
        size: usize,
    }

    impl FakeClip {
        fn new(seq: u32) -> Arc<FakeClip> {
            Arc::new(FakeClip { seq: seq.into(), reads: 0.into(), delay: Duration::ZERO, too_big: false, size: 1 })
        }
        fn reads(&self) -> usize {
            self.reads.load(Ordering::SeqCst)
        }
        fn set_seq(&self, seq: u32) {
            self.seq.store(seq, Ordering::SeqCst);
        }
    }

    impl ClipSource for FakeClip {
        fn sequence(&self) -> u32 {
            self.seq.load(Ordering::SeqCst)
        }
        fn snapshot(&self, keep_cap: usize) -> Option<(ClipRead, u32)> {
            thread::sleep(self.delay);
            self.reads.fetch_add(1, Ordering::SeqCst);
            let read = if self.too_big {
                ClipRead::TooBig
            } else if self.size > keep_cap {
                ClipRead::Unkept
            } else {
                ClipRead::Data(Snapshot::sample(&[1, 2, 3]))
            };
            Some((read, self.sequence()))
        }
    }

    fn leaked_prefetch() -> &'static Prefetch {
        Box::leak(Box::new(Prefetch::new()))
    }

    fn pending_slot() -> Mutex<Option<(u64, Arc<Snapshot>)>> {
        Mutex::new(None)
    }

    #[test]
    fn fresh_prefetch_means_no_snapshot_on_the_paste_path() {
        let (pre, pending, clip) = (leaked_prefetch(), pending_slot(), FakeClip::new(5));
        prepare_with(pre, clip.clone()).expect("started").join().unwrap();
        assert_eq!(clip.reads(), 1);
        let (_, snap) = acquire_pending_with(&pending, pre, &*clip).expect("snapshot");
        assert_eq!(clip.reads(), 1, "the paste must not read the clipboard again");
        assert_eq!(snap.format_count(), 1);
        // The prefetch was consumed: a second paste (nothing pending) reads again.
        pending.lock().unwrap().take();
        acquire_pending_with(&pending, pre, &*clip).expect("snapshot");
        assert_eq!(clip.reads(), 2);
    }

    #[test]
    fn changed_sequence_snapshots_again() {
        let (pre, pending, clip) = (leaked_prefetch(), pending_slot(), FakeClip::new(5));
        prepare_with(pre, clip.clone()).expect("started").join().unwrap();
        clip.set_seq(6); // the user copied something after recording started
        assert!(acquire_pending_with(&pending, pre, &*clip).is_some());
        assert_eq!(clip.reads(), 2, "stale prefetch must not be reused");
    }

    #[test]
    fn no_prefetch_snapshots_on_the_paste_path() {
        let (pre, pending, clip) = (leaked_prefetch(), pending_slot(), FakeClip::new(1));
        assert!(acquire_pending_with(&pending, pre, &*clip).is_some());
        assert_eq!(clip.reads(), 1);
    }

    #[test]
    fn discarded_prefetch_is_not_used() {
        let (pre, pending, clip) = (leaked_prefetch(), pending_slot(), FakeClip::new(1));
        prepare_with(pre, clip.clone()).unwrap().join().unwrap();
        pre.clear();
        assert!(matches!(pre.lock().state, PrefetchState::Empty));
        assert!(acquire_pending_with(&pending, pre, &*clip).is_some());
        assert_eq!(clip.reads(), 2);
    }

    #[test]
    fn current_prefetch_is_not_repeated_but_a_stale_one_is() {
        let (pre, clip) = (leaked_prefetch(), FakeClip::new(1));
        prepare_with(pre, clip.clone()).unwrap().join().unwrap();
        assert!(prepare_with(pre, clip.clone()).is_none(), "still current");
        clip.set_seq(2);
        prepare_with(pre, clip.clone()).expect("stale").join().unwrap();
        assert_eq!(clip.reads(), 2);
    }

    #[test]
    fn earlier_pending_snapshot_wins_and_drops_the_prefetch() {
        let (pre, pending, clip) = (leaked_prefetch(), pending_slot(), FakeClip::new(1));
        let user = Arc::new(Snapshot::sample(&[9]));
        *pending.lock().unwrap() = Some((1, user.clone()));
        prepare_with(pre, clip.clone()).unwrap().join().unwrap();
        let (_, snap) = acquire_pending_with(&pending, pre, &*clip).unwrap();
        assert!(Arc::ptr_eq(&snap, &user));
        assert!(matches!(pre.lock().state, PrefetchState::Empty));
        assert_eq!(clip.reads(), 1);
    }

    #[test]
    fn paste_waits_for_a_running_prefetch_instead_of_reading_twice() {
        let (pre, pending) = (leaked_prefetch(), pending_slot());
        let clip = Arc::new(FakeClip {
            seq: 3.into(),
            reads: 0.into(),
            delay: Duration::from_millis(150),
            too_big: false,
            size: 1,
        });
        let worker = prepare_with(pre, clip.clone()).expect("started");
        assert!(acquire_pending_with(&pending, pre, &*clip).is_some());
        worker.join().unwrap();
        assert_eq!(clip.reads(), 1);
    }

    #[test]
    fn oversized_clipboard_is_remembered_and_not_read_again() {
        let (pre, pending) = (leaked_prefetch(), pending_slot());
        let clip = Arc::new(FakeClip { seq: 3.into(), reads: 0.into(), delay: Duration::ZERO, too_big: true, size: 1 });
        prepare_with(pre, clip.clone()).unwrap().join().unwrap();
        assert!(acquire_pending_with(&pending, pre, &*clip).is_none());
        assert_eq!(clip.reads(), 1);
        assert!(pending.lock().unwrap().is_none());
    }

    #[test]
    fn late_prefetch_result_after_clear_is_dropped() {
        let pre = leaked_prefetch();
        let clip = FakeClip::new(1);
        let epoch = pre.begin(&*clip).unwrap();
        pre.clear();
        pre.finish(epoch, clip.snapshot(PREFETCH_CAP));
        assert!(matches!(pre.lock().state, PrefetchState::Empty));
    }

    #[test]
    fn over_prefetch_cap_keeps_no_data_and_the_paste_reads_once() {
        let (pre, pending) = (leaked_prefetch(), pending_slot());
        let clip = Arc::new(FakeClip {
            seq: 4.into(),
            reads: 0.into(),
            delay: Duration::ZERO,
            too_big: false,
            size: PREFETCH_CAP + 1,
        });
        prepare_with(pre, clip.clone()).expect("started").join().unwrap();
        assert_eq!(clip.reads(), 1);
        // The prefetch holds the sequence number and a marker, no clipboard data.
        assert!(matches!(pre.lock().state, PrefetchState::Ready { seq: 4, snap: PrefetchData::Unkept }));
        // A current prefetch is not repeated.
        assert!(prepare_with(pre, clip.clone()).is_none());
        // The paste path reads the clipboard itself, once, under the larger snapshot cap.
        let (_, snap) = acquire_pending_with(&pending, pre, &*clip).expect("read at paste time");
        assert_eq!(clip.reads(), 2);
        assert_eq!(snap.format_count(), 1);
        assert!(matches!(pre.lock().state, PrefetchState::Empty), "the marker is consumed");
    }

    #[test]
    fn over_snapshot_cap_has_no_restorable_snapshot() {
        let (pre, pending) = (leaked_prefetch(), pending_slot());
        let clip = Arc::new(FakeClip {
            seq: 4.into(),
            reads: 0.into(),
            delay: Duration::ZERO,
            too_big: false,
            size: SNAPSHOT_CAP + 1,
        });
        prepare_with(pre, clip.clone()).unwrap().join().unwrap();
        assert!(acquire_pending_with(&pending, pre, &*clip).is_none());
        assert!(pending.lock().unwrap().is_none());
    }

    #[test]
    fn modifier_wait_outcomes() {
        let poll = Duration::from_millis(2);
        let never = || false;
        let always = || true;
        assert_eq!(wait_modifiers(&never, &never, Duration::from_millis(50), poll), ModifierWait::Released);
        assert_eq!(wait_modifiers(&always, &never, Duration::from_millis(30), poll), ModifierWait::TimedOut);
        assert_eq!(wait_modifiers(&never, &always, Duration::from_millis(50), poll), ModifierWait::Cancelled);
        // Released after a few probes.
        let n = std::sync::atomic::AtomicUsize::new(0);
        let held = || n.fetch_add(1, Ordering::SeqCst) < 3;
        assert_eq!(wait_modifiers(&held, &never, Duration::from_secs(1), poll), ModifierWait::Released);
    }

    /// Stubs every outside effect of a paste and records what was asked of it.
    #[derive(Default)]
    struct FakeEnv {
        /// A modifier key is held for as long as the test lasts.
        held: bool,
        /// Raise `cancel` on the n-th modifier probe (0 = never).
        cancel_on_probe: usize,
        /// Raise `cancel` while returning focus to the target.
        cancel_in_foreground: bool,
        /// A snapshot of the user's clipboard is pending.
        pending: bool,
        /// What the focus check answers (`None`: cannot tell).
        text_field: Option<bool>,
        /// Why the system would drop our keystrokes.
        blocked: Option<String>,
        /// The clipboard can tell that no app read the text.
        unread: bool,
        /// The system does not let us read the clipboard.
        denied: bool,
        /// The text has to be typed; whether that works.
        typed: Option<bool>,
        cancel: Arc<std::sync::atomic::AtomicBool>,
        cancelled_at: Mutex<Option<Instant>>,
        probes: std::sync::atomic::AtomicUsize,
        writes: std::sync::atomic::AtomicUsize,
        keeps: std::sync::atomic::AtomicUsize,
        sends: std::sync::atomic::AtomicUsize,
        types: std::sync::atomic::AtomicUsize,
        restores: std::sync::atomic::AtomicUsize,
        takes: std::sync::atomic::AtomicUsize,
        acquires: std::sync::atomic::AtomicUsize,
    }

    impl FakeEnv {
        fn raise_cancel(&self) {
            *self.cancelled_at.lock().unwrap() = Some(Instant::now());
            self.cancel.store(true, Ordering::SeqCst);
        }
        fn count(c: &std::sync::atomic::AtomicUsize) -> usize {
            c.load(Ordering::SeqCst)
        }
    }

    impl PasteEnv for FakeEnv {
        fn capture_foreground(&self) -> Option<Target> {
            None
        }
        fn write_text(&self, _text: &str) -> bool {
            self.writes.fetch_add(1, Ordering::SeqCst);
            true
        }
        fn blocked(&self, _target: Option<&Target>) -> Option<String> {
            self.blocked.clone()
        }
        fn keep_text(&self) {
            self.keeps.fetch_add(1, Ordering::SeqCst);
        }
        fn sequence(&self) -> u32 {
            7
        }
        fn modifiers_held(&self) -> bool {
            let n = self.probes.fetch_add(1, Ordering::SeqCst) + 1;
            if self.cancel_on_probe != 0 && n == self.cancel_on_probe {
                self.raise_cancel();
            }
            self.held
        }
        fn ensure_foreground(&self, _target: &Target) -> bool {
            if self.cancel_in_foreground {
                self.raise_cancel();
            }
            true
        }
        fn takes_text(&self) -> Option<bool> {
            self.text_field
        }
        fn send_paste(&self, _target: Option<&Target>) -> Result<(), SendError> {
            self.sends.fetch_add(1, Ordering::SeqCst);
            Ok(())
        }
        fn delivered(&self) -> Option<Duration> {
            (!self.unread).then_some(RESTORE_DELAY)
        }
        fn types_instead(&self, _target: Option<&Target>, _text: &str, _restore_clipboard: bool) -> bool {
            self.typed.is_some()
        }
        fn backup_denied(&self) -> bool {
            self.denied
        }
        fn type_text(&self, _target: Option<&Target>, _text: &str) -> Result<(), SendError> {
            self.types.fetch_add(1, Ordering::SeqCst);
            if self.typed == Some(true) { Ok(()) } else { Err(SendError(SEND_FAILED_REASON)) }
        }
        fn acquire_pending(&self) -> Option<(u64, Arc<Snapshot>)> {
            self.acquires.fetch_add(1, Ordering::SeqCst);
            self.pending.then(|| (42, Arc::new(Snapshot::default())))
        }
        fn take_pending(&self, _gen_id: u64) -> bool {
            self.takes.fetch_add(1, Ordering::SeqCst);
            true
        }
        fn restore_if_unchanged(&self, _snap: &Snapshot, expected: u32) -> bool {
            assert_eq!(expected, 7);
            self.restores.fetch_add(1, Ordering::SeqCst);
            true
        }
        fn discard_snapshot(&self) {}
    }

    fn run_paste(env: &Arc<FakeEnv>, restore_clipboard: bool) -> (PasteOutcome, Option<JoinHandle<()>>, Instant) {
        let target = Target::default();
        let opts = PasteOptions { restore_clipboard, smart_spacing: false };
        let cancel = env.cancel.clone();
        let (out, restore) = paste_with(env.clone(), "hello", Some(&target), opts, &|| cancel.load(Ordering::SeqCst));
        (out, restore, Instant::now())
    }

    #[test]
    fn cancel_mid_modifier_wait_returns_within_a_poll_without_injecting() {
        let env = Arc::new(FakeEnv { held: true, cancel_on_probe: 3, pending: true, ..Default::default() });
        let (out, restore, returned) = run_paste(&env, true);
        assert_eq!(out, PasteOutcome::Cancelled);
        assert_eq!(FakeEnv::count(&env.sends), 0, "the injector must not be called");
        assert_eq!(FakeEnv::count(&env.probes), 3, "no probe after the cancel");
        let lag = returned.duration_since(env.cancelled_at.lock().unwrap().expect("cancel was raised"));
        // One 5 ms poll after the cancel (probe count above); the bound only has to beat the 1.5 s wait.
        assert!(lag < MODIFIER_WAIT / 3, "returned {lag:?} after the cancel");
        // The text was already on the clipboard: the user's data comes back through the restore path.
        assert_eq!(FakeEnv::count(&env.writes), 1);
        restore.expect("restore thread").join().unwrap();
        assert_eq!((FakeEnv::count(&env.takes), FakeEnv::count(&env.restores)), (1, 1));
    }

    #[test]
    fn no_text_field_leaves_the_text_on_the_clipboard_without_a_keystroke() {
        let env = Arc::new(FakeEnv { text_field: Some(false), pending: true, ..Default::default() });
        let (out, restore, _) = run_paste(&env, true);
        assert_eq!(out, PasteOutcome::NoTextField);
        assert_eq!(FakeEnv::count(&env.sends), 0, "no keystroke into nowhere");
        assert_eq!(FakeEnv::count(&env.writes), 1, "the text is on the clipboard");
        assert!(restore.is_none() && FakeEnv::count(&env.restores) == 0, "and stays there");
        assert_eq!(FakeEnv::count(&env.takes), 1, "the snapshot is dropped");
        // a field, or an answer nobody could give, pastes as before
        for text_field in [Some(true), None] {
            let env = Arc::new(FakeEnv { text_field, ..Default::default() });
            assert_eq!(run_paste(&env, false).0, PasteOutcome::Pasted, "{text_field:?}");
            assert_eq!(FakeEnv::count(&env.sends), 1);
        }
    }

    #[test]
    fn cancel_right_before_the_keystroke_does_not_inject() {
        let env = Arc::new(FakeEnv { cancel_in_foreground: true, pending: true, ..Default::default() });
        let (out, restore, _) = run_paste(&env, true);
        assert_eq!(out, PasteOutcome::Cancelled);
        assert_eq!(FakeEnv::count(&env.sends), 0);
        restore.expect("restore thread").join().unwrap();
        assert_eq!(FakeEnv::count(&env.restores), 1);
    }

    #[test]
    fn cancel_before_the_clipboard_is_touched_does_nothing() {
        let env = Arc::new(FakeEnv { pending: true, ..Default::default() });
        env.cancel.store(true, Ordering::SeqCst);
        let (out, restore, _) = run_paste(&env, true);
        assert_eq!(out, PasteOutcome::Cancelled);
        assert!(restore.is_none());
        assert_eq!((FakeEnv::count(&env.writes), FakeEnv::count(&env.acquires), FakeEnv::count(&env.sends)), (0, 0, 0));
    }

    #[test]
    fn cancel_without_a_snapshot_has_nothing_to_restore() {
        let env = Arc::new(FakeEnv { cancel_in_foreground: true, ..Default::default() });
        let (out, restore, _) = run_paste(&env, false);
        assert_eq!(out, PasteOutcome::Cancelled);
        assert!(restore.is_none());
        assert_eq!(FakeEnv::count(&env.restores), 0);
    }

    #[test]
    fn uncancelled_paste_injects_once_and_restores_later() {
        let env = Arc::new(FakeEnv { pending: true, ..Default::default() });
        let (out, restore, _) = run_paste(&env, true);
        assert_eq!(out, PasteOutcome::Pasted);
        assert_eq!(FakeEnv::count(&env.sends), 1);
        assert_eq!(FakeEnv::count(&env.restores), 0, "restore waits for RESTORE_DELAY");
        restore.expect("restore thread").join().unwrap();
        assert_eq!(FakeEnv::count(&env.restores), 1);
    }

    #[test]
    fn automatic_paste_preserves_clipboard_when_backup_fails() {
        let env = Arc::new(FakeEnv { pending: false, ..Default::default() });
        assert_eq!(run_paste(&env, true).0, PasteOutcome::ClipboardPreserved);
        assert_eq!(FakeEnv::count(&env.writes), 0);
        assert_eq!(FakeEnv::count(&env.sends), 0);
    }

    /// Saving the clipboard elsewhere would not help here, so the text must not be lost.
    #[test]
    fn a_clipboard_we_may_not_read_gets_the_text() {
        let env = Arc::new(FakeEnv { pending: false, denied: true, ..Default::default() });
        assert!(matches!(run_paste(&env, true).0, PasteOutcome::CopiedOnly { .. }));
        assert_eq!(FakeEnv::count(&env.writes), 1);
        assert_eq!(FakeEnv::count(&env.keeps), 1);
        assert_eq!(FakeEnv::count(&env.sends), 0);
    }

    /// The keystroke went out and the clipboard can tell that nobody read the text.
    #[test]
    fn a_paste_nobody_read_leaves_the_text_on_the_clipboard() {
        let env = Arc::new(FakeEnv { unread: true, pending: true, ..Default::default() });
        let (out, restore, _) = run_paste(&env, true);
        assert_eq!(out, PasteOutcome::NoTextField);
        assert_eq!(FakeEnv::count(&env.sends), 1);
        assert!(restore.is_none() && FakeEnv::count(&env.restores) == 0, "the text stays");
        assert_eq!((FakeEnv::count(&env.takes), FakeEnv::count(&env.keeps)), (1, 1), "for good");
    }

    #[test]
    fn a_blocked_target_gets_the_text_on_the_clipboard_and_no_keystroke() {
        let env = Arc::new(FakeEnv { blocked: Some("why".into()), pending: true, ..Default::default() });
        let (out, restore, _) = run_paste(&env, true);
        assert_eq!(out, PasteOutcome::CopiedOnly { reason: "why".into() });
        assert!(restore.is_none());
        assert_eq!((FakeEnv::count(&env.writes), FakeEnv::count(&env.keeps)), (1, 1));
        assert_eq!((FakeEnv::count(&env.acquires), FakeEnv::count(&env.sends)), (0, 0), "nothing else happened");
    }

    /// The text is only kept for good when nothing is going to be restored over it.
    #[test]
    fn text_is_kept_exactly_when_the_clipboard_is_not_restored() {
        let env = Arc::new(FakeEnv { pending: true, ..Default::default() });
        let (_, restore, _) = run_paste(&env, true);
        restore.expect("restore thread").join().unwrap();
        assert_eq!(FakeEnv::count(&env.keeps), 0);
        let env = Arc::new(FakeEnv::default());
        assert_eq!(run_paste(&env, false).0, PasteOutcome::Pasted);
        assert_eq!(FakeEnv::count(&env.keeps), 1, "the user wants the text on the clipboard");
        let env = Arc::new(FakeEnv { held: true, pending: true, ..Default::default() });
        assert_eq!(run_paste(&env, true).0, copied_only(HELD_REASON));
        assert_eq!(FakeEnv::count(&env.keeps), 1, "left for a manual paste");
    }

    #[test]
    fn typing_leaves_the_clipboard_alone_unless_it_fails() {
        let counts = |e: &FakeEnv| (FakeEnv::count(&e.types), FakeEnv::count(&e.writes), FakeEnv::count(&e.sends), FakeEnv::count(&e.acquires));
        let env = Arc::new(FakeEnv { typed: Some(true), ..Default::default() });
        assert_eq!(run_paste(&env, true).0, PasteOutcome::Pasted);
        assert_eq!(counts(&env), (1, 0, 0, 0));
        // "keep in clipboard" is honoured however the text got there
        let env = Arc::new(FakeEnv { typed: Some(true), ..Default::default() });
        assert_eq!(run_paste(&env, false).0, PasteOutcome::Pasted);
        assert_eq!(counts(&env), (1, 1, 0, 0));
        // it could not be typed, or there is nowhere to type: never lost
        let env = Arc::new(FakeEnv { typed: Some(false), ..Default::default() });
        assert_eq!(run_paste(&env, true).0, copied_only(SEND_FAILED_REASON));
        assert_eq!((counts(&env), FakeEnv::count(&env.keeps)), ((1, 1, 0, 0), 1));
        let env = Arc::new(FakeEnv { typed: Some(true), text_field: Some(false), ..Default::default() });
        assert_eq!(run_paste(&env, true).0, PasteOutcome::NoTextField);
        assert_eq!((counts(&env), FakeEnv::count(&env.keeps)), ((0, 1, 0, 0), 1));
        let env = Arc::new(FakeEnv { typed: Some(true), cancel_in_foreground: true, ..Default::default() });
        assert_eq!(run_paste(&env, true).0, PasteOutcome::Cancelled);
        assert_eq!(counts(&env), (0, 0, 0, 0));
    }
}
