#!/bin/bash
# Checks everything here that is not Blood or Rust: shell scripts, workflows, PowerShell, the installer for
# Linux and the publishing rules.
#
#   tools/ci/scripts.sh
#
# Needs shellcheck. actionlint and pwsh are used when they are there; CI=true makes them required.
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1
bad=0
step() { echo "== $1"; shift; if "$@"; then echo "   ok"; else echo "   FAILED"; bad=1; fi; }
have() { if command -v "$1" >/dev/null; then return 0; fi; if [ "${CI:-}" = true ]; then echo "$1 is missing" >&2; bad=1; else echo "== $1 NOT RUN: not installed"; fi; return 1; }

versions() ( # numbers that stand in more than one file
  . tools/native/config.sh; wrong=0
  same() { if [ -e "$1" ] && ! grep -qF -- "$2" "$1"; then echo "$1 does not say $2, as tools/native/config.sh does"; wrong=1; fi; }
  same app/workspace.blood "toolchain: \"$BLOOD_VERSION\""
  same tools/ci/install_blood.ps1 "\$version = \"$BLOOD_VERSION\""
  same bridge/rust-toolchain.toml "channel = \"$RUST_VERSION\""
  same assets/macos/Info.plist "<string>$MACOSX_DEPLOYMENT_TARGET</string>"
  same THIRD_PARTY_NOTICES.md "## libsodium $SODIUM_VERSION"; same THIRD_PARTY_NOTICES.md "## curl $CURL_VERSION"
  # The crates from outside that Rune's library holds on any of our systems, as `cargo tree -e normal` lists them
  for crate in bytemuck libc raw-window-handle; do
    same THIRD_PARTY_NOTICES.md "## $crate $(grep -A1 -x "name = \"$crate\"" bridge/Cargo.lock | sed -n 's/^version = "\(.*\)"/\1/p')"
  done
  exit "$wrong"
)

portable() { # what works on Linux and means something else, or nothing, to the grep and sed of macOS
  if grep -nE '^[^#]*[\\][|]' tools/{ci,dev,loopback,macos,native}/*.sh; then echo "alternatives need grep -E or sed -E, where the bar has no backslash; a bar itself is [|]"; return 1; fi
}

mapfile -t scripts < <(git ls-files -co --exclude-standard 'tools/*.sh' 'tools/*/cc/clang' 'tools/*/fake/gh')
# Left out: functions called by a trap, and single quotes and names that are meant
step "shellcheck, ${#scripts[@]} files" shellcheck -x -e SC2317,SC2016,SC1003,SC2153 "${scripts[@]}"
step "patterns for macOS" portable
if have actionlint; then step actionlint actionlint -config-file tools/ci/actionlint.yaml .github/workflows/*.yml; fi
# shellcheck disable=SC2016 # this is PowerShell
parse='$bad = 0
foreach ($f in $args) { $e = $null; [void][Management.Automation.Language.Parser]::ParseFile((Resolve-Path $f), [ref]$null, [ref]$e); foreach ($x in $e) { "${f}: $x"; $bad = 1 } }
exit $bad'
if have pwsh; then
  mapfile -t ps < <(git ls-files -co --exclude-standard 'tools/*.ps1')
  tmp=$(mktemp -d); echo "$parse" > "$tmp/parse.ps1"
  step "PowerShell, ${#ps[@]} files" pwsh -NoProfile -File "$tmp/parse.ps1" "${ps[@]}"; rm -rf "$tmp"
fi
step "versions" versions
step "install.sh with stand-ins for the system's tools" tools/linux/test_install.sh
step "publish.sh with a stand-in for gh" tools/release/test_publish.sh
exit $bad
