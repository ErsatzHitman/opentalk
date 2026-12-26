//! `IAudioEndpointVolume` on the default render endpoint, through the shared device enumerator.
use super::{Backend, marker_file};
use crate::log_warn;

pub struct Device;

/// Run once on every thread that uses [`Device`].
pub fn init_thread() {
    crate::daemon::audio::wasapi::ensure_com();
}

impl Device {
    fn volume(id: &str) -> Option<windows::Win32::Media::Audio::Endpoints::IAudioEndpointVolume> {
        use windows::Win32::Media::Audio::Endpoints::IAudioEndpointVolume;
        use windows::Win32::System::Com::CLSCTX_ALL;
        use windows::core::HSTRING;
        let en = crate::daemon::audio::wasapi::enumerator().ok()?;
        // SAFETY: documented interface calls on objects we own.
        unsafe {
            let dev = en.GetDevice(&HSTRING::from(id)).ok()?;
            dev.Activate::<IAudioEndpointVolume>(CLSCTX_ALL, None).ok()
        }
    }
}

impl Backend for Device {
    fn default_render(&mut self) -> Option<String> {
        use windows::Win32::Media::Audio::{eConsole, eRender};
        let en = crate::daemon::audio::wasapi::enumerator().ok()?;
        // SAFETY: documented call; the device is dropped after reading its id.
        let dev = unsafe { en.GetDefaultAudioEndpoint(eRender, eConsole) }.ok()?;
        Some(crate::daemon::audio::wasapi::device_id(&dev)).filter(|s| !s.is_empty())
    }
    fn muted(&mut self, id: &str) -> Option<bool> {
        // SAFETY: GetMute on an activated endpoint volume.
        unsafe { Self::volume(id)?.GetMute() }.ok().map(|b| b.as_bool())
    }
    fn set_muted(&mut self, id: &str, muted: bool) -> bool {
        let Some(v) = Self::volume(id) else { return false };
        // SAFETY: a null event context is allowed.
        let r = unsafe { v.SetMute(muted, std::ptr::null()) };
        if let Err(e) = &r {
            log_warn!("mute: SetMute({muted}) failed: {e}");
        }
        r.is_ok()
    }
    fn marker_write(&mut self, id: &str) {
        let _ = std::fs::write(marker_file(), id);
    }
    fn markers(&mut self) -> Vec<String> {
        std::fs::read_to_string(marker_file()).ok().map(|s| s.trim().to_string()).filter(|s| !s.is_empty()).into_iter().collect()
    }
    fn marker_clear(&mut self, _id: &str) {
        let _ = std::fs::remove_file(marker_file());
    }
}
