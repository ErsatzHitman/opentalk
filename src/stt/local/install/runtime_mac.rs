//! The macOS engine: two PyPI wheels of the same sherpa-onnx release for this Mac's CPU, used exactly
//! as published (Apple silicon ends a modified executable), and the embedded `ot-net.dylib` that dyld
//! loads into the servers to keep them on the loopback interface and end them with OpenTalk
//! (`tools/loopback/socket_macos.c`).
use super::{Artifact, RUNTIME_VERSION};
use objc2_foundation::{NSNumber, NSString, NSURL, NSURLIsExcludedFromBackupKey};
use std::ffi::CStr;
use std::path::{Path, PathBuf};
use std::process::{Child, Command};
use std::sync::LazyLock;

pub const OFFLINE_SERVER: &str = "sherpa-onnx-offline-websocket-server";
pub const ONLINE_SERVER: &str = "sherpa-onnx-online-websocket-server";
/// Keeps its own name: the servers look for it next to themselves first, and macOS has no copy of its
/// own that could shadow it.
const ORT_NAME: &str = "libonnxruntime.dylib";
const LOOPBACK_LIB: &str = "ot-net.dylib";
/// Universal, and empty when type-checked from another system (see `build.rs`): dyld then refuses to
/// start the servers.
const LOOPBACK_IMAGE: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/ot-net.dylib"));

/// The first stderr line of a server that `ot-net.dylib` confines.
pub const CONFINED_MARKER: Option<&str> = Some("ot-net: loopback only");

const SERVERS: &[(&str, &str)] = &[
    ("sherpa_onnx_bin-1.13.8.data/data/bin/sherpa-onnx-offline-websocket-server", OFFLINE_SERVER),
    ("sherpa_onnx_bin-1.13.8.data/data/bin/sherpa-onnx-online-websocket-server", ONLINE_SERVER),
];
const ORT: &[(&str, &str)] = &[("sherpa_onnx/lib/libonnxruntime.dylib", ORT_NAME)];

static ARM64: [Artifact; 2] = [
    Artifact {
        url: "https://files.pythonhosted.org/packages/58/24/b9a697117d31b3f6be9994fa17770da93304f18b1fe1012c66c201bc013a/sherpa_onnx_bin-1.13.8-py3-none-macosx_11_0_arm64.whl",
        sha256: "1de610e19b5ea675e918bcdadbea19300c624a4695a1617251f4372e62fa4831",
        members: SERVERS,
    },
    Artifact {
        url: "https://files.pythonhosted.org/packages/8c/2a/2a47b423fe009bbbcb6d7eed7bcba755d6f9ae923b5664c7208128c32d06/sherpa_onnx_core-1.13.8-py3-none-macosx_11_0_arm64.whl",
        sha256: "9312bbd46c93e31cecd3abda9cc8e71881d86cc3da3c35c7445ab04025b9fc3e",
        members: ORT,
    },
];
static X86_64: [Artifact; 2] = [
    Artifact {
        url: "https://files.pythonhosted.org/packages/96/2d/9cc1d292824b2750c84fa03c64491fa97aacbf29e9151ee79443da989c00/sherpa_onnx_bin-1.13.8-py3-none-macosx_10_15_x86_64.whl",
        sha256: "540e5343c3e68837cc5de300c81cdc21df38cecbec52279de2367aa804ac02df",
        members: SERVERS,
    },
    Artifact {
        url: "https://files.pythonhosted.org/packages/17/2d/98e309811cff9fec48ae48a051b4caab44046755f6bc58daab0c475f40cb/sherpa_onnx_core-1.13.8-py3-none-macosx_10_15_x86_64.whl",
        sha256: "917422880287baa0f0ae1bd10d9528fa78af8cc7c233d2a953a185a4fe8d83f2",
        members: ORT,
    },
];

/// Approximate size of the runtime download (both packages), for the confirmation text.
pub const RUNTIME_DOWNLOAD_MB: u32 = if cfg!(target_arch = "aarch64") { 22 } else { 25 };

/// Downloaded in this order.
pub static PACKAGES: LazyLock<&'static [Artifact; 2]> = LazyLock::new(|| if apple_silicon() { &ARM64 } else { &X86_64 });

/// Everything a complete runtime folder holds.
pub const FILES: &[&str] = &[OFFLINE_SERVER, ONLINE_SERVER, ORT_NAME, LOOPBACK_LIB];

/// The runtime's folder. The CPU is part of the name because Migration Assistant copies an Intel
/// Mac's folder to an Apple silicon one, where it would need Rosetta.
pub fn dir_name() -> String {
    format!("runtime-{RUNTIME_VERSION}-{}", if apple_silicon() { "arm64" } else { "x86_64" })
}

