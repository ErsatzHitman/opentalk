//! The mute switch of the default output device through the CoreAudio HAL. Some devices have none
//! (many USB and Bluetooth ones): their volume goes to 0 instead, and the old volume is kept in the
//! marker file. HDMI and DisplayPort monitors often have neither; they cannot be muted.
//!
//! The marker file holds one line per device: its UID, a tab, and the volumes to restore (empty
//! for a real mute switch).
use super::{Backend, marker_file};
use crate::daemon::audio::hal::{self, MAIN, OUTPUT, addr, status};
use crate::{log_info, log_warn};
use objc2_core_audio::{AudioObjectID, kAudioDevicePropertyMute, kAudioDevicePropertyVolumeScalar};
use std::sync::Once;
use std::time::{Duration, Instant};

/// `kAudioHardwareServiceDeviceProperty_VirtualMainVolume`: the volume the system's keys change.
const VIRTUAL_MAIN_VOLUME: u32 = u32::from_be_bytes(*b"vmvc");
/// A volume this low counts as muted.
const SILENT: f32 = 0.001;
/// Remember this many devices at most; the oldest is forgotten first.
const MAX_MARKERS: usize = 8;
/// How long a device may take to follow a mute.
const CONFIRM_WAIT: Duration = Duration::from_millis(250);

pub struct Device;

/// Run once on every thread that uses [`Device`]: listens for devices that come back.
pub fn init_thread() {
    hal::listen_system();
}

/// How a device can be silenced, with the elements (main, or one per channel) that do it.
#[derive(Debug)]
enum Control {
    Mute(Vec<u32>),
    Volume(u32, Vec<u32>),
}

impl Control {
    fn of(dev: AudioObjectID) -> Option<Control> {
        Self::mute(dev).or_else(|| Self::volume(dev))
    }

    fn mute(dev: AudioObjectID) -> Option<Control> {
        Self::elements(dev, kAudioDevicePropertyMute).map(Control::Mute)
    }

    fn volume(dev: AudioObjectID) -> Option<Control> {
        [VIRTUAL_MAIN_VOLUME, kAudioDevicePropertyVolumeScalar].into_iter().find_map(|sel| Some(Control::Volume(sel, Self::elements(dev, sel)?)))
    }

    /// The main element when it can be set, else every channel that can.
    fn elements(dev: AudioObjectID, selector: u32) -> Option<Vec<u32>> {
        if hal::settable(dev, addr(selector, OUTPUT, MAIN)) {
            return Some(vec![MAIN]);
        }
        let channels: Vec<u32> = (1..=8).filter(|&e| hal::settable(dev, addr(selector, OUTPUT, e))).collect();
        (!channels.is_empty()).then_some(channels)
    }

    fn muted(&self, dev: AudioObjectID) -> Option<bool> {
        match self {
            Control::Mute(els) => {
                let on: Option<Vec<u32>> = els.iter().map(|&e| hal::get(dev, addr(kAudioDevicePropertyMute, OUTPUT, e)).ok()).collect();
                on.map(|v| v.iter().all(|&m| m != 0))
            }
            Control::Volume(sel, els) => volumes(dev, *sel, els).map(|v| v.iter().all(|&x| x <= SILENT)),
        }
    }

    /// What `apply(false)` needs to restore the present state.
    fn saved(&self, dev: AudioObjectID) -> String {
        match self {
            Control::Mute(_) => String::new(),
            Control::Volume(sel, els) => volumes(dev, *sel, els).unwrap_or_default().iter().map(f32::to_string).collect::<Vec<_>>().join(" "),
        }
    }

