#!/bin/bash
# Installs the pinned Rust toolchain. For runners without rustup (the AlmaLinux container) also rustup itself.
#   tools/ci/install_rust.sh [extra target triples...]
set -euo pipefail
cd "$(dirname "$0")/../.."
. tools/native/config.sh
if ! command -v rustup >/dev/null; then
  case "$(uname -m)" in
    x86_64)  sum=4acc9acc76d5079515b46346a485974457b5a79893cfb01112423c89aeb5aa10 ;;
    aarch64) sum=9732d6c5e2a098d3521fca8145d826ae0aaa067ef2385ead08e6feac88fa5792 ;;
  esac
  tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
  fetch "https://static.rust-lang.org/rustup/archive/1.29.0/$(uname -m)-unknown-linux-gnu/rustup-init" "$sum" "$tmp/rustup-init"
  chmod +x "$tmp/rustup-init"
  "$tmp/rustup-init" -y --profile minimal --default-toolchain none --no-modify-path
  export PATH="${CARGO_HOME:-$HOME/.cargo}/bin:$PATH"
  [ -z "${GITHUB_PATH:-}" ] || echo "${CARGO_HOME:-$HOME/.cargo}/bin" >> "$GITHUB_PATH"
fi
rustup toolchain install "$RUST_VERSION" --profile minimal
rustup default "$RUST_VERSION"
for t in "$@"; do rustup target add --toolchain "$RUST_VERSION" "$t"; done
