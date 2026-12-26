//! Icon and name of an app for the bubble and the history rows (macOS): what the Finder shows for the
//! bundle, rendered at the size asked for. Works from the path alone, so an app that is not running
//! any more keeps its icon in the history. Callers resolve icons on a helper thread and the result
//! stays in the same small cache as on Windows.
use std::path::Path;
use std::sync::{Mutex, MutexGuard};

use objc2::rc::autoreleasepool;
use objc2_app_kit::NSWorkspace;
use objc2_core_foundation::{CGPoint, CGRect, CGSize};
use objc2_core_graphics::{
    CGBitmapContextCreate, CGColorSpace, CGContext, CGImageAlphaInfo, CGInterpolationQuality, kCGColorSpaceSRGB,
};
use objc2_foundation::{NSFileManager, NSString};

use super::paste::{self, Target};

#[path = "appicon/cache.rs"]
mod cache;

#[derive(Clone, Debug, PartialEq)]
pub struct AppIcon {
    /// The name the Finder shows ("System Settings"), without ".app".
    pub name: String,
    pub exe_name: String,
    /// Straight (non-premultiplied) sRGB RGBA, `size` x `size`.
    pub rgba: Vec<u8>,
    pub size: u32,
}

/// Icon size the active-app bubble asks for (the pill downsamples it to its scale).
pub const BUBBLE_ICON_PX: u32 = 64;
/// The apps the user just worked in, not every app ever seen (16 KB each at the bubble's size).
const MAX_ICONS: usize = 16;
const MAX_ICON_BYTES: usize = 1 << 20;
/// Largest icon we ever produce (a bigger request is clamped).
const MAX_PX: u32 = 256;

type Cache = cache::Lru<(String, u32), AppIcon>;

fn lock_cache() -> MutexGuard<'static, Cache> {
    static CACHE: Mutex<Cache> = Mutex::new(cache::Lru::new(MAX_ICONS, MAX_ICON_BYTES));
    // The cache survives a panic elsewhere while it was held (it only ever holds whole entries).
    CACHE.lock().unwrap_or_else(|e| e.into_inner())
}

fn key_of(path: &str, px: u32) -> (String, u32) {
    (path.to_ascii_lowercase(), px.clamp(16, MAX_PX))
}

/// The icon if it is already resolved: no I/O, a lookup under a lock. This is what the hotkey press
/// uses so the bubble appears with the pill; a miss falls back to [`load`] on a helper thread.
pub fn cached(target: &Target, px: u32) -> Option<AppIcon> {
    if target.exe_path.is_empty() {
        return None;
    }
    lock_cache().get(&key_of(&target.exe_path, px)).cloned()
}

/// Resolve and remember the icon ahead of time (the foreground tracker's worker).
pub fn prefetch(target: &Target, px: u32) -> bool {
    lock_cache().contains(&key_of(&target.exe_path, px)) || load(target, px).is_some()
}

/// Icon for the target's app at `px` pixels (cached).
pub fn load(target: &Target, px: u32) -> Option<AppIcon> {
    load_path(&target.exe_path, px)
}

/// Icon of the bundle (or any file) at `path`, cached. `None` when it does not exist.
pub fn load_path(path: &str, px: u32) -> Option<AppIcon> {
    let key = key_of(path, px);
    if let Some(hit) = lock_cache().get(&key) {
        return Some(hit.clone());
    }
    // macOS would answer with a generic icon
    if !Path::new(path).exists() {
        return None;
    }
    let exe_name = paste::file_name(path).to_owned();
    let icon = autoreleasepool(|_| Some(AppIcon { name: display_name(path), exe_name, rgba: render(path, key.1)?, size: key.1 }))?;
    lock_cache().insert(key, icon.clone(), icon.rgba.len() + icon.name.len() + icon.exe_name.len());
    Some(icon)
}

/// The history rows' variant: on macOS every icon is cheap to load.
pub fn load_cheap(path: &str, px: u32) -> Option<AppIcon> {
    load_path(path, px)
}

/// The localized name of the file at `path`; the ".app" is only there when the user has the Finder
/// show all extensions.
fn display_name(path: &str) -> String {
    let name = NSFileManager::defaultManager().displayNameAtPath(&NSString::from_str(path)).to_string();
    name.strip_suffix(".app").unwrap_or(&name).to_owned()
}

/// The icon of the file at `path` as `px` x `px` straight RGBA. `iconForFile` is documented for any
/// thread.
fn render(path: &str, px: u32) -> Option<Vec<u8>> {
    let icon = NSWorkspace::sharedWorkspace().iconForFile(&NSString::from_str(path));
    let whole = CGRect::new(CGPoint::new(0.0, 0.0), CGSize::new(px as f64, px as f64));
    let mut proposed = whole;
    // SAFETY: a valid rect and no hints. Picks the representation that suits `px` pixels.
    let image = unsafe { icon.CGImageForProposedRect_context_hints(&mut proposed, None, None) }?;
    let n = px as usize;
    let mut rgba = vec![0u8; n * n * 4];
    // SAFETY: an immutable constant of the framework.
    let srgb = CGColorSpace::with_name(Some(unsafe { kCGColorSpaceSRGB }))?;
    // SAFETY: `rgba` has n rows of n * 4 bytes and outlives the context.
    let ctx = unsafe { CGBitmapContextCreate(rgba.as_mut_ptr().cast(), n, n, 8, n * 4, Some(&srgb), CGImageAlphaInfo::PremultipliedLast.0) }?;
    CGContext::set_interpolation_quality(Some(&ctx), CGInterpolationQuality::High);
    CGContext::draw_image(Some(&ctx), whole, Some(&image));
    drop(ctx);
    unpremultiply(&mut rgba);
    Some(rgba)
}