/// An integer sysctl, `None` when this Mac does not have it.
fn sysctl_i32(name: &CStr) -> Option<i32> {
    let mut v = 0i32;
    let mut len = size_of::<i32>();
    // SAFETY: `v` is `len` bytes and outlives the call; no new value is written.
    let r = unsafe { libc::sysctlbyname(name.as_ptr(), (&raw mut v).cast(), &mut len, std::ptr::null_mut(), 0) };
    (r == 0 && len == size_of::<i32>()).then_some(v)
}

/// The Mac's own CPU, also when this process is the Intel half of the app under Rosetta.
fn apple_silicon() -> bool {
    cfg!(target_arch = "aarch64") || sysctl_i32(c"sysctl.proc_translated") == Some(1)
}

/// The physical cores of the fastest kind (every core on an Intel Mac).
pub fn fast_cores() -> usize {
    sysctl_i32(c"hw.perflevel0.physicalcpu").or_else(|| sysctl_i32(c"hw.physicalcpu")).map_or(2, |n| n.max(1) as usize)
}

/// macOS' own bsdtar.
pub fn tar_exe() -> PathBuf {
    PathBuf::from("/usr/bin/tar")
}

/// Apps have no `LANG`, and in the C locale bsdtar fails on UTF-8 names inside an archive.
pub fn prepare_tar(cmd: &mut Command) {
    cmd.env("LC_ALL", "en_US.UTF-8");
}

/// Prepare a server's command line and environment. The server must be started directly: a shell or
/// any other system program in between drops the variable.
pub fn prepare_server(cmd: &mut Command, runtime: &Path) {
    cmd.env("DYLD_INSERT_LIBRARIES", runtime.join(LOOPBACK_LIB));
}

/// Add the loopback library to the unpacked files and write the completion marker.
pub fn finish(staged: &Path) -> Result<(), String> {
    write_loopback_lib(staged)?;
    std::fs::write(staged.join("runtime.json"), format!("{{\"version\":\"{RUNTIME_VERSION}\",\"loopback\":1}}")).map_err(|e| e.to_string())
}

/// Always a new file, renamed into place: macOS remembers a library's signature per file, and ends a
/// process that loads one overwritten in place.
fn write_loopback_lib(dir: &Path) -> Result<(), String> {
    let tmp = dir.join("ot-net.dylib.tmp");
    std::fs::write(&tmp, LOOPBACK_IMAGE).map_err(|e| e.to_string())?;
    std::fs::rename(&tmp, dir.join(LOOPBACK_LIB)).map_err(|e| e.to_string())
}

/// Give an installed runtime this build's loopback library, when it has another or none.
pub fn ensure_isolation_in(dir: &Path) -> Result<(), String> {
    if ![OFFLINE_SERVER, ONLINE_SERVER, ORT_NAME].iter().all(|f| dir.join(f).is_file()) {
        return Ok(());
    }
    if std::fs::read(dir.join(LOOPBACK_LIB)).is_ok_and(|b| b == LOOPBACK_IMAGE) {
        return Ok(());
    }
    write_loopback_lib(dir)
}

/// The loopback library ends the server when this process ends, however it ends.
pub fn tie_to_parent(_child: &Child) {}

/// Delete the runtimes next to `current`: other versions, and another CPU's after a migration.
pub fn remove_others(current: &Path) {
    let Some(entries) = current.parent().and_then(|p| std::fs::read_dir(p).ok()) else { return };
    for dir in entries.flatten().map(|e| e.path()) {
        let is_runtime = dir.file_name().is_some_and(|n| n.to_string_lossy().starts_with("runtime-"));
        if is_runtime && dir != current {
            match std::fs::remove_dir_all(&dir) {
                Ok(()) => crate::log_info!("removed the old local engine {}", dir.display()),
                Err(e) => crate::log_warn!("cannot remove the old local engine {}: {e}", dir.display()),
            }
        }
    }
}

