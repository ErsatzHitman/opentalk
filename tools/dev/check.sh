#!/usr/bin/env bash
# What must pass before a commit: types, lint, our own rules, tests, and machine code for every system.
#
#   tools/dev/check.sh               all tests
#   tools/dev/check.sh clean conf    tests of these packages only; everything else as always
#
# Needs the libraries of tools/dev/vendor.sh. Every step runs, except after a type error; the end names what failed.
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1
repo=$PWD
command -v blood >/dev/null || PATH="$HOME/.blood/bin:$PATH"

# Blood empties the environment of pure tests: the folder of the bridge must be in the test program itself.
# Windows has no such field; there the folder is on the PATH.
case "$(uname -s)" in
  Linux) export BLOOD_CC="$repo/tools/dev/cc/clang" OPENTALK_TEST_LIBS="$repo/app/ui/vendor/linux" ;;
  Darwin) export BLOOD_CC="$repo/tools/dev/cc/clang" OPENTALK_TEST_LIBS="$repo/app/ui/vendor/mac" ;;
  *) PATH="$repo/app/ui/vendor/win:$PATH" ;;
esac
export PATH

failed=()
step() { # NAME COMMAND...
  local name=$1 start=$SECONDS; shift
  echo "== $name"
  if "$@"; then echo "   ok, $((SECONDS - start)) s"; else echo "   FAILED"; failed+=("$name"); fi
}

machine_code() {
  local t bad=0 out
  out=$(mktemp -d) || return 1
  for t in linux-x64 linux-arm64 windows-x64 macos-arm64 macos-x64; do
    if blood build opentalk.main --emit ir --target "$t" -o "$out/$t" >"$out/log" 2>&1 && [ -n "$(ls -A "$out/$t")" ]; then echo "   $t"
    else echo "   $t FAILED"; tail -n 40 "$out/log"; bad=1; fi
    rm -rf "${out:?}/$t"
  done
  rm -rf "$out"
  return $bad
}

cd app || exit 1
step "blood check" blood check
if [ ${#failed[@]} -gt 0 ]; then exit 1; fi
step "lint and rules" python3 "$repo/tools/dev/rules.py"
step "blood test $*" blood test "$@"
step "machine code" machine_code
echo "== not written yet"
python3 "$repo/tools/dev/rules.py" --stubs

if [ ${#failed[@]} -gt 0 ]; then echo "FAILED: $(printf '%s; ' "${failed[@]}")"; exit 1; fi
echo "all ok"