    /// Mute, and make sure the device reads as muted: one that does not would look like "the user
    /// unmuted it" at the end and stay at its lowest volume. Undone when it fails.
    fn mute_confirmed(&self, dev: AudioObjectID, saved: &str) -> Result<(), String> {
        let done = self.apply(dev, true, saved).and_then(|()| {
            let t = Instant::now();
            while self.muted(dev) != Some(true) {
                if t.elapsed() > CONFIRM_WAIT {
                    return Err("the device does not follow".into());
                }
                std::thread::sleep(Duration::from_millis(5));
            }
            Ok(())
        });
        if done.is_err() {
            let _ = self.apply(dev, false, saved);
        }
        done
    }

    fn apply(&self, dev: AudioObjectID, muted: bool, saved: &str) -> Result<(), String> {
        let failed = |e: i32| status(e);
        match self {
            Control::Mute(els) => els.iter().try_for_each(|&e| hal::set(dev, addr(kAudioDevicePropertyMute, OUTPUT, e), &u32::from(muted))).map_err(failed),
            Control::Volume(sel, els) => {
                let v = if muted { vec![0.0; els.len()] } else { parse_volumes(saved) };
                if v.len() != els.len() {
                    return Err(format!("the old volume is not known ({saved:?})"));
                }
                els.iter().zip(&v).try_for_each(|(&e, v)| hal::set(dev, addr(*sel, OUTPUT, e), v)).map_err(failed)
            }
        }
    }
}

fn volumes(dev: AudioObjectID, selector: u32, elements: &[u32]) -> Option<Vec<f32>> {
    elements.iter().map(|&e| hal::get(dev, addr(selector, OUTPUT, e)).ok()).collect()
}

fn parse_volumes(saved: &str) -> Vec<f32> {
    saved.split_whitespace().filter_map(|s| s.parse().ok()).filter(|v| (0.0..=1.0).contains(v)).collect()
}

impl Backend for Device {
    fn default_render(&mut self) -> Option<String> {
        hal::uid(hal::default_output()?)
    }
    fn muted(&mut self, id: &str) -> Option<bool> {
        let dev = hal::by_uid(id)?;
        let Some(control) = Control::of(dev) else {
            static TOLD: Once = Once::new();
            TOLD.call_once(|| log_info!("mute: {id} has neither a mute switch nor a volume; it cannot be muted"));
            return None;
        };
        control.muted(dev)
    }
    fn set_muted(&mut self, id: &str, muted: bool) -> bool {
        let saved = marker::saved(&marker::read(), id).unwrap_or_default();
        let r = hal::by_uid(id)
            .ok_or_else(|| "the device is gone".to_string())
            .and_then(|dev| {
                let control = Control::of(dev).ok_or("no mute control")?;
                if muted { control.mute_confirmed(dev, &saved) } else { control.apply(dev, false, &saved) }
            });
        if let Err(e) = &r {
            log_warn!("mute: setting mute to {muted} on {id} failed: {e}");
        }
        r.is_ok()
    }
    /// Called while the device still plays: this is where the volume to restore is read.
    fn marker_write(&mut self, id: &str) {
        let saved = hal::by_uid(id).and_then(|dev| Some(Control::of(dev)?.saved(dev))).unwrap_or_default();
        marker::write(&marker::with(&marker::read(), id, &saved));
    }
    fn markers(&mut self) -> Vec<String> {
        marker::entries(&marker::read()).map(|(id, _)| id.to_string()).collect()
    }
    fn marker_clear(&mut self, id: &str) {
        marker::write(&marker::without(&marker::read(), id));
    }
}

/// The marker file's text and its edits.
mod marker {
    use super::{MAX_MARKERS, marker_file};

    pub fn read() -> String {
        std::fs::read_to_string(marker_file()).unwrap_or_default()
    }

    pub fn write(text: &str) {
        let _ = if text.is_empty() { std::fs::remove_file(marker_file()) } else { std::fs::write(marker_file(), text) };
    }

    /// (UID, volumes to restore) of every line.
    pub fn entries(text: &str) -> impl DoubleEndedIterator<Item = (&str, &str)> {
        text.lines().map(|l| l.split_once('\t').unwrap_or((l, ""))).filter(|(id, _)| !id.trim().is_empty())
    }

