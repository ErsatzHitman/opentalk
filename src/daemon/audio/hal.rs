//! CoreAudio HAL basics for the capture, mute and cue code: properties, device lookup, change events.
//!
//! Devices are named by their UID everywhere outside this process's memory: the numeric
//! `AudioObjectID` changes when a device reconnects.
use crate::log_warn;
use block2::RcBlock;
use dispatch2::{DispatchQueue, DispatchRetained};
use objc2_core_audio::*;
use objc2_core_foundation::{CFRetained, CFString};
use std::ffi::c_void;
use std::mem::{MaybeUninit, size_of};
use std::ptr::{NonNull, null};
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Mutex, OnceLock};

pub const SYSTEM: AudioObjectID = kAudioObjectSystemObject as AudioObjectID;
pub const GLOBAL: u32 = kAudioObjectPropertyScopeGlobal;
pub const INPUT: u32 = kAudioObjectPropertyScopeInput;
pub const OUTPUT: u32 = kAudioObjectPropertyScopeOutput;
pub const MAIN: u32 = kAudioObjectPropertyElementMain;

/// A property's address: selector, scope, element.
pub fn addr(selector: u32, scope: u32, element: u32) -> AudioObjectPropertyAddress {
    AudioObjectPropertyAddress { mSelector: selector, mScope: scope, mElement: element }
}

/// CoreAudio status codes are mostly four characters.
pub fn status(st: i32) -> String {
    let b = st.to_be_bytes();
    if b.iter().all(|c| (0x20..0x7f).contains(c)) { format!("'{}'", String::from_utf8_lossy(&b)) } else { st.to_string() }
}

/// Read a fixed-size property. `T` must be the plain C type the header documents for it.
pub fn get<T: Copy>(id: AudioObjectID, a: AudioObjectPropertyAddress) -> Result<T, i32> {
    let mut v = MaybeUninit::<T>::uninit();
    let mut size = size_of::<T>() as u32;
    // SAFETY: the out-pointer has room for `size` bytes; all pointers reference live locals.
    let st = unsafe { AudioObjectGetPropertyData(id, NonNull::from(&a), 0, null(), NonNull::from(&mut size), NonNull::from(&mut v).cast()) };
    if st != 0 {
        return Err(st);
    }
    if size as usize != size_of::<T>() {
        return Err(kAudioHardwareBadPropertySizeError);
    }
    // SAFETY: the call filled all of it.
    Ok(unsafe { v.assume_init() })
}

pub fn set<T: Copy>(id: AudioObjectID, a: AudioObjectPropertyAddress, v: &T) -> Result<(), i32> {
    // SAFETY: `v` is readable for its own size; CoreAudio copies it.
    let st = unsafe { AudioObjectSetPropertyData(id, NonNull::from(&a), 0, null(), size_of::<T>() as u32, NonNull::from(v).cast()) };
    if st == 0 { Ok(()) } else { Err(st) }
}

/// A list of object ids (devices, streams); empty when unreadable.
pub fn get_ids(id: AudioObjectID, a: AudioObjectPropertyAddress) -> Vec<AudioObjectID> {
    let mut size = 0u32;
    // SAFETY: pointers reference live locals.
    if unsafe { AudioObjectGetPropertyDataSize(id, NonNull::from(&a), 0, null(), NonNull::from(&mut size)) } != 0 {
        return Vec::new();
    }
    let mut v = vec![0 as AudioObjectID; size as usize / size_of::<AudioObjectID>()];
    if v.is_empty() {
        return v;
    }
    // SAFETY: the buffer has room for `size` bytes.
    let st = unsafe { AudioObjectGetPropertyData(id, NonNull::from(&a), 0, null(), NonNull::from(&mut size), NonNull::from(v.as_mut_slice()).cast()) };
    // The list can shrink between the two calls.
    v.truncate(if st == 0 { size as usize / size_of::<AudioObjectID>() } else { 0 });
    v
}

