#!/bin/bash
# Installs the pinned actionlint for tools/ci/scripts.sh on Linux x64. In a GitHub job it is on PATH for the next steps.
#   tools/ci/install_actionlint.sh [BIN_DIR]      BIN_DIR defaults to ~/.local/bin
set -euo pipefail
cd "$(dirname "$0")/../.."
. tools/native/config.sh
version=1.7.12 sum=8aca8db96f1b94770f1b0d72b6dddcb1ebb8123cb3712530b08cc387b349a3d8
bin=${1:-$HOME/.local/bin}; mkdir -p "$bin"
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
fetch "https://github.com/rhysd/actionlint/releases/download/v$version/actionlint_${version}_linux_amd64.tar.gz" "$sum" "$tmp/a.tgz"
tar -xzf "$tmp/a.tgz" -C "$tmp" actionlint
install -m 755 "$tmp/actionlint" "$bin/actionlint"
[ -z "${GITHUB_PATH:-}" ] || echo "$bin" >> "$GITHUB_PATH"
"$bin/actionlint" --version
