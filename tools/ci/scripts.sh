#!/bin/bash
# Checks everything here that is not Blood or Rust: shell scripts, workflows, PowerShell, and the publishing rules.
#
#   tools/ci/scripts.sh
#
# Needs shellcheck. actionlint and pwsh are used when they are there; CI=true makes them required.
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1
bad=0
step() { echo "== $1"; shift; if "$@"; then echo "   ok"; else echo "   FAILED"; bad=1; fi; }
have() { if command -v "$1" >/dev/null; then return 0; fi; if [ "${CI:-}" = true ]; then echo "$1 is missing" >&2; bad=1; else echo "== $1 NOT RUN: not installed"; fi; return 1; }

mapfile -t scripts < <(git ls-files -co --exclude-standard 'tools/*.sh' 'tools/*/cc/clang' 'tools/*/fake/gh')
# Left out: functions called by a trap, and single quotes and names that are meant
step "shellcheck, ${#scripts[@]} files" shellcheck -x -e SC2317,SC2016,SC1003,SC2153 "${scripts[@]}"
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
step "publish.sh with a stand-in for gh" tools/release/test_publish.sh
exit $bad