fn get_string(id: AudioObjectID, a: AudioObjectPropertyAddress) -> Option<String> {
    let p: *mut CFString = get(id, a).ok()?;
    // SAFETY: CFString properties are returned retained; `from_raw` takes that reference.
    let s = unsafe { CFRetained::from_raw(NonNull::new(p)?) };
    Some(s.to_string()).filter(|s| !s.is_empty())
}

pub fn settable(id: AudioObjectID, a: AudioObjectPropertyAddress) -> bool {
    let mut yes = 0u8;
    // SAFETY: pointers reference live locals.
    unsafe { AudioObjectHasProperty(id, NonNull::from(&a)) && AudioObjectIsPropertySettable(id, NonNull::from(&a), NonNull::from(&mut yes)) == 0 && yes != 0 }
}

// ---------------------------------------------------------------------------------------------
// Devices

pub fn uid(dev: AudioObjectID) -> Option<String> {
    get_string(dev, addr(kAudioDevicePropertyDeviceUID, GLOBAL, MAIN))
}

pub fn name(dev: AudioObjectID) -> Option<String> {
    get_string(dev, addr(kAudioObjectPropertyName, GLOBAL, MAIN))
}

/// The present device with this UID.
pub fn by_uid(uid: &str) -> Option<AudioObjectID> {
    let uid = CFString::from_str(uid);
    let qualifier: *const CFString = &*uid;
    let a = addr(kAudioHardwarePropertyTranslateUIDToDevice, GLOBAL, MAIN);
    let (mut dev, mut size) = (kAudioObjectUnknown, size_of::<AudioObjectID>() as u32);
    // SAFETY: the qualifier is a pointer to a CFStringRef, as documented; `uid` outlives the call.
    let st = unsafe {
        AudioObjectGetPropertyData(
            SYSTEM,
            NonNull::from(&a),
            size_of::<*const CFString>() as u32,
            (&raw const qualifier).cast::<c_void>(),
            NonNull::from(&mut size),
            NonNull::from(&mut dev).cast(),
        )
    };
    (st == 0 && dev != kAudioObjectUnknown).then_some(dev)
}

pub fn default_input() -> Option<AudioObjectID> {
    get(SYSTEM, addr(kAudioHardwarePropertyDefaultInputDevice, GLOBAL, MAIN)).ok().filter(|&d| d != kAudioObjectUnknown)
}

pub fn default_output() -> Option<AudioObjectID> {
    get(SYSTEM, addr(kAudioHardwarePropertyDefaultOutputDevice, GLOBAL, MAIN)).ok().filter(|&d| d != kAudioObjectUnknown)
}

pub fn streams(dev: AudioObjectID, scope: u32) -> Vec<AudioObjectID> {
    get_ids(dev, addr(kAudioDevicePropertyStreams, scope, MAIN))
}

pub fn alive(dev: AudioObjectID) -> bool {
    get::<u32>(dev, addr(kAudioDevicePropertyDeviceIsAlive, GLOBAL, MAIN)) == Ok(1)
}

fn transport(dev: AudioObjectID) -> u32 {
    get(dev, addr(kAudioDevicePropertyTransportType, GLOBAL, MAIN)).unwrap_or(kAudioDeviceTransportTypeUnknown)
}

/// Microphones that need seconds, not milliseconds, before sound arrives: a Bluetooth headset
/// changes its profile first, an iPhone (Continuity) connects first.
pub fn starts_slowly(dev: AudioObjectID) -> bool {
    [
        kAudioDeviceTransportTypeBluetooth,
        kAudioDeviceTransportTypeBluetoothLE,
        kAudioDeviceTransportTypeContinuityCaptureWired,
        kAudioDeviceTransportTypeContinuityCaptureWireless,
    ]
    .contains(&transport(dev))
}

