//! Lenient parsing of the projected core config JSON (package P1 implements the key-by-key recovery of
//! section 5.5; this stub falls back to the defaults).
use crate::core::config::Config;

pub fn parse_config(_json: &str) -> Config {
    Config::default()
}
