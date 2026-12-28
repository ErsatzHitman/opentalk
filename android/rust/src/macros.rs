//! The logging macros of the desktop app in Rust (`core/logging.rs`) under the same names, because the files in
//! `shared/` call `crate::log_warn!` and friends. On Android they write to logcat (tag
//! `OpenTalkCore`); on the host they evaluate the format arguments and discard them. Dictated text and
//! keys are never passed to these macros by the bridge: config problems log key NAMES only.

#[cfg(target_os = "android")]
mod logcat {
    use std::ffi::{CString, c_char, c_int};

    #[link(name = "log")]
    unsafe extern "C" {
        fn __android_log_write(prio: c_int, tag: *const c_char, text: *const c_char) -> c_int;
    }

    pub fn write(prio: c_int, args: std::fmt::Arguments<'_>) {
        let text = args.to_string().replace('\0', " ");
        if let (Ok(tag), Ok(text)) = (CString::new("OpenTalkCore"), CString::new(text)) {
            // SAFETY: both pointers are valid NUL-terminated strings for the duration of the call.
            unsafe { __android_log_write(prio, tag.as_ptr(), text.as_ptr()) };
        }
    }
}

#[doc(hidden)]
#[cfg(target_os = "android")]
pub fn __log(prio: i32, args: std::fmt::Arguments<'_>) {
    logcat::write(prio, args);
}

#[doc(hidden)]
#[cfg(not(target_os = "android"))]
pub fn __log(_prio: i32, args: std::fmt::Arguments<'_>) {
    let _ = args;
}

#[doc(hidden)]
#[allow(dead_code)] // referenced only by macro expansions
pub const PRIO_DEBUG: i32 = 3;
#[doc(hidden)]
#[allow(dead_code)] // referenced only by macro expansions
pub const PRIO_INFO: i32 = 4;
#[doc(hidden)]
#[allow(dead_code)] // referenced only by macro expansions
pub const PRIO_WARN: i32 = 5;
#[doc(hidden)]
#[allow(dead_code)] // referenced only by macro expansions
pub const PRIO_ERROR: i32 = 6;

#[macro_export]
macro_rules! log_info { ($($t:tt)*) => { $crate::macros::__log($crate::macros::PRIO_INFO, format_args!($($t)*)) } }
#[macro_export]
macro_rules! log_warn { ($($t:tt)*) => { $crate::macros::__log($crate::macros::PRIO_WARN, format_args!($($t)*)) } }
#[macro_export]
macro_rules! log_err { ($($t:tt)*) => { $crate::macros::__log($crate::macros::PRIO_ERROR, format_args!($($t)*)) } }
#[macro_export]
macro_rules! log_debug { ($($t:tt)*) => { $crate::macros::__log($crate::macros::PRIO_DEBUG, format_args!($($t)*)) } }
