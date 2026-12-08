#!/usr/bin/env bash
# Developer convenience only: Gradle does NOT call this script (from PowerShell or an IDE `bash` can
# resolve to the WSL launcher); the BuildRustJni task runs `cargo ndk` directly.
# Usage: scripts/build-rust.sh [outDir] [abi ...]   (defaults: ../rust/jniLibs, arm64-v8a x86_64)
set -euo pipefail
export PATH="$HOME/.cargo/bin:/c/Users/aksha/tools/mingw64/bin:$PATH"
export ANDROID_HOME="${ANDROID_HOME:-/c/Users/aksha/scoop/apps/android-clt/current}"
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  ANDROID_NDK_HOME="$(ls -d "$ANDROID_HOME"/ndk/28.2.13676358 2>/dev/null | head -n1)"
  export ANDROID_NDK_HOME
fi
here="$(cd "$(dirname "$0")" && pwd)"
out="${1:-$here/../rust/jniLibs}"
shift || true
abis=("${@:-arm64-v8a x86_64}")
targets=()
for a in ${abis[@]}; do targets+=(-t "$a"); done
cd "$here/../rust"
cargo ndk "${targets[@]}" -o "$out" build --release
