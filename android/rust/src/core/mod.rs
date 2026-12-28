//! The `core` files in `rust/shared/core`. The `#[path]` is relative to this file:
//! `../../` from `rust/src/core/` is `rust/`.
#[path = "../../shared/core/config.rs"]
pub mod config;
#[path = "../../shared/core/cleanup/mod.rs"]
pub mod cleanup;
#[path = "../../shared/core/dictionary/mod.rs"]
pub mod dictionary;
// Only deps: core::config and stt::registry.
#[path = "../../shared/core/dictview.rs"]
pub mod dictview;
#[path = "../../shared/core/rewrite.rs"]
pub mod rewrite;
/// Shim for the desktop `core/paths.rs`: only what `config.rs` calls.
pub mod paths;
