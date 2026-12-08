//! Desktop `src/core` files reused verbatim. The `#[path]` is relative to this file:
//! `../../../../` from `android/rust/src/core/` is the repository root.
#[path = "../../../../src/core/config.rs"]
pub mod config;
#[path = "../../../../src/core/cleanup/mod.rs"]
pub mod cleanup;
#[path = "../../../../src/core/dictionary/mod.rs"]
pub mod dictionary;
// Only deps: core::config and stt::registry. No desktop edit needed.
#[path = "../../../../src/core/dictview.rs"]
pub mod dictview;
#[path = "../../../../src/core/rewrite.rs"]
pub mod rewrite;
/// Shim for `src/core/paths.rs`: only what `config.rs` calls.
pub mod paths;
