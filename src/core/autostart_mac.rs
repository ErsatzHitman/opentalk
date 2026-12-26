//! Launch at login via a LaunchAgent, `~/Library/LaunchAgents/<label>.plist` = `<exe> --hidden`, the
//! counterpart of the Run key (`SMAppService.mainApp` cannot pass an argument and is unreliable for
//! apps without an Apple certificate). The file is never loaded or unloaded by us: launchd picks it
//! up at the next login, and unloading would end a daemon that launchd itself started.
//! `is_enabled` also honours the switch under System Settings > General > Login Items, which only
//! the user can turn on again.
use std::io;
use std::path::{Path, PathBuf};

use objc2_foundation::{NSString, NSURL};
use objc2_service_management::{SMAppService, SMAppServiceStatus};

use super::mac::BUNDLE_ID;

/// The agent file of the app itself; tests use another label in the same folder.
fn agent_file(label: &str) -> PathBuf {
    std::env::home_dir().unwrap_or_else(|| ".".into()).join("Library/LaunchAgents").join(format!("{label}.plist"))
}

fn label() -> String {
    format!("{BUNDLE_ID}.login")
}

/// True if the agent exists and the user has not switched it off in System Settings.
pub fn is_enabled() -> bool {
    let file = agent_file(&label());
    file.exists() && !disabled_by_user(&file)
}

/// Create or remove the agent.
pub fn set_enabled(enabled: bool) -> io::Result<()> {
    let label = label();
    let file = agent_file(&label);
    if !enabled {
        return remove(&file);
    }
    let exe = own_exe()?;
    if is_temporary(&exe) {
        return Err(io::Error::other("move OpenTalk to the Applications folder first"));
    }
    write(&file, &agent_plist(&label, &exe.to_string_lossy()))?;
    if disabled_by_user(&file) {
        // macOS keeps the user's own switch above ours: all we can do is show it.
        // SAFETY: opens System Settings; no preconditions (macOS 13).
        unsafe { SMAppService::openSystemSettingsLoginItems() };
        return Err(io::Error::other("OpenTalk is switched off under Login Items in System Settings; turn it on there"));
    }
    Ok(())
}

/// Re-point an existing agent at the current executable (after the user moved the app). Never
/// creates it, and the user's switch in System Settings sticks. Returns true if it was rewritten.
/// Call once at daemon start-up.
pub fn sync() -> io::Result<bool> {
    let label = label();
    sync_file(&agent_file(&label), &label, &own_exe()?)
}

fn sync_file(file: &Path, label: &str, exe: &Path) -> io::Result<bool> {
    let current = match std::fs::read_to_string(file) {
        Ok(s) => s,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(false),
        Err(e) => return Err(e),
    };
    let want = agent_plist(label, &exe.to_string_lossy());
    // A copy that is only passing through (opened from the disk image) must not claim the login item.
    if current == want || is_temporary(exe) {
        return Ok(false);
    }
    write(file, &want)?;
    Ok(true)
}

/// The executable's real path, also when it was started through a link.
fn own_exe() -> io::Result<PathBuf> {
    let exe = std::env::current_exe()?;
    Ok(exe.canonicalize().unwrap_or(exe))
}

/// Whether the app runs from a place that is gone at the next login: a disk image, or the random
/// read-only mount macOS runs a freshly downloaded app from. Both are read-only volumes.
fn is_temporary(exe: &Path) -> bool {
    use std::os::unix::ffi::OsStrExt;
    let Ok(path) = std::ffi::CString::new(exe.as_os_str().as_bytes()) else { return false };
    // SAFETY: `path` is NUL-terminated and a zeroed `statfs` is a valid buffer for the call.
    let flags = unsafe {
        let mut st: libc::statfs = std::mem::zeroed();
        if libc::statfs(path.as_ptr(), &mut st) == 0 { st.f_flags } else { 0 }
    };
    flags & libc::MNT_RDONLY as u32 != 0
}

fn disabled_by_user(file: &Path) -> bool {
    let url = NSURL::fileURLWithPath(&NSString::from_str(&file.to_string_lossy()));
    // SAFETY: a class method on a valid file URL (macOS 13).
    unsafe { SMAppService::statusForLegacyURL(&url) == SMAppServiceStatus::RequiresApproval }
}

/// The agent: start `exe` once at login into the desktop session, straight into the menu bar. No
/// `KeepAlive`, so Quit stays quit.
fn agent_plist(label: &str, exe: &str) -> String {
    let exe = exe.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;");
    format!(
        r#"<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>Label</key>
	<string>{label}</string>
	<key>ProgramArguments</key>
	<array>
		<string>{exe}</string>
		<string>--hidden</string>
	</array>
	<key>RunAtLoad</key>
	<true/>
	<key>ProcessType</key>
	<string>Interactive</string>
	<key>LimitLoadToSessionType</key>
	<string>Aqua</string>
	<key>AssociatedBundleIdentifiers</key>
	<string>{BUNDLE_ID}</string>
</dict>
</plist>
"#
    )
}

