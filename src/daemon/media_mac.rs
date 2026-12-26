//! "Pause media while dictating" on macOS: pause what plays, and resume only what we paused.
//!
//! macOS has no public API for this. Since 15.4 only Apple's own programs may ask MediaRemote what
//! is playing, so a short script in `/usr/bin/osascript` (media_mac.jxa.js) reads the state and
//! sends the command in one go. Systems before that may lack the class the script needs; there the
//! same private framework still answers inside this process. If neither works, nothing happens.
//!
//! Media that was not playing must never start:
//! - no media key and no "toggle", which start a paused player;
//! - a pause is ours only if the player was seen to change from playing to paused;
//! - a resume is sent only while that same player (process, app and title) is still the current one
//!   and still paused. "Play" without a current player would open Music.
//!
//! Unlike on Windows only the one app macOS regards as "now playing" is paused.
//!
//! One lazily started worker does it all in order, so a quick stop waits for its own pause.

use block2::{DynBlock, RcBlock};
use dispatch2::{DispatchQueue, DispatchRetained};
use objc2::runtime::AnyObject;
use serde_json::Value;
use std::ffi::{CStr, c_void};
use std::io::{Read, Write};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

/// How long `pause_if_playing` may block its caller (a background thread, once the microphone is
/// live). Starting the script and its two commands take 150-250 ms.
const PAUSE_BUDGET: Duration = Duration::from_millis(800);
/// The script waits up to 1 s for the player; a cold start of osascript comes on top.
const HELPER_TIMEOUT: Duration = Duration::from_secs(3);
const SCRIPT: &str = include_str!("media_mac.jxa.js");

enum Cmd {
    /// Run the script once ahead of the first dictation.
    Warm,
    Pause { deadline: Instant, reply: Sender<bool> },
    Resume,
    /// Answered when everything queued before it is done.
    Settle(Sender<()>),
}

static WORKER: OnceLock<Option<Mutex<Sender<Cmd>>>> = OnceLock::new();
/// A pause is queued or running. While a player is stuck, later calls return at once.
static PAUSE_PENDING: AtomicBool = AtomicBool::new(false);

fn worker() -> Option<&'static Mutex<Sender<Cmd>>> {
    WORKER
        .get_or_init(|| {
            let (tx, rx) = mpsc::channel();
            match std::thread::Builder::new().name("media-ctl".into()).spawn(move || worker_main(rx, System::default())) {
                Ok(_) => Some(Mutex::new(tx)),
                Err(e) => {
                    crate::log_warn!("media: cannot start worker thread: {e}");
                    None
                }
            }
        })
        .as_ref()
}

fn send(cmd: Cmd) -> bool {
    let Some(w) = worker() else { return false };
    let tx = w.lock().unwrap_or_else(|p| p.into_inner());
    tx.send(cmd).is_ok()
}

/// Run the script once in the background so the first pause is fast.
pub fn warm() {
    send(Cmd::Warm);
}

/// Pause playing media. Returns true if something was paused (and should be resumed).
pub fn pause_if_playing() -> bool {
    if PAUSE_PENDING.swap(true, Ordering::AcqRel) {
        crate::log_warn!("media: previous pause still running; skipped");
        return false;
    }
    let (reply, rx) = mpsc::channel();
    let deadline = Instant::now() + PAUSE_BUDGET;
    if !send(Cmd::Pause { deadline, reply }) {
        PAUSE_PENDING.store(false, Ordering::Release);
        return false;
    }
    match rx.recv_timeout(PAUSE_BUDGET) {
        Ok(paused) => paused,
        Err(_) => {
            crate::log_warn!("media: pause did not answer within {} ms; skipped", PAUSE_BUDGET.as_millis());
            false
        }
    }
}

/// Resume what `pause_if_playing` paused. Returns immediately; the worker does the work.
pub fn resume() {
    send(Cmd::Resume);
}

