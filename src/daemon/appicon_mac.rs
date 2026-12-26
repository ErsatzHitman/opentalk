//! App name and icon (macOS).
use super::paste::Target;

#[derive(Clone, Debug, PartialEq)]
pub struct AppIcon {
    pub name: String,
    pub exe_name: String,
    pub rgba: Vec<u8>,
    pub size: u32,
}
pub const BUBBLE_ICON_PX: u32 = 64;
pub fn cached(_t: &Target, _px: u32) -> Option<AppIcon> { None }
pub fn prefetch(_t: &Target, _px: u32) -> bool { false }
pub fn load(_t: &Target, _px: u32) -> Option<AppIcon> { None }
pub fn load_path(_path: &str, _px: u32) -> Option<AppIcon> { None }
pub fn load_cheap(_path: &str, _px: u32) -> Option<AppIcon> { None }
pub fn find_exe(_name: &str) -> Option<String> { None }
