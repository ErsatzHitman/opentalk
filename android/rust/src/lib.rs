//! OpenTalk for Android: the desktop text core, reused verbatim through `#[path]` includes, behind a
//! JSON-in / JSON-out JNI facade (`jni_glue`, android only). The network never lives here.
#[macro_use]
mod macros; // textual order: macros first

pub mod bridge;
pub mod core;
pub mod llm;
pub mod stt;

#[cfg(target_os = "android")]
mod jni_glue;