fn unpremultiply(rgba: &mut [u8]) {
    for p in rgba.chunks_exact_mut(4) {
        let a = p[3] as u32;
        if a != 0 && a != 255 {
            for c in &mut p[..3] {
                *c = ((*c as u32 * 255 + a / 2) / a).min(255) as u8;
            }
        }
    }
}

/// Where apps live, for [`find_exe`].
const APP_FOLDERS: &[&str] = &[
    "/Applications",
    "/Applications/Utilities",
    "/System/Applications",
    "/System/Applications/Utilities",
    "/System/Library/CoreServices",
];

/// Full path of an app known only by its bundle's file name (a history entry without a path): a
/// running copy of it, else the usual folders.
pub fn find_exe(exe_name: &str) -> Option<String> {
    let name = exe_name.trim();
    if name.is_empty() || name.contains('/') {
        return None;
    }
    let running = autoreleasepool(|_| {
        let apps = NSWorkspace::sharedWorkspace().runningApplications();
        apps.iter().filter_map(|a| paste::describe(&a)).map(|t| t.exe_path).find(|p| paste::file_name(p).eq_ignore_ascii_case(name))
    });
    running.or_else(|| {
        let home = std::env::var_os("HOME").map(|h| Path::new(&h).join("Applications"));
        let folders = APP_FOLDERS.iter().map(|f| Path::new(f).to_path_buf()).chain(home);
        folders.map(|f| f.join(name)).find(|p| p.exists()).map(|p| p.to_string_lossy().into_owned())
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const TEXT_EDIT: &str = "/System/Applications/TextEdit.app";

    fn target(path: &str) -> Target {
        Target { exe_path: path.into(), ..Default::default() }
    }

    #[test]
    fn an_app_has_its_icon_and_name() {
        let icon = load_path(TEXT_EDIT, 64).expect("TextEdit's icon");
        assert_eq!((icon.size, icon.rgba.len()), (64, 64 * 64 * 4));
        assert_eq!((icon.name.as_str(), icon.exe_name.as_str()), ("TextEdit", "TextEdit.app"));
        assert!(icon.rgba.chunks_exact(4).any(|p| p[3] > 200), "has opaque pixels");
        assert_eq!(icon.rgba[3], 0, "the corner is transparent");
        // the Calculator's orange keys: red and blue are not swapped
        let icon = load_path("/System/Applications/Calculator.app", 64).expect("the Calculator's icon");
        assert!(icon.rgba.chunks_exact(4).any(|p| p[3] > 200 && p[0] > p[2].saturating_add(60)), "has orange");
    }

    #[test]
    fn icons_come_in_the_size_asked_for() {
        let a = load(&target(TEXT_EDIT), 40).expect("icon");
        assert_eq!((a.size, a.rgba.len()), (40, 40 * 40 * 4));
        assert_eq!(load(&target(TEXT_EDIT), 40), Some(a), "from the cache");
        assert_eq!(load(&target(TEXT_EDIT), 9999).unwrap().size, MAX_PX);
    }

    #[test]
    fn prefetch_makes_the_hotkey_lookup_a_hit() {
        let t = target("/System/Applications/Calculator.app");
        assert!(prefetch(&t, 48));
        assert_eq!(cached(&t, 48).map(|i| i.name).as_deref(), Some("Calculator"));
        assert!(cached(&target("/system/applications/CALCULATOR.app"), 48).is_some(), "paths ignore case");
        for path in ["", "/no/such/thing.app"] {
            assert!(!prefetch(&target(path), 48) && cached(&target(path), 48).is_none(), "{path}");
        }
    }

    #[test]
    fn apps_are_found_by_file_name() {
        assert_eq!(find_exe("textedit.app").map(|p| p.to_ascii_lowercase()), Some(TEXT_EDIT.to_ascii_lowercase()));
        assert_eq!(find_exe("Finder.app").as_deref(), Some("/System/Library/CoreServices/Finder.app"));
        for name in ["", "notepad.exe", "/System/Applications/TextEdit.app"] {
            assert_eq!(find_exe(name), None, "{name}");
        }
    }

    #[test]
    fn straight_alpha() {
        let mut px = vec![128, 0, 0, 128, 0, 0, 0, 0, 9, 8, 7, 255];
        unpremultiply(&mut px);
        assert_eq!(px, vec![255, 0, 0, 128, 0, 0, 0, 0, 9, 8, 7, 255]);
    }
}