/// The microphone in the Mac's own case. A headset in the headphone jack is "built-in" for its
/// transport too, but it has its own device (Apple silicon) or data source (Intel).
pub fn is_case_mic(dev: AudioObjectID) -> bool {
    transport(dev) == kAudioDeviceTransportTypeBuiltIn
        && !uid(dev).is_some_and(|u| u.contains("HeadphoneInput"))
        && get::<u32>(dev, addr(kAudioDevicePropertyDataSource, INPUT, MAIN)) != Ok(u32::from_be_bytes(*b"emic"))
}

/// Every input device the user may pick.
pub fn inputs() -> Vec<AudioObjectID> {
    get_ids(SYSTEM, addr(kAudioHardwarePropertyDevices, GLOBAL, MAIN))
        .into_iter()
        .filter(|&d| !streams(d, INPUT).is_empty())
        .filter(|&d| get::<u32>(d, addr(kAudioDevicePropertyIsHidden, GLOBAL, MAIN)) != Ok(1))
        .collect()
}

// ---------------------------------------------------------------------------------------------
// Change events

/// Bumped on every event we listen for; a recording compares it to know that it must look again.
static CHANGES: AtomicU32 = AtomicU32::new(0);
/// Bumped when coreaudiod restarted: listeners and open streams from before are dead.
static RESTARTS: AtomicU32 = AtomicU32::new(0);

pub fn changes() -> u32 {
    CHANGES.load(Ordering::Acquire)
}

pub fn restarts() -> u32 {
    RESTARTS.load(Ordering::Acquire)
}

struct Listener {
    queue: DispatchRetained<DispatchQueue>,
    block: RcBlock<dyn Fn(u32, NonNull<AudioObjectPropertyAddress>)>,
}
// SAFETY: the queue is thread-safe; the block captures nothing and is only handed to CoreAudio.
unsafe impl Send for Listener {}
unsafe impl Sync for Listener {}

/// The one block that hears every event, on its own queue.
fn listener() -> &'static Listener {
    static L: OnceLock<Listener> = OnceLock::new();
    L.get_or_init(|| Listener {
        queue: DispatchQueue::new("com.opentalk.audio-events", None),
        block: RcBlock::new(|n: u32, addresses: NonNull<AudioObjectPropertyAddress>| {
            // SAFETY: CoreAudio passes `n` addresses that are valid during the call.
            let changed = |selector| (0..n as usize).any(|i| unsafe { addresses.add(i).read() }.mSelector == selector);
            if changed(kAudioHardwarePropertyServiceRestarted) {
                RESTARTS.fetch_add(1, Ordering::Release);
            }
            CHANGES.fetch_add(1, Ordering::Release);
            super::engine::revalidate();
            if changed(kAudioHardwarePropertyDevices) || changed(kAudioHardwarePropertyServiceRestarted) {
                crate::daemon::muteaudio::devices_changed();
            }
        }),
    })
}

/// Listen for changes of one property. `on == false` removes exactly what `on == true` added.
pub fn listen(id: AudioObjectID, selector: u32, scope: u32, on: bool) -> i32 {
    let (l, a) = (listener(), addr(selector, scope, MAIN));
    let block = RcBlock::as_ptr(&l.block);
    // SAFETY: the queue and the block live as long as the process.
    unsafe {
        if on {
            AudioObjectAddPropertyListenerBlock(id, NonNull::from(&a), Some(&l.queue), block)
        } else {
            AudioObjectRemovePropertyListenerBlock(id, NonNull::from(&a), Some(&l.queue), block)
        }
    }
}

/// Listen for device set, default device and service changes. Cheap to repeat: it only acts the
/// first time and after a restart of coreaudiod, which forgets all listeners.
pub fn listen_system() {
    static SINCE: Mutex<Option<u32>> = Mutex::new(None);
    let mut since = SINCE.lock().unwrap_or_else(|e| e.into_inner());
    let now = restarts();
    if *since == Some(now) {
        return;
    }
    for selector in [kAudioHardwarePropertyDefaultInputDevice, kAudioHardwarePropertyDevices, kAudioHardwarePropertyServiceRestarted] {
        if since.is_some() {
            listen(SYSTEM, selector, GLOBAL, false);
        }
        let st = listen(SYSTEM, selector, GLOBAL, true);
        if st != 0 {
            log_warn!("audio: cannot watch for device changes: {}", status(st));
        }
    }
    *since = Some(now);
}

