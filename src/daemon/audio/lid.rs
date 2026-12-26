//! Whether a MacBook's lid is closed: the built-in microphone is then off in hardware, although
//! CoreAudio still lists it and records silence from it.
use objc2_core_foundation::{CFBoolean, CFRetained, CFString, CFType};
use std::ffi::{c_char, c_void};
use std::ptr::NonNull;

#[link(name = "IOKit", kind = "framework")]
unsafe extern "C" {
    fn IOServiceMatching(name: *const c_char) -> *mut c_void;
    fn IOServiceGetMatchingService(main_port: u32, matching: *mut c_void) -> u32;
    fn IORegistryEntryCreateCFProperty(entry: u32, key: *const CFString, allocator: *const c_void, options: u32) -> *mut CFType;
    fn IOObjectRelease(object: u32) -> i32;
}

/// False on a Mac without a lid.
pub fn closed() -> bool {
    // SAFETY: documented IOKit calls. GetMatchingService consumes the dictionary, the entry is
    // released once, and the property comes back retained (`from_raw` takes that reference).
    unsafe {
        let root = IOServiceGetMatchingService(0, IOServiceMatching(c"IOPMrootDomain".as_ptr()));
        if root == 0 {
            return false;
        }
        let key = CFString::from_static_str("AppleClamshellState");
        let state = NonNull::new(IORegistryEntryCreateCFProperty(root, &*key, std::ptr::null(), 0)).map(|p| CFRetained::from_raw(p));
        IOObjectRelease(root);
        state.is_some_and(|v| v.downcast_ref::<CFBoolean>().is_some_and(|b| b.as_bool()))
    }
}