/// For quitting: resume what is still paused by us and wait (at most `wait`) until that is done. A
/// resume only queued, or a pause just landing that nobody hears of any more, would leave the player
/// paused for good.
pub fn settle(wait: Duration) {
    let (tx, rx) = mpsc::channel();
    // Never used: nothing to wait for, and no reason to start the worker.
    if WORKER.get().is_some() && send(Cmd::Resume) && send(Cmd::Settle(tx)) {
        let _ = rx.recv_timeout(wait);
    }
}

/// What the worker needs from the system.
trait Player {
    /// Identifies the player that was paused.
    type Owner;
    /// Pause what plays; `Some` only when it was seen to go from playing to paused.
    fn pause(&mut self) -> Option<Self::Owner>;
    /// Resume `owner` if it is still the current player and still paused.
    fn resume(&mut self, owner: Self::Owner);
    fn warm(&mut self);
}

fn worker_main<P: Player>(rx: Receiver<Cmd>, mut player: P) {
    let mut paused: Option<P::Owner> = None;
    while let Ok(cmd) = rx.recv() {
        match cmd {
            Cmd::Warm => player.warm(),
            Cmd::Pause { deadline, reply } => {
                // The caller gives up at the deadline and then never asks for a resume.
                let owner = if Instant::now() < deadline { player.pause() } else { None };
                PAUSE_PENDING.store(false, Ordering::Release);
                let in_time = Instant::now() < deadline;
                let heard = reply.send(owner.is_some() && in_time).is_ok();
                match owner {
                    Some(o) if !in_time || !heard => {
                        crate::log_warn!("media: pause finished after the deadline; resuming it");
                        player.resume(o);
                    }
                    Some(o) => paused = Some(o),
                    None => {}
                }
            }
            Cmd::Resume => {
                if let Some(o) = paused.take() {
                    player.resume(o);
                }
            }
            Cmd::Settle(done) => {
                let _ = done.send(());
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// The script

/// One run of the script. The owner goes in on stdin: arguments (a media title) show up in `ps`.
fn helper(action: &str, owner: &Value) -> Option<Value> {
    let spawned = Command::new("/usr/bin/osascript")
        .args(["-l", "JavaScript", "-", action])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn();
    let mut child = match spawned {
        Ok(c) => c,
        Err(e) => {
            crate::log_warn!("media: cannot run osascript: {e}");
            return None;
        }
    };
    if let Some(mut stdin) = child.stdin.take() {
        // Dropped at the end of the block: the script ends where stdin does.
        let _ = stdin.write_all(format!("const OWNER = {owner};\n{SCRIPT}").as_bytes());
    }
    let (tx, rx) = mpsc::channel();
    if let Some(mut stdout) = child.stdout.take() {
        let _ = std::thread::Builder::new().name("media-reply".into()).spawn(move || {
            let mut s = String::new();
            let _ = stdout.read_to_string(&mut s);
            let _ = tx.send(s);
        });
    }
    let reply = rx.recv_timeout(HELPER_TIMEOUT);
    if reply.is_err() {
        crate::log_warn!("media: the {action} script did not answer");
        let _ = child.kill();
    }
    let _ = child.wait();
    serde_json::from_str(reply.ok()?.trim()).ok()
}

/// The script's verdict ("done", "none", ...).
fn verdict(reply: &Value) -> &str {
    reply["r"].as_str().unwrap_or("unavailable")
}

/// The player a pause reply makes ours: only one that was seen to stop.
fn paused_owner(reply: &Value) -> Option<Value> {
    (verdict(reply) == "done" && reply["now"]["pid"].as_i64().is_some_and(|p| p > 0)).then(|| reply["now"].clone())
}

enum Owner {
    Script(Value),
    /// Paused through [`MediaRemote`]: the player's process id.
    InProcess(i32),
}

#[derive(Default)]
struct System {
    /// The in-process way, set up once the script turned out not to work here.
    fallback: Option<Option<MediaRemote>>,
}

impl System {
    fn fallback(&mut self) -> Option<&MediaRemote> {
        self.fallback
            .get_or_insert_with(|| {
                let mr = MediaRemote::load();
                crate::log_info!("media: no script access to the playing media; in-process access: {}", mr.is_some());
                mr
            })
            .as_ref()
    }
}

impl Player for System {
    type Owner = Owner;
    fn pause(&mut self) -> Option<Owner> {
        let t = Instant::now();
        let reply = if self.fallback.is_some() { Value::Null } else { helper("pause", &Value::Null)? };
        if verdict(&reply) == "unavailable" {
            return self.fallback()?.pause().map(Owner::InProcess);
        }
        crate::log_info!("media: pause -> {} in {} ms", verdict(&reply), t.elapsed().as_millis());
        paused_owner(&reply).map(Owner::Script)
    }
    fn resume(&mut self, owner: Owner) {
        match owner {
            Owner::Script(o) => {
                let reply = helper("resume", &o);
                crate::log_info!("media: resume -> {}", reply.as_ref().map_or("no answer", verdict));
            }
            Owner::InProcess(pid) => {
                if let Some(mr) = self.fallback() {
                    mr.resume(pid);
                }
            }
        }
    }
    fn warm(&mut self) {
        if helper("get", &Value::Null).is_some_and(|r| verdict(&r) == "unavailable") {
            self.fallback();
        }
    }
}

// ---------------------------------------------------------------------------------------------
// MediaRemote in this process (before macOS 15.4; later systems answer "nobody")

type GetIsPlaying = unsafe extern "C" fn(&DispatchQueue, &DynBlock<dyn Fn(u8)>);
type GetPid = unsafe extern "C" fn(&DispatchQueue, &DynBlock<dyn Fn(i32)>);
type SendCommand = unsafe extern "C" fn(u32, *const AnyObject) -> u8;

const PLAY: u32 = 0;
const PAUSE: u32 = 1;

struct MediaRemote {
    is_playing: GetIsPlaying,
    pid: GetPid,
    send: SendCommand,
    queue: DispatchRetained<DispatchQueue>,
}

impl MediaRemote {
    fn load() -> Option<MediaRemote> {
        // SAFETY: loads a system framework that is never unloaded; each symbol is checked and has
        // the C signature known for it since macOS 10.12.
        unsafe {
            let lib = libc::dlopen(c"/System/Library/PrivateFrameworks/MediaRemote.framework/MediaRemote".as_ptr(), libc::RTLD_LAZY);
            if lib.is_null() {
                return None;
            }
            let symbol = |name: &CStr| Some(libc::dlsym(lib, name.as_ptr())).filter(|p| !p.is_null());
            Some(MediaRemote {
                is_playing: std::mem::transmute::<*mut c_void, GetIsPlaying>(symbol(c"MRMediaRemoteGetNowPlayingApplicationIsPlaying")?),
                pid: std::mem::transmute::<*mut c_void, GetPid>(symbol(c"MRMediaRemoteGetNowPlayingApplicationPID")?),
                send: std::mem::transmute::<*mut c_void, SendCommand>(symbol(c"MRMediaRemoteSendCommand")?),
                queue: DispatchQueue::new("com.opentalk.media", None),
            })
        }
    }

    /// The current player's process id and whether it plays; `None` when there is none.
    fn state(&self) -> Option<(i32, bool)> {
        const WAIT: Duration = Duration::from_millis(500);
        let (pid_tx, pid_rx) = mpsc::channel();
        let (playing_tx, playing_rx) = mpsc::channel();
        let on_pid = RcBlock::new(move |pid: i32| {
            let _ = pid_tx.send(pid);
        });
        let on_playing = RcBlock::new(move |playing: u8| {
            let _ = playing_tx.send(playing != 0);
        });
        // SAFETY: both functions copy the block and call it on the queue.
        unsafe {
            (self.pid)(&self.queue, &on_pid);
            (self.is_playing)(&self.queue, &on_playing);
        }
        let pid = pid_rx.recv_timeout(WAIT).ok().filter(|&p| p > 0)?;
        Some((pid, playing_rx.recv_timeout(WAIT).ok()?))
    }

    fn send(&self, command: u32) {
        // SAFETY: plain call; the options dictionary may be null.
        unsafe { (self.send)(command, std::ptr::null()) };
    }

    fn pause(&self) -> Option<i32> {
        let (pid, true) = self.state()? else { return None };
        self.send(PAUSE);
        let sent = Instant::now();
        while sent.elapsed() < Duration::from_secs(1) {
            std::thread::sleep(Duration::from_millis(20));
            if self.state() == Some((pid, false)) {
                return Some(pid);
            }
        }
        None
    }

    fn resume(&self, ours: i32) {
        if self.state() == Some((ours, false)) {
            self.send(PLAY);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use std::sync::Arc;

    /// A player with one track. `delay` is how long it takes to pause.
    #[derive(Clone)]
    struct Fake {
        playing: Arc<AtomicBool>,
        delay: Duration,
        log: Arc<Mutex<Vec<&'static str>>>,
    }

    impl Player for Fake {
        type Owner = ();
        fn pause(&mut self) -> Option<()> {
            std::thread::sleep(self.delay);
            let was = self.playing.swap(false, Ordering::SeqCst);
            was.then(|| self.log.lock().unwrap().push("pause"))
        }
        fn resume(&mut self, _: ()) {
            self.playing.store(true, Ordering::SeqCst);
            self.log.lock().unwrap().push("play");
        }
        fn warm(&mut self) {}
    }

    /// Runs `script` against a worker with a fake player and returns what the player was told.
    fn run(playing: bool, delay: Duration, script: impl FnOnce(&Sender<Cmd>)) -> (Vec<&'static str>, bool) {
        let fake = Fake { playing: Arc::new(AtomicBool::new(playing)), delay, log: Arc::default() };
        let (tx, rx) = mpsc::channel();
        let player = fake.clone();
        let t = std::thread::spawn(move || worker_main(rx, player));
        script(&tx);
        drop(tx);
        t.join().unwrap();
        (fake.log.lock().unwrap().clone(), fake.playing.load(Ordering::SeqCst))
    }

    fn pause(tx: &Sender<Cmd>, budget: Duration) -> Receiver<bool> {
        let (reply, rx) = mpsc::channel();
        tx.send(Cmd::Pause { deadline: Instant::now() + budget, reply }).unwrap();
        rx
    }

    const LONG: Duration = Duration::from_secs(60);

    #[test]
    fn resumes_only_what_it_paused_and_only_once() {
        let (log, playing) = run(true, Duration::ZERO, |tx| {
            assert_eq!(pause(tx, LONG).recv(), Ok(true));
            tx.send(Cmd::Resume).unwrap();
            tx.send(Cmd::Resume).unwrap();
        });
        assert_eq!(log, ["pause", "play"]);
        assert!(playing);
    }

    #[test]
    fn never_starts_media_that_was_not_playing() {
        let (log, playing) = run(false, Duration::ZERO, |tx| {
            assert_eq!(pause(tx, LONG).recv(), Ok(false));
            tx.send(Cmd::Resume).unwrap();
        });
        assert!(log.is_empty() && !playing);
    }

    #[test]
    fn an_expired_pause_touches_nothing() {
        let (log, playing) = run(true, Duration::ZERO, |tx| {
            assert_eq!(pause(tx, Duration::ZERO).recv(), Ok(false));
        });
        assert!(log.is_empty() && playing);
    }

    #[test]
    fn a_late_pause_is_undone_because_the_caller_will_not_resume() {
        let (log, playing) = run(true, Duration::from_millis(60), |tx| {
            assert_eq!(pause(tx, Duration::from_millis(20)).recv(), Ok(false));
        });
        assert_eq!(log, ["pause", "play"]);
        assert!(playing);
        // The same when the caller stopped listening.
        let (log, _) = run(true, Duration::from_millis(60), |tx| drop(pause(tx, LONG)));
        assert_eq!(log, ["pause", "play"]);
    }

    #[test]
    fn settle_answers_after_the_queued_resume() {
        run(true, Duration::ZERO, |tx| {
            assert_eq!(pause(tx, LONG).recv(), Ok(true));
            tx.send(Cmd::Resume).unwrap();
            let (done, rx) = mpsc::channel();
            tx.send(Cmd::Settle(done)).unwrap();
            assert_eq!(rx.recv(), Ok(()));
        });
    }

    #[test]
    fn only_a_confirmed_pause_is_ours() {
        let now = json!({"pid": 42, "bundle": "com.apple.Music", "title": "Song \"1\"", "playing": true});
        assert_eq!(paused_owner(&json!({"r": "done", "now": now})), Some(now.clone()));
        for r in ["unconfirmed", "nothing", "state", "not-ours", "unavailable"] {
            assert_eq!(paused_owner(&json!({"r": r, "now": now})), None, "{r}");
        }
        for reply in [json!({"r": "none"}), json!({"r": "done"}), json!({"r": "done", "now": {"pid": 0}}), json!(7), Value::Null] {
            assert_eq!(paused_owner(&reply), None, "{reply}");
        }
        assert_eq!(verdict(&Value::Null), "unavailable");
    }

    fn music_runs() -> bool {
        Command::new("/usr/bin/pgrep").args(["-x", "Music"]).output().expect("pgrep").status.success()
    }

    /// The real script on this Mac. With nothing playing neither command may do anything, least of
    /// all open Music.
    #[test]
    #[ignore = "desktop: asks the system what is playing"]
    fn desktop_media_script_answers_and_starts_nothing() {
        let music = music_runs();
        let t = Instant::now();
        let state = helper("get", &Value::Null).expect("the script answers with JSON");
        println!("get -> {state} in {:?}", t.elapsed());
        let known = verdict(&state) != "unavailable";
        assert!(known || !crate::core::mac::os_at_least(15, 4), "MediaRemote cannot be read by osascript on this macOS");
        let somebody_plays = state["now"]["playing"] == json!(true);
        if somebody_plays {
            println!("media is playing: only the state was checked");
            return;
        }
        let r = helper("pause", &Value::Null).expect("answer");
        assert!(["none", "nothing", "unavailable"].contains(&verdict(&r)), "{r}");
        // A player that is gone must not be "resumed".
        let ghost = json!({"pid": 1, "bundle": "com.example.\u{2028}ghost", "title": "It's \"over\"", "playing": true});
        let r = helper("resume", &ghost).expect("answer");
        assert!(["none", "not-ours", "unavailable"].contains(&verdict(&r)), "{r}");
        std::thread::sleep(Duration::from_secs(2));
        assert_eq!(music_runs(), music, "Music was opened");
    }

    /// Whatever plays is paused and plays again afterwards; with nothing playing nothing changes.
    #[test]
    #[ignore = "desktop: pauses and resumes whatever media is playing"]
    fn desktop_media_roundtrip_restores_playback() {
        let playing = || helper("get", &Value::Null).is_some_and(|r| r["now"]["playing"] == json!(true));
        warm();
        settle(Duration::from_secs(5));
        let before = playing();
        let t = Instant::now();
        let paused = pause_if_playing();
        println!("playing before: {before}; pause_if_playing -> {paused} in {:?}", t.elapsed());
        assert!(t.elapsed() < PAUSE_BUDGET + Duration::from_millis(100), "blocked {:?}", t.elapsed());
        if verdict(&helper("get", &Value::Null).expect("answer")) != "unavailable" {
            assert_eq!(paused, before);
        }
        resume();
        resume(); // nothing left to resume: a no-op
        settle(Duration::from_secs(5));
        assert_eq!(playing(), before, "playback not restored");
    }

    #[test]
    #[ignore = "desktop: talks to MediaRemote in this process"]
    fn desktop_in_process_media_remote_answers() {
        let mr = MediaRemote::load().expect("MediaRemote and its functions exist");
        println!("in-process state: {:?}", mr.state());
    }
}
