#!/bin/bash
# Plays the Tear models of the app and tests its properties: app/models has both.
#
#   tools/tear/run.sh [quick|long|bugs] [NAME ...]
#
#   quick   500 runs of each model and property (the default), the same each time: a pull request fails only for what
#           it changed
#   long    100,000 runs of each that nobody has seen before: hours, so give it names
#   bugs    plants every bug that the models and properties know, and wants each found within 1,000 runs
#
# NAME is a model of `models list`, or `props` for all properties. RUNS sets another number of runs and SEED another
# start of the random numbers, JOBS says how many tests run at once, TIME=5h starts no new run of a model after that
# time, and MODELS names a program that is built already.
#
# A failure prints its smallest case and the command that plays it again. The output of each test is kept in
# build/tear/out, and failing cases of properties in .tear-failures, from where the next run tries them first.
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1
repo=$PWD
mode=quick
case "${1:-}" in quick|long|bugs) mode=$1; shift ;; esac
case "$mode" in quick) runs=${RUNS:-500} ;; long) runs=${RUNS:-100000} ;; bugs) runs=${RUNS:-1000} ;; esac
if [ "$mode" = long ]; then seed=${SEED:-$(od -An -N6 -tu8 /dev/urandom | tr -d ' ')}; else seed=${SEED:-1}; fi
jobs=${JOBS:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 2)}
command -v blood >/dev/null || PATH="$HOME/.blood/bin:$PATH"
# The models hold the app loop, and with it the bridge: the program must find that library (as in tools/dev/check.sh)
case "$(uname -s)" in
  Linux) export BLOOD_CC="$repo/tools/dev/cc/clang" OPENTALK_TEST_LIBS="$repo/app/ui/vendor/linux" ;;
  Darwin) export BLOOD_CC="$repo/tools/dev/cc/clang" OPENTALK_TEST_LIBS="$repo/app/ui/vendor/mac" ;;
  *) PATH="$repo/app/ui/vendor/win:$PATH" ;;
esac
export PATH
# The addresses in a backtrace differ each time
export BLOOD_BACKTRACE=0

tear=$(tools/tear/install.sh) || exit 3
out="$repo/build/tear/out"; mkdir -p "$out"
models=${MODELS:-}
if [ -z "$models" ]; then
  models="$repo/build/tear/models"
  (cd app && blood build models.main -o "$models") || exit 3
fi
# Not mapfile and not `wait -n`: the bash of macOS has neither
known=()
while IFS= read -r line; do known+=("$line"); done < <("$models" list)
[ ${#known[@]} -gt 0 ] || { echo "$models says nothing of its models" >&2; exit 3; }

names=("$@")
if [ ${#names[@]} = 0 ]; then for line in "${known[@]}"; do names+=("${line%% *}"); done; names+=(props); fi

# Plays model $1; with $2, that bug is planted in it.
play() {
  local args=(test --host "\"$models\" $1" --runs "$runs" --seed "$seed")
  [ -z "${TIME:-}" ] || args+=(--time "$TIME")
  [ -z "${2:-}" ] || args+=(--bug-name "$2")
  "$tear" "${args[@]}"
}
# Tests the properties. One of them needs a D-Bus of its own.
props() {
  local bus=() env=(PBT_PROFILE=nightly PBT_MAX_RUNS="$runs" PBT_SEED="$seed" PBT_FAILURE_DIR="$repo/.tear-failures")
  if [ "$(uname -s)" = Linux ]; then
    if command -v dbus-run-session >/dev/null; then bus=(dbus-run-session --); else echo "NOT RUN: values cross the bus (there is no dbus-run-session)"; fi
  fi
  # A planted bug is no failure to remember
  [ -z "${1:-}" ] || env+=(PLANT_BUG=1 PBT_FAILURE_DIR="$out/planted")
  env "${env[@]}" ${bus[@]+"${bus[@]}"} "$models" props
}

# Whether the output $1 of a run with a bug names a broken rule; labels that were not reached are none.
found() { grep -q '^  failed: ' "$1"; }
# The properties that the output $1 does not say to be broken.
unbroken() { grep -E '^(PASS |FAIL .*InsufficientCoverage)' "$1" | sed -E 's/^(PASS|FAIL) ([^:]*):.*/\2/'; }

one() { # NAME [BUG]: 0 as it should be
  local file="$out/$1${2:+.$2}.txt" code
  if [ "$1" = props ]; then props "${2:-}" > "$file" 2>&1; else play "$1" "${2:-}" > "$file" 2>&1; fi
  code=$?
  if [ -z "${2:-}" ]; then return $code; fi
  [ $code = 1 ] || return 1
  if [ "$1" = props ]; then [ -z "$(unbroken "$file")" ]; else found "$file"; fi
}

tests=()
for name in "${names[@]}"; do
  if [ "$name" = props ]; then if [ "$mode" = bugs ]; then tests+=("props planted"); else tests+=(props); fi; continue; fi
  line=''
  for k in "${known[@]}"; do if [ "${k%% *}" = "$name" ]; then line=$k; fi; done
  [ -n "$line" ] || { echo "there is no model $name; there are: $(printf '%s ' "${known[@]%% *}")props" >&2; exit 3; }
  if [ "$mode" = bugs ]; then for bug in ${line#* }; do tests+=("$name $bug"); done; else tests+=("$name"); fi
done

echo "$mode: ${#tests[@]} tests, $runs runs each, seed $seed"
state=$(mktemp -d); trap 'rm -rf "$state"' EXIT
for t in "${tests[@]}"; do
  while [ "$(jobs -rp | wc -l)" -ge "$jobs" ]; do sleep 0.2; done
  (
    start=$SECONDS
    # shellcheck disable=SC2086 # a name and perhaps a bug
    if one $t; then echo "ok      $t, $((SECONDS - start)) s"; else echo "FAILED  $t, $((SECONDS - start)) s"; touch "$state/${t// /.}"; fi
  ) &
done
wait

bad=0
for t in "${tests[@]}"; do
  file="$out/${t// /.}.txt"
  [ -e "$state/${t// /.}" ] || continue
  bad=1
  echo; echo "== $t"
  if [ "$mode" != bugs ]; then grep -v ' witness: ' "$file"
  elif [ "$t" = "props planted" ]; then echo "the planted bug was not found in:"; unbroken "$file"
  else echo "the planted bug was not found:"; tail -n 20 "$file" | grep -v ' witness: '; fi
done
exit $bad
