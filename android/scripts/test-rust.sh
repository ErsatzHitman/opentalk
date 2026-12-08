#!/usr/bin/env bash
# Host tests of the Android Rust crate (desktop core files + bridge + config contract).
# Single threaded: desktop wall-clock tests in cleanup/tests.rs can fail on a loaded machine.
set -euo pipefail
# Extra PATH entries (e.g. a mingw-w64 bin dir providing dlltool on a windows-gnu host) via OPENTALK_RUST_EXTRA_PATH.
export PATH="$HOME/.cargo/bin:${OPENTALK_RUST_EXTRA_PATH:+$OPENTALK_RUST_EXTRA_PATH:}$PATH"
cd "$(dirname "$0")/../rust"
cargo test --lib --tests -- --test-threads=1 "$@"