/// Helpers for tests on real devices.
#[cfg(test)]
pub mod testing {
    use super::*;
    use std::time::{Duration, Instant};

    /// The BlackHole loopback driver's device: what is played to it can be recorded from it. Where
    /// `OPENTALK_REQUIRE_BLACKHOLE=1` (CI) it must be there.
    pub fn blackhole() -> Option<AudioObjectID> {
        let dev = inputs().into_iter().find(|&d| name(d).is_some_and(|n| n.contains("BlackHole")));
        if dev.is_none() {
            let required = std::env::var("OPENTALK_REQUIRE_BLACKHOLE").is_ok_and(|v| v == "1");
            assert!(!required, "OPENTALK_REQUIRE_BLACKHOLE=1, but there is no BlackHole device among {:?}", inputs().into_iter().map(name).collect::<Vec<_>>());
            println!("no BlackHole loopback device: what needs it is NOT RUN (brew install --cask blackhole-2ch, then sudo killall coreaudiod)");
        }
        dev
    }

    fn set_default_output(dev: AudioObjectID) {
        set(SYSTEM, addr(kAudioHardwarePropertyDefaultOutputDevice, GLOBAL, MAIN), &dev).expect("set the default output");
        wait_for("the default output to change", || default_output() == Some(dev));
    }

    pub fn wait_for(what: &str, done: impl Fn() -> bool) {
        let t = Instant::now();
        while !done() {
            assert!(t.elapsed() < Duration::from_secs(3), "waited too long for {what}");
            std::thread::sleep(Duration::from_millis(10));
        }
    }

    /// Makes a device the default output until dropped.
    pub struct DefaultOutput(Option<AudioObjectID>);
    impl DefaultOutput {
        pub fn set(dev: AudioObjectID) -> DefaultOutput {
            let before = DefaultOutput(default_output().filter(|&d| d != dev));
            set_default_output(dev);
            before
        }
    }
    impl Drop for DefaultOutput {
        fn drop(&mut self) {
            if let Some(dev) = self.0 {
                let _ = set(SYSTEM, addr(kAudioHardwarePropertyDefaultOutputDevice, GLOBAL, MAIN), &dev);
            }
        }
    }

    /// Amplitude (0..1) of the `hz` component of 16 kHz audio.
    pub fn level_at(samples: &[i16], hz: f64) -> f64 {
        let w = 2.0 * std::f64::consts::PI * hz / 16_000.0;
        let (mut re, mut im) = (0.0, 0.0);
        for (i, &s) in samples.iter().enumerate() {
            let x = f64::from(s) / 32768.0;
            re += x * (w * i as f64).cos();
            im += x * (w * i as f64).sin();
        }
        2.0 * re.hypot(im) / samples.len().max(1) as f64
    }

    #[test]
    fn level_at_finds_a_tone() {
        let tone: Vec<i16> = (0..1600).map(|i| (0.5 * 32767.0 * (2.0 * std::f64::consts::PI * 1000.0 * i as f64 / 16_000.0).sin()) as i16).collect();
        assert!((level_at(&tone, 1000.0) - 0.5).abs() < 0.01);
        assert!(level_at(&tone, 2000.0) < 0.01);
    }

    /// Reading the real device list works on any Mac, with or without devices.
    #[test]
    fn devices_have_ids_and_the_default_is_one_of_them() {
        for d in inputs() {
            let id = uid(d).expect("a device without UID");
            assert_eq!(by_uid(&id), Some(d));
            assert!(alive(d) && name(d).is_some());
        }
        assert_eq!(by_uid("no such device"), None);
        assert_eq!(uid(kAudioObjectUnknown), None);
        println!("lid closed: {}", super::super::lid::closed());
    }
}
