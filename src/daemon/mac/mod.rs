//! AppKit helpers shared by the macOS modules.

pub mod permissions;

/// The system-wide light/dark setting.
pub fn system_prefers_dark() -> bool {
    use objc2_foundation::{NSString, NSUserDefaults};
    NSUserDefaults::standardUserDefaults()
        .stringForKey(&NSString::from_str("AppleInterfaceStyle"))
        .is_some_and(|s| s.to_string().eq_ignore_ascii_case("dark"))
}
