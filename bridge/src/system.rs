//! What this system can do for windows, and where the pointer is.
use crate::place::Area;
use crate::wire::Able;

pub const NO: u8 = 0;
pub const YES: u8 = 1;
pub const UNKNOWN: u8 = 2;
/// An overlay works, but nothing shows through it.
pub const OPAQUE: u8 = 3;

/// Rune takes Wayland when there is a compositor, else X11.
#[cfg(target_os = "linux")]
pub fn on_wayland() -> bool {
    use std::sync::OnceLock;
    static W: OnceLock<bool> = OnceLock::new();
    let set = |name| std::env::var_os(name).is_some_and(|v| !v.is_empty());
    *W.get_or_init(|| set("WAYLAND_DISPLAY") || set("WAYLAND_SOCKET"))
}
#[cfg(not(target_os = "linux"))]
pub fn on_wayland() -> bool {
    false
}

/// Whether overlays are placed by the compositor, relative to one display.
pub fn layer_shell() -> bool {
    #[cfg(target_os = "linux")]
    if on_wayland() {
        return wayland::globals().is_some_and(|g| g.iter().any(|g| g == "zwlr_layer_shell_v1"));
    }
    false
}

/// On Wayland without layer-shell (GNOME) an overlay that takes no keys can be a window of the X
/// server beside the compositor, if the program wants that.
pub fn beside_wayland(x11_overlays: bool) -> bool {
    let server = || std::env::var_os("DISPLAY").is_some_and(|v| !v.is_empty());
    on_wayland() && !layer_shell() && x11_overlays && server()
}

/// Whether what is behind an overlay shows through it. An X server alone paints black there: it takes
/// a compositor, which holds this selection. Under Wayland the X server beside it always has one.
#[cfg(target_os = "linux")]
pub fn see_through() -> bool {
    let composited = || {
        let (x, screen) = rune_x11::connect(None).ok()?;
        let name = format!("_NET_WM_CM_S{screen}");
        let atom = x.intern_atom(false, name.as_bytes()).ok()?.reply().ok()?.atom;
        Some(x.get_selection_owner(atom).ok()?.reply().ok()?.owner != 0)
    };
    on_wayland() || composited().unwrap_or(true)
}
#[cfg(not(target_os = "linux"))]
pub fn see_through() -> bool {
    true
}

/// Whether the pointer that drags an overlay is told relative to where the overlay is now. KWin and
/// Hyprland do; wlroots and Smithay keep to where it was when the button went down, which is what
/// everybody else means by a drag.
pub fn drags_follow() -> bool {
    #[cfg(target_os = "linux")]
    if layer_shell() {
        let follows = |g: &String| g.starts_with("hyprland_") || g.starts_with("org_kde_plasma_");
        return wayland::globals().is_some_and(|g| g.iter().any(follows));
    }
    false
}

/// Before any window is open. An overlay's own report is exact and may differ: one that takes keys
/// cannot use the X server under GNOME.
#[cfg(target_os = "linux")]
pub fn able(x11_overlays: bool) -> Able {
    if !on_wayland() {
        return Able { tray: UNKNOWN, overlay: YES, position: YES, blur: NO };
    }
    let Some(globals) = wayland::globals() else {
        return Able { tray: UNKNOWN, overlay: UNKNOWN, position: UNKNOWN, blur: UNKNOWN };
    };
    let has = |name: &str| globals.iter().any(|g| g == name);
    let overlay = (layer_shell() || beside_wayland(x11_overlays)) as u8;
    let blur = (has("ext_background_effect_manager_v1") || has("org_kde_kwin_blur_manager")) as u8;
    Able { tray: UNKNOWN, overlay, position: overlay, blur }
}
#[cfg(target_os = "macos")]
pub fn able(_: bool) -> Able {
    Able { tray: YES, overlay: YES, position: YES, blur: YES }
}
/// The blur of Windows 11 is known once a window has asked for it.
#[cfg(windows)]
pub fn able(_: bool) -> Able {
    Able { tray: YES, overlay: YES, position: YES, blur: UNKNOWN }
}

/// The picker for emoji and symbols, whose choice comes as typed text. Ctrl+Cmd+Space opens it
/// through an item of the Edit menu, and an app without a Dock icon has no such menu.
#[cfg(target_os = "macos")]
pub fn open_symbols() -> bool {
    use rune_objc::{AnyObject, app_kit::NSApplication, msg_send};
    // SAFETY: commands are carried out on the main thread; the selector is AppKit's, takes the
    // sender, which may be nil, and gives nothing.
    unsafe {
        let app = NSApplication::shared_application();
        let (): () = msg_send![&*app, orderFrontCharacterPalette: std::ptr::null_mut::<AnyObject>()];
    }
    true
}
#[cfg(not(target_os = "macos"))]
pub fn open_symbols() -> bool {
    false
}

