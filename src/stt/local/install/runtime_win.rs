//! The Windows engine: two packages of the same sherpa-onnx release, with `onnxruntime.dll` under a
//! private name and Winsock redirected through the embedded loopback shim.
use super::super::pe;
use super::{Artifact, RUNTIME_VERSION};
use std::path::{Path, PathBuf};
use std::process::{Child, Command};

pub const OFFLINE_SERVER: &str = "sherpa-onnx-offline-websocket-server.exe";
pub const LOOPBACK_DLL: &str = "ot-net.dll";
const LOOPBACK_IMAGE: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/ot-net.dll"));

pub const ONLINE_SERVER: &str = "sherpa-onnx-online-websocket-server.exe";
/// onnxruntime.dll under a private name (see `pe`): never shadowed by System32's copy.
pub const ORT_PRIVATE_NAME: &str = "ot-onnxrt.dll";

static WHEEL: Artifact = Artifact {
    url: "https://files.pythonhosted.org/packages/38/b9/ad8cd468f0adb37f2701c5067d5b19b141bf815c6434a8749b02d688f3b9/sherpa_onnx_bin-1.13.8-py3-none-win_amd64.whl",
    sha256: "9549d3c1a9ec325fb7315006407ffde5bdeee99f3625c03d0b7967009e869a9a",
    members: &[
        ("sherpa_onnx_bin-1.13.8.data/data/Scripts/sherpa-onnx-offline-websocket-server.exe", OFFLINE_SERVER),
        ("sherpa_onnx_bin-1.13.8.data/data/Scripts/sherpa-onnx-online-websocket-server.exe", ONLINE_SERVER),
    ],
};

static ORT: Artifact = Artifact {
    url: "https://registry.npmjs.org/sherpa-onnx-win-x64/-/sherpa-onnx-win-x64-1.13.8.tgz",
    sha256: "fe522f02a5c113c2567a43982107ef41ae517f9a431931e90731e7e4d4341073",
    members: &[("package/onnxruntime.dll", ORT_PRIVATE_NAME)],
};

/// Approximate size of the runtime download (both packages), for the confirmation text.
pub const RUNTIME_DOWNLOAD_MB: u32 = 27;

/// The patched import tables already confine the servers when they start (see `patch_imports`).
pub const CONFINED_MARKER: Option<&str> = None;

/// Downloaded in this order.
pub static PACKAGES: [&Artifact; 2] = [&WHEEL, &ORT];

/// Everything a complete runtime folder holds.
pub const FILES: &[&str] = &[OFFLINE_SERVER, ONLINE_SERVER, ORT_PRIVATE_NAME, LOOPBACK_DLL];

/// Windows' own bsdtar (`OPENTALK_TAR` overrides it for tests).
pub fn tar_exe() -> PathBuf {
    if let Some(t) = std::env::var_os("OPENTALK_TAR").filter(|v| !v.is_empty()) {
        return PathBuf::from(t);
    }
    let sys = std::env::var_os("SystemRoot").map(PathBuf::from).unwrap_or_else(|| PathBuf::from(r"C:\Windows"));
    sys.join("System32").join("tar.exe")
}

/// The runtime's folder.
pub fn dir_name() -> String {
    format!("runtime-{RUNTIME_VERSION}")
}

/// Unpack without flashing a console window.
pub fn prepare_tar(cmd: &mut Command) {
    quiet(cmd);
}

fn quiet(cmd: &mut Command) {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    cmd.creation_flags(CREATE_NO_WINDOW);
}

/// Prepare a server's command line and environment.
pub fn prepare_server(cmd: &mut Command, _runtime: &Path) {
    quiet(cmd);
}

/// Patch the unpacked files and write the completion marker.
pub fn finish(staged: &Path) -> Result<(), String> {
    for exe in [OFFLINE_SERVER, ONLINE_SERVER] {
        patch_imports(&staged.join(exe))?;
    }
    std::fs::write(staged.join(LOOPBACK_DLL), LOOPBACK_IMAGE).map_err(|e| e.to_string())?;
    std::fs::write(staged.join("runtime.json"), runtime_marker())
        .map_err(|e| e.to_string())
}

/// Point an executable at the privately named onnxruntime (see `pe`).
fn patch_imports(exe: &Path) -> Result<(), String> {
    let mut img = std::fs::read(exe).map_err(|e| format!("cannot read {}: {e}", exe.display()))?;
    let n = pe::rename_import(&mut img, "onnxruntime.dll", ORT_PRIVATE_NAME).map_err(|e| format!("{}: {e}", exe.display()))?;
    if n == 0 {
        return Err(format!("{} does not import onnxruntime.dll", exe.display()));
    }
    let network = pe::rename_import(&mut img, "WS2_32.dll", LOOPBACK_DLL).map_err(|e| format!("{}: {e}", exe.display()))?;
    if network == 0 { return Err(format!("{} does not import WS2_32.dll", exe.display())); }
    std::fs::write(exe, img).map_err(|e| format!("cannot write {}: {e}", exe.display()))
}

