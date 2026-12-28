#!/usr/bin/env bash
# Host tests of the Android Rust crate (rust/shared + bridge + config contract).
# Single threaded: wall-clock tests in shared/core/cleanup/tests.rs can fail on a loaded machine.
set -euo pipefail
# Extra PATH entries (e.g. a mingw-w64 bin dir providing dlltool on a windows-gnu host) via OPENTALK_RUST_EXTRA_PATH.
export PATH="$HOME/.cargo/bin:${OPENTALK_RUST_EXTRA_PATH:+$OPENTALK_RUST_EXTRA_PATH:}$PATH"
cd "$(dirname "$0")/../rust"
cargo test --locked --lib --tests -- --test-threads=1 "$@"