/// Which of `all` the pointer is on. Wayland tells a program only about its own windows: `None`,
/// and Rune takes the display it saw the pointer on last.
pub fn pointer_area(all: &[Area]) -> Option<usize> {
    #[cfg(target_os = "macos")]
    {
        let id = rune_host::platform::macos::geometry::pointer_display()?;
        let is =
            |a: &Area| a.id.as_ref().and_then(|d| d.native_id()).is_some_and(|n| n == rune::NativeDisplayId::MacOS(id));
        all.iter().position(is)
    }
    #[cfg(not(target_os = "macos"))]
    {
        #[cfg(windows)]
        let at = rune_host::platform::win32::pointer_position();
        #[cfg(target_os = "linux")]
        let at = if on_wayland() { None } else { rune_host::platform::x11::overlay::pointer_position() };
        let (x, y) = at?;
        crate::place::whereabouts(all, x as f32, y as f32, (0.0, 0.0)).map(|w| w.0)
    }
}

/// The names a Wayland compositor announces, asked on a connection of its own: Rune's is not
/// reachable, and an overlay learns it only when it is first shown.
#[cfg(target_os = "linux")]
mod wayland {
    use std::io::{Read, Write};
    use std::os::unix::net::UnixStream;
    use std::path::PathBuf;
    use std::sync::OnceLock;
    use std::time::Duration;

    pub fn globals() -> Option<&'static Vec<String>> {
        static ASKED: OnceLock<Option<Vec<String>>> = OnceLock::new();
        ASKED.get_or_init(ask).as_ref()
    }

    fn ask() -> Option<Vec<String>> {
        let name = PathBuf::from(std::env::var_os("WAYLAND_DISPLAY")?);
        let path =
            if name.is_absolute() { name } else { PathBuf::from(std::env::var_os("XDG_RUNTIME_DIR")?).join(name) };
        let mut s = UnixStream::connect(path).ok()?;
        s.set_read_timeout(Some(Duration::from_secs(1))).ok()?;
        // wl_display.get_registry as object 2, then wl_display.sync as object 3.
        let ask: [u32; 6] = [1, 12 << 16 | 1, 2, 1, 12 << 16, 3];
        s.write_all(&ask.map(u32::to_ne_bytes).concat()).ok()?;
        read(&mut s)
    }

    /// Messages are `u32 object, u16 opcode, u16 length`, then the arguments. The answer to the
    /// sync comes after the last name.
    fn read(s: &mut impl Read) -> Option<Vec<String>> {
        let mut names = Vec::new();
        loop {
            let mut head = [0; 8];
            s.read_exact(&mut head).ok()?;
            let word = |b: &[u8], i: usize| Some(u32::from_ne_bytes(b.get(i..i + 4)?.try_into().ok()?));
            let (object, what) = (word(&head, 0)?, word(&head, 4)?);
            let mut body = vec![0; ((what >> 16) as usize).checked_sub(8)?];
            s.read_exact(&mut body).ok()?;
            match (object, what & 0xffff) {
                // wl_registry.global: u32 name, string interface, u32 version
                (2, 0) => {
                    let len = word(&body, 4)? as usize;
                    let text = body.get(8..8 + len.checked_sub(1)?)?;
                    names.push(String::from_utf8_lossy(text).into_owned());
                }
                (3, 0) => return Some(names),
                _ => {}
            }
        }
    }

    #[cfg(test)]
    mod tests {
        fn message(object: u32, opcode: u32, body: &[u8]) -> Vec<u8> {
            let mut m = object.to_ne_bytes().to_vec();
            m.extend(((8 + body.len() as u32) << 16 | opcode).to_ne_bytes());
            m.extend(body);
            m
        }

        #[test]
        fn reads_the_names_up_to_the_answer_of_the_sync() {
            let mut body = [7u32.to_ne_bytes(), 7u32.to_ne_bytes()].concat();
            body.extend(b"wl_shm\0\0");
            body.extend(1u32.to_ne_bytes());
            let mut b = message(2, 0, &body);
            b.extend(message(1, 1, &[0; 4]));
            b.extend(message(3, 0, &[0; 4]));
            assert_eq!(super::read(&mut &b[..]), Some(vec!["wl_shm".to_string()]));
            assert_eq!(super::read(&mut &b[..20]), None);
        }
    }
}

/// Whether overlays are drawn by the processor from the start. Without a graphics card (a virtual machine, some remote
/// sessions) Direct3D 12 draws with WARP: slowly, and on Windows Server 2022 its device was gone before the first
/// picture. Rune then paints them itself and shows them as layered windows, which every Windows can. An ordinary window
/// it paints itself there anyway. Whoever names an adapter gets that one.
#[cfg(windows)]
pub fn no_graphics_card() -> bool {
    std::env::var_os("WGPU_ADAPTER_NAME").is_none() && rune::gpu::pick::dxgi_has_hardware_adapter() != Some(true)
}
/// Rune has no such overlays elsewhere.
#[cfg(not(windows))]
pub fn no_graphics_card() -> bool {
    false
}
