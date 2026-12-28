#!/bin/bash
# Runs `opentalk --selftest` in a folder of its own for the data, 120 s at most. Passes when the exit code is 0 and
# "selftest ok" was printed or written to OPENTALK_SELFTEST_OUT.
#
#   tools/ci/selftest.sh COMMAND [ARGS ...]     --selftest is added
#
# COMMAND may start with a wrapper, such as `xvfb-run -a dbus-run-session --` or `wine`.
set -euo pipefail
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
export OPENTALK_HOME="$tmp/home" OPENTALK_SELFTEST_OUT="$tmp/log.txt"
mkdir "$OPENTALK_HOME"
rc=0
# perl: macOS has no `timeout`. The signal ends the wrapper; what it leaves behind ends with the runner.
perl -e 'alarm 120; exec @ARGV or die "cannot start $ARGV[0]: $!\n"' "$@" --selftest > "$tmp/out.txt" 2>&1 || rc=$?
if [ -e "$tmp/log.txt" ]; then cat "$tmp/log.txt" >> "$tmp/out.txt"; fi
cat "$tmp/out.txt"
if [ $rc = 142 ]; then echo "FAILED: still running after 120 s" >&2; exit 1; fi
if [ $rc != 0 ]; then echo "FAILED: exit code $rc" >&2; exit 1; fi
tr -d '\r' < "$tmp/out.txt" | grep -x 'selftest ok' >/dev/null || { echo "FAILED: no 'selftest ok'" >&2; exit 1; }