/// Write the agent file (temp + rename, so launchd never sees half of it).
fn write(file: &Path, plist: &str) -> io::Result<()> {
    if let Some(dir) = file.parent() {
        std::fs::create_dir_all(dir)?;
    }
    // Not `.plist`, or launchd would load a leftover.
    let tmp = file.with_extension(format!("{}.tmp", std::process::id()));
    std::fs::write(&tmp, plist)?;
    drop_quarantine(&tmp);
    std::fs::rename(&tmp, file).inspect_err(|_| {
        let _ = std::fs::remove_file(&tmp);
    })
}

/// macOS 27 ignores agents that carry the "downloaded from the internet" mark, which files written
/// by a freshly downloaded app can inherit.
fn drop_quarantine(file: &Path) {
    use std::os::unix::ffi::OsStrExt;
    if let Ok(path) = std::ffi::CString::new(file.as_os_str().as_bytes()) {
        // SAFETY: two NUL-terminated strings; a missing attribute just makes the call fail.
        unsafe { libc::removexattr(path.as_ptr(), c"com.apple.quarantine".as_ptr(), 0) };
    }
}

/// Delete the agent file; a missing one counts as success.
fn remove(file: &Path) -> io::Result<()> {
    match std::fs::remove_file(file) {
        Err(e) if e.kind() != io::ErrorKind::NotFound => Err(e),
        _ => Ok(()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_agent_starts_the_app_hidden_at_login() {
        let p = agent_plist("com.example.login", "/Applications/Tom & <Jerry>.app/Contents/MacOS/OpenTalk");
        assert!(p.contains("<string>/Applications/Tom &amp; &lt;Jerry&gt;.app/Contents/MacOS/OpenTalk</string>\n\t\t<string>--hidden</string>"), "{p}");
        assert!(p.contains("<key>Label</key>\n\t<string>com.example.login</string>"));
        assert!(p.contains("<key>RunAtLoad</key>\n\t<true/>"));
        assert!(!p.contains("KeepAlive"), "Quit must stay quit");
        assert_eq!(p.matches("<key>").count(), 6);
    }

    #[test]
    fn a_normal_folder_is_no_temporary_place() {
        assert!(!is_temporary(&own_exe().unwrap()));
        // The system volume is mounted read-only, as a disk image is.
        assert!(is_temporary(Path::new("/System/Library/CoreServices/SystemVersion.plist")));
        assert!(!is_temporary(Path::new("/no/such/file")));
    }

    #[test]
    fn enable_move_and_disable_cycle() {
        let dir = std::env::temp_dir().join(format!("opentalk-agent-{}", std::process::id()));
        let file = dir.join("LaunchAgents/com.example.login.plist");
        let (old, new) = (Path::new("/Applications/OpenTalk.app/Contents/MacOS/OpenTalk"), Path::new("/Users/x/OpenTalk.app/Contents/MacOS/OpenTalk"));
        assert!(!sync_file(&file, "l", old).unwrap(), "sync never creates the agent");
        assert!(!file.exists());
        write(&file, &agent_plist("l", &old.to_string_lossy())).unwrap();
        assert!(!sync_file(&file, "l", old).unwrap(), "already current");
        assert!(sync_file(&file, "l", new).unwrap(), "a moved app is re-pointed");
        assert_eq!(std::fs::read_to_string(&file).unwrap(), agent_plist("l", &new.to_string_lossy()));
        assert_eq!(std::fs::read_dir(file.parent().unwrap()).unwrap().count(), 1, "no temp file left");
        remove(&file).unwrap();
        remove(&file).unwrap();
        assert!(!file.exists());
        std::fs::remove_dir_all(&dir).unwrap();
    }

    /// Exercises the real agent (what the switch in Settings uses) and restores the prior state.
    #[test]
    #[ignore = "desktop: writes the real LaunchAgent (restored afterwards)"]
    fn desktop_real_agent_round_trip_restores_state() {
        let file = agent_file(&label());
        let prior = std::fs::read(&file).ok();
        let result = std::panic::catch_unwind(|| {
            set_enabled(true).unwrap();
            assert!(is_enabled());
            let lint = std::process::Command::new("/usr/bin/plutil").arg("-lint").arg(&file).output().unwrap();
            assert!(lint.status.success(), "{}", String::from_utf8_lossy(&lint.stdout));
            let exe = own_exe().unwrap();
            assert!(std::fs::read_to_string(&file).unwrap().contains(&*exe.to_string_lossy()));
            assert!(!sync().unwrap(), "already current");
            set_enabled(false).unwrap();
            assert!(!is_enabled());
            assert!(!sync().unwrap(), "sync never brings a disabled entry back");
        });
        match prior {
            Some(bytes) => std::fs::write(&file, bytes).unwrap(),
            None => remove(&file).unwrap(),
        }
        if let Err(p) = result {
            std::panic::resume_unwind(p);
        }
    }
}
