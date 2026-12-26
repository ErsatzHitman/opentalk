//! Text via Core Text.

use super::{Font, Mask};

pub fn icon_face() -> Option<&'static str> {
    None
}

pub fn rasterize_icon(_face: &str, _glyph: char, _px: i32) -> Option<Mask> {
    None
}

pub fn advance(_text: &str, _font: Font) -> Option<f32> {
    None
}

pub fn prefixes(text: &str, _font: Font) -> Vec<f32> {
    vec![0.0; text.chars().count()]
}

pub fn line_height(_font: Font) -> Option<f32> {
    None
}

pub fn rasterize(_text: &str, _font: Font) -> Option<Mask> {
    None
}