fn runtime_marker() -> String {
    format!("{{\"version\":\"{RUNTIME_VERSION}\",\"onnxruntime\":\"{ORT_PRIVATE_NAME}\",\"loopback\":1}}")
}

pub fn ensure_isolation_in(dir: &Path) -> Result<(), String> {
    if ![OFFLINE_SERVER, ONLINE_SERVER, ORT_PRIVATE_NAME].iter().all(|f| dir.join(f).is_file()) {
        return Ok(());
    }
    let shim_tmp = dir.join("ot-net.dll.tmp");
    std::fs::write(&shim_tmp, LOOPBACK_IMAGE).map_err(|e| e.to_string())?;
    std::fs::rename(&shim_tmp, dir.join(LOOPBACK_DLL)).map_err(|e| e.to_string())?;
    for name in [OFFLINE_SERVER, ONLINE_SERVER] {
        let path = dir.join(name);
        let mut image = std::fs::read(&path).map_err(|e| e.to_string())?;
        let n = pe::rename_import(&mut image, "WS2_32.dll", LOOPBACK_DLL)?;
        if n == 0 && !pe::imports(&image)?.iter().any(|s| s.eq_ignore_ascii_case(LOOPBACK_DLL)) {
            return Err(format!("{name} has no supported Winsock import; refusing to start"));
        }
        let tmp = path.with_extension("exe.tmp");
        std::fs::write(&tmp, &image).map_err(|e| e.to_string())?;
        std::fs::rename(tmp, path).map_err(|e| e.to_string())?;
    }
    std::fs::write(dir.join("runtime.json"), runtime_marker()).map_err(|e| e.to_string())
}

/// A kill-on-close job object for the server process (created once, held for the app's life).
fn job() -> Option<windows::Win32::Foundation::HANDLE> {
    use std::sync::OnceLock;
    use windows::Win32::System::JobObjects::{
        CreateJobObjectW, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE, JOBOBJECT_EXTENDED_LIMIT_INFORMATION, JobObjectExtendedLimitInformation, SetInformationJobObject,
    };
    static JOB: OnceLock<Option<usize>> = OnceLock::new();
    JOB.get_or_init(|| unsafe {
        let h = CreateJobObjectW(None, None).ok()?;
        let mut info = JOBOBJECT_EXTENDED_LIMIT_INFORMATION::default();
        info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
        SetInformationJobObject(h, JobObjectExtendedLimitInformation, &info as *const _ as *const _, std::mem::size_of_val(&info) as u32).ok()?;
        Some(h.0 as usize)
    })
    .map(|h| windows::Win32::Foundation::HANDLE(h as *mut _))
}

/// End the server when this process ends, however it ends.
pub fn tie_to_parent(child: &Child) {
    use std::os::windows::io::AsRawHandle;
    if let Some(job) = job() {
        let process = windows::Win32::Foundation::HANDLE(child.as_raw_handle());
        let _ = unsafe { windows::Win32::System::JobObjects::AssignProcessToJobObject(job, process) };
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn socket_shim_confines_both_address_families_and_preserves_exports() {
        let dir = std::env::temp_dir().join(format!("opentalk-loopback-test-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join(LOOPBACK_DLL), LOOPBACK_IMAGE).unwrap();
        let test = dir.join("loopback-test.exe");
        std::fs::write(&test, include_bytes!(concat!(env!("OUT_DIR"), "/loopback-test.exe"))).unwrap();
        let out = std::process::Command::new(test).current_dir(&dir).output().unwrap();
        assert!(out.status.success(), "{} {}", String::from_utf8_lossy(&out.stdout), String::from_utf8_lossy(&out.stderr));
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn existing_runtime_is_upgraded_and_upgrade_is_repeatable() {
        let dir = std::env::temp_dir().join(format!("opentalk-isolation-upgrade-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        // The test PE imports Winsock, just as the old pinned servers do.
        let image = std::fs::read(std::env::current_exe().unwrap()).unwrap();
        assert!(pe::imports(&image).unwrap().iter().any(|s| s.eq_ignore_ascii_case("WS2_32.dll")));
        for name in [OFFLINE_SERVER, ONLINE_SERVER] { std::fs::write(dir.join(name), &image).unwrap(); }
        std::fs::write(dir.join(ORT_PRIVATE_NAME), []).unwrap();
        ensure_isolation_in(&dir).unwrap();
        ensure_isolation_in(&dir).unwrap();
        assert_eq!(std::fs::read(dir.join(LOOPBACK_DLL)).unwrap(), LOOPBACK_IMAGE);
        for name in [OFFLINE_SERVER, ONLINE_SERVER] {
            let imports = pe::imports(&std::fs::read(dir.join(name)).unwrap()).unwrap();
            assert!(imports.iter().any(|s| s == LOOPBACK_DLL));
            assert!(!imports.iter().any(|s| s.eq_ignore_ascii_case("WS2_32.dll")));
        }
        let _ = std::fs::remove_dir_all(dir);
    }
}
