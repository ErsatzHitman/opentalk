#!/usr/bin/env bash
# Host tests of the Android Rust crate (desktop core files + bridge + config contract).
# Single threaded: desktop wall-clock tests in cleanup/tests.rs can fail on a loaded machine.
set -euo pipefail
export PATH="$HOME/.cargo/bin:/c/Users/aksha/tools/mingw64/bin:$PATH"
cd "$(dirname "$0")/../rust"
cargo test --lib --tests -- --test-threads=1 "$@"