/// Keep `dir` out of Time Machine: gigabytes that can be downloaded again.
pub fn exclude_from_backup(dir: &Path) -> Result<(), String> {
    objc2::rc::autoreleasepool(|_| {
        let url = NSURL::fileURLWithPath(&NSString::from_str(&dir.to_string_lossy()));
        // SAFETY: the key takes an NSNumber holding a bool.
        unsafe { url.setResourceValue_forKey_error(Some(&NSNumber::new_bool(true)), NSURLIsExcludedFromBackupKey) }
            .map_err(|e| e.localizedDescription().to_string())
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader};
    use std::net::TcpListener;
    use std::os::fd::AsRawFd;
    use std::process::Stdio;
    use std::time::{Duration, Instant};

    const ROLE: &str = "OT_SHIM_ROLE";

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("ot-runtime-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    /// This test binary again, running only `test` in `role`. Like the sherpa servers it is signed
    /// ad hoc without the hardened runtime, so dyld honours the variable.
    fn again(test: &str, role: &str) -> Command {
        let mut c = Command::new(std::env::current_exe().unwrap());
        c.arg(format!("{}::{test}", module_path!().split_once("::").unwrap().1));
        c.args(["--exact", "--nocapture", "--test-threads=1"]).env(ROLE, role).stdin(Stdio::null());
        c
    }

    fn alive(pid: i32) -> bool {
        // SAFETY: signal 0 only checks that the process exists.
        unsafe { libc::kill(pid, 0) == 0 }
    }

    /// An empty image means the app was cross-built without a macOS linker; one slice would leave the
    /// Intel or the arm64 servers without protection.
    #[test]
    fn the_loopback_library_is_built_for_both_cpus() {
        let be = |i: usize| u32::from_be_bytes(LOOPBACK_IMAGE[i..i + 4].try_into().unwrap());
        assert_eq!((be(0), be(4)), (0xcafe_babe, 2), "a universal binary with two slices");
        let mut cpus = [be(8), be(28)];
        cpus.sort();
        assert_eq!(cpus, [0x0100_0007, 0x0100_000c], "x86_64 and arm64");
    }

    #[test]
    fn listeners_are_confined_to_loopback() {
        const NAME: &str = "listeners_are_confined_to_loopback";
        if std::env::var(ROLE).is_ok() {
            for any in ["0.0.0.0:0", "[::]:0"] {
                let l = TcpListener::bind(any).unwrap();
                assert!(l.local_addr().unwrap().ip().is_loopback(), "{any} -> {:?}", l.local_addr());
            }
            // a foreign address is redirected, not refused; other socket kinds are refused
            assert!(TcpListener::bind("192.0.2.1:0").unwrap().local_addr().unwrap().ip().is_loopback());
            let path = std::env::temp_dir().join(format!("ot-shim-{}.sock", std::process::id()));
            assert_eq!(std::os::unix::net::UnixListener::bind(&path).unwrap_err().raw_os_error(), Some(libc::EAFNOSUPPORT));
            let l = TcpListener::bind("127.0.0.1:0").unwrap();
            // SAFETY: a null address is an error the call reports.
            assert_eq!(unsafe { libc::bind(l.as_raw_fd(), std::ptr::null(), 0) }, -1);
            assert_eq!(std::io::Error::last_os_error().raw_os_error(), Some(libc::EFAULT));
            return;
        }
        let dir = temp_dir("bind");
        write_loopback_lib(&dir).unwrap();
        let mut confined = again(NAME, "bind");
        prepare_server(&mut confined, &dir);
        let out = confined.output().unwrap();
        let (stdout, stderr) = (String::from_utf8_lossy(&out.stdout), String::from_utf8_lossy(&out.stderr));
        assert!(out.status.success() && stdout.contains("1 passed"), "{stdout}{stderr}");
        assert_eq!(stderr.lines().next(), CONFINED_MARKER, "{stderr}");
        // without the library the same child fails, so the checks above mean something
        assert!(!again(NAME, "bind").output().unwrap().status.success());
        let _ = std::fs::remove_dir_all(dir);
    }

    /// This process -> "middle" (stands for OpenTalk, killed) -> "leaf" (a confined server).
    #[test]
    fn a_server_ends_with_its_parent() {
        const NAME: &str = "a_server_ends_with_its_parent";
        match std::env::var(ROLE).as_deref() {
            Ok("leaf") => std::thread::sleep(Duration::from_secs(60)),
            Ok(dir) => {
                let mut leaf = again(NAME, "leaf");
                prepare_server(&mut leaf, Path::new(dir));
                let mut leaf = leaf.stdout(Stdio::null()).stderr(Stdio::piped()).spawn().unwrap();
                let mut line = String::new();
                BufReader::new(leaf.stderr.take().unwrap()).read_line(&mut line).unwrap();
                assert_eq!(Some(line.trim()), CONFINED_MARKER);
                println!("LEAF={}.", leaf.id());
                let _ = leaf.wait();
            }
            _ => {
                let dir = temp_dir("parent");
                write_loopback_lib(&dir).unwrap();
                let mut middle = again(NAME, dir.to_str().unwrap()).stdout(Stdio::piped()).spawn().unwrap();
                let mut lines = BufReader::new(middle.stdout.take().unwrap()).lines().map_while(Result::ok);
                let leaf: i32 = lines.find_map(|l| Some(l.split_once("LEAF=")?.1.split_once('.')?.0.parse().unwrap())).expect("the leaf started");
                assert!(alive(leaf));
                middle.kill().unwrap();
                middle.wait().unwrap();
                let t = Instant::now();
                while alive(leaf) && t.elapsed() < Duration::from_secs(10) {
                    std::thread::sleep(Duration::from_millis(20));
                }
                assert!(!alive(leaf), "the server outlived its parent");
                let _ = std::fs::remove_dir_all(dir);
            }
        }
    }

    #[test]
    fn an_installed_runtime_gets_this_builds_loopback_library() {
        use std::os::unix::fs::MetadataExt;
        let dir = temp_dir("upgrade");
        let lib = dir.join(LOOPBACK_LIB);
        ensure_isolation_in(&dir).unwrap();
        assert!(!lib.exists(), "nothing is added to an incomplete runtime");
        for f in [OFFLINE_SERVER, ONLINE_SERVER, ORT_NAME] {
            std::fs::write(dir.join(f), b"x").unwrap();
        }
        ensure_isolation_in(&dir).unwrap();
        assert!(std::fs::read(&lib).unwrap() == LOOPBACK_IMAGE);
        std::fs::write(&lib, b"an older build's library").unwrap();
        let old = std::fs::metadata(&lib).unwrap().ino();
        ensure_isolation_in(&dir).unwrap();
        assert!(std::fs::read(&lib).unwrap() == LOOPBACK_IMAGE);
        let new = std::fs::metadata(&lib).unwrap().ino();
        assert_ne!(old, new, "replaced by a new file, not overwritten");
        ensure_isolation_in(&dir).unwrap();
        assert_eq!(std::fs::metadata(&lib).unwrap().ino(), new, "a current one is left alone");
        finish(&dir).unwrap();
        let marker: serde_json::Value = serde_json::from_slice(&std::fs::read(dir.join("runtime.json")).unwrap()).unwrap();
        assert_eq!((&marker["version"], &marker["loopback"]), (&RUNTIME_VERSION.into(), &1.into()));
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn only_other_runtimes_are_removed() {
        let dir = temp_dir("others");
        for d in ["runtime-1.0.0-x86_64", "runtime-1.0.0-arm64", "models/m", "work"] {
            std::fs::create_dir_all(dir.join(d)).unwrap();
        }
        let current = dir.join(dir_name());
        std::fs::create_dir_all(&current).unwrap();
        remove_others(&current);
        let mut left: Vec<_> = std::fs::read_dir(&dir).unwrap().map(|e| e.unwrap().file_name().into_string().unwrap()).collect();
        left.sort();
        assert_eq!(left, ["models".to_string(), dir_name(), "work".to_string()]);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn packages_folder_and_cores_fit_this_mac() {
        let cpu = if apple_silicon() { "arm64" } else { "x86_64" };
        assert_eq!(dir_name(), format!("runtime-{RUNTIME_VERSION}-{cpu}"));
        for a in PACKAGES.iter() {
            assert!(a.url.ends_with(&format!("_{cpu}.whl")) && a.url.contains(&format!("-{RUNTIME_VERSION}-")), "{}", a.url);
        }
        // every file of a complete runtime comes from a package, except the embedded library
        let mut names: Vec<&str> = PACKAGES.iter().flat_map(|a| a.members.iter().map(|m| m.1)).collect();
        names.push(LOOPBACK_LIB);
        assert_eq!(names, FILES);
        assert!(sysctl_i32(c"hw.physicalcpu").is_some_and(|n| n >= 1));
        assert_eq!(sysctl_i32(c"hw.no_such_value"), None);
        assert!(fast_cores() >= 1);
    }

    #[test]
    fn the_local_folder_is_kept_out_of_backups() {
        let dir = temp_dir("backup");
        exclude_from_backup(&dir).unwrap();
        let url = NSURL::fileURLWithPath(&NSString::from_str(dir.to_str().unwrap()));
        let mut value = None;
        // SAFETY: `value` receives an object or stays `None`.
        unsafe { url.getResourceValue_forKey_error(&mut value, NSURLIsExcludedFromBackupKey) }.unwrap();
        assert!(value.unwrap().downcast::<NSNumber>().unwrap().as_bool());
        let _ = std::fs::remove_dir_all(&dir);
    }
}