    pub fn saved(text: &str, id: &str) -> Option<String> {
        entries(text).find(|e| e.0 == id).map(|e| e.1.to_string())
    }

    pub fn without(text: &str, id: &str) -> String {
        entries(text).filter(|e| e.0 != id).map(|(id, v)| format!("{id}\t{v}\n")).collect()
    }

    pub fn with(text: &str, id: &str, saved: &str) -> String {
        let all = without(text, id) + &format!("{id}\t{saved}\n");
        let extra = entries(&all).count().saturating_sub(MAX_MARKERS);
        all.lines().skip(extra).map(|l| format!("{l}\n")).collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::daemon::audio::hal::testing::blackhole;

    #[test]
    fn the_marker_keeps_one_line_per_device() {
        let a = marker::with("", "spk", "");
        assert_eq!(a, "spk\t\n");
        let b = marker::with(&a, "usb: dac 1", "0.5 0.25");
        assert_eq!(marker::entries(&b).collect::<Vec<_>>(), [("spk", ""), ("usb: dac 1", "0.5 0.25")]);
        assert_eq!(marker::saved(&b, "usb: dac 1").as_deref(), Some("0.5 0.25"));
        assert_eq!(marker::saved(&b, "other"), None);
        let c = marker::with(&b, "spk", "1"); // muted again: replaced, not doubled
        assert_eq!(marker::entries(&c).collect::<Vec<_>>(), [("usb: dac 1", "0.5 0.25"), ("spk", "1")]);
        assert_eq!(marker::without(&marker::without(&c, "spk"), "usb: dac 1"), "");
    }

    #[test]
    fn the_marker_forgets_the_oldest_devices() {
        let text = (0..20).fold(String::new(), |t, i| marker::with(&t, &format!("d{i}"), ""));
        let ids: Vec<_> = marker::entries(&text).map(|e| e.0.to_string()).collect();
        assert_eq!(ids.len(), MAX_MARKERS);
        assert_eq!((ids[0].as_str(), ids[7].as_str()), ("d12", "d19"));
    }

    #[test]
    fn saved_volumes_parse_back_exactly() {
        let v = [0.4375f32, 0.1, 1.0];
        let text = v.iter().map(f32::to_string).collect::<Vec<_>>().join(" ");
        assert_eq!(parse_volumes(&text), v);
        assert!(parse_volumes("").is_empty());
        assert_eq!(parse_volumes("0.5 NaN 7 x"), [0.5], "nonsense never becomes a volume");
    }

    /// Both ways to silence a device, on a device nobody listens to.
    #[test]
    #[ignore = "desktop: mutes the BlackHole device and puts it back"]
    fn desktop_mute_switch_and_volume_both_restore() {
        let Some(dev) = blackhole() else { return };
        for control in [Control::mute(dev), Control::volume(dev)] {
            let control = control.expect("BlackHole has a mute switch and a volume");
            println!("{control:?}, volume {:?}", control.saved(dev));
            assert_eq!(control.muted(dev), Some(false), "already muted before the test");
            let saved = control.saved(dev);
            control.mute_confirmed(dev, &saved).expect("mute");
            assert_eq!(control.muted(dev), Some(true));
            control.apply(dev, false, &saved).expect("restore");
            assert_eq!(control.muted(dev), Some(false));
            let close = |a: &f32, b: &f32| (a - b).abs() < 0.01; // a driver may round its volume
            let (then, now) = (parse_volumes(&saved), parse_volumes(&control.saved(dev)));
            assert!(then.len() == now.len() && then.iter().zip(&now).all(|(a, b)| close(a, b)), "{then:?} -> {now:?}");
        }
        let volume = Control::volume(dev).expect("volume");
        assert!(volume.apply(dev, false, "").is_err(), "an unknown volume is never guessed");
    }
}
