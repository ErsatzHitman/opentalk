# What the scripts here share: a folder of their own, the driver behind a pipe, and checks that wait.
# Sourced. Every check prints one line; `finish` ends the script with 1 when one failed.
set -u
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
app=$(cd "$here/../.." && pwd)
tmp=$(mktemp -d "${TMPDIR:-/tmp}/linput.XXXXXX")
export LC_ALL=C.UTF-8 NO_AT_BRIDGE=1 OPENTALK_HOME=$tmp/home
mkdir -p "$OPENTALK_HOME"
failed=0
kids=()
trap 'finish' EXIT
trap 'exit 1' INT TERM
trap '' PIPE

finish() {
  local rc=$?
  trap - EXIT
  exec 3>&- 2>/dev/null
  for p in "${kids[@]}"; do kill "$p" 2>/dev/null; done
  for p in "${kids[@]}"; do wait "$p" 2>/dev/null; done
  if [ $failed -gt 0 ] || [ $rc -ne 0 ]; then
    echo "FAILED: $failed checks"; echo "--- what the driver said"; tail -n 60 "$tmp/out" "$tmp/err" 2>/dev/null
    [ -n "${KEEP:-}" ] || rm -rf "$tmp"
    exit 1
  fi
  [ -n "${KEEP:-}" ] || rm -rf "$tmp"
  echo "all ok"; exit 0
}

need() { for p in "$@"; do command -v "$p" >/dev/null || { echo "missing: $p"; exit 1; }; done; }
ok() { echo "ok    $1"; }
bad() { echo "WRONG $1${2:+: $2}"; failed=$((failed + 1)); }
is() { if [ "$2" = "$3" ]; then ok "$1"; else bad "$1" "[$2] instead of [$3]"; fi; }
# until_ok SECONDS COMMAND...
until_ok() { local end=$((SECONDS + $1)); shift; while [ $SECONDS -le $end ]; do "$@" >/dev/null 2>&1 && return 0; sleep .05; done; return 1; }

build() {
  if [ -n "${DRIVE:-}" ]; then return; fi
  DRIVE=$tmp/drive
  export PATH="$PATH:$HOME/.blood/bin"
  (cd "$app" && BLOOD_CC="$app/../tools/dev/cc/clang" blood build linput.main.main -o "$DRIVE") >"$tmp/build.log" 2>&1 || { cat "$tmp/build.log"; exit 1; }
}

# The driver: orders through descriptor 3, answers in $tmp/out.
drive() {
  rm -f "$tmp/orders"; mkfifo "$tmp/orders"; : >"$tmp/out"; mark=0
  "$DRIVE" <"$tmp/orders" >"$tmp/out" 2>"$tmp/err" & driver=$!
  kids+=($driver)
  exec 3>"$tmp/orders"
  until_ok 12 said '^desktop ' || { echo "the driver does not start"; exit 1; }
}
tell() { mark=$(wc -l <"$tmp/out"); echo "$*" >&3; }
now() { mark=$(wc -l <"$tmp/out"); }
since() { tail -n +$((mark + 1)) "$tmp/out"; }
said() { since | grep -Eq -- "$1"; }
# xserver [ARGS...]: an X server of our own under a free number; sets DISPLAY and `server`
xserver() {
  rm -f "$tmp/number"; Xvfb -displayfd 4 -screen 0 1000x700x24 -nolisten tcp "$@" >"$tmp/xvfb" 2>&1 4>"$tmp/number" & server=$!; kids+=($server)
  until_ok 10 grep -q . "$tmp/number" || { echo "no X server"; cat "$tmp/xvfb"; exit 1; }
  export DISPLAY=:$(cat "$tmp/number")
}
ms() { date +%s%3N; }
# expect TITLE PATTERN [SECONDS]: a line like this comes, counted from the last `tell` or `now`
expect() { if until_ok "${3:-4}" said "$2"; then ok "$1"; else bad "$1" "no line '$2' in: $(since | tr '\n' ';')"; fi; }
# silent TITLE PATTERN: no such line within a quarter of a second
silent() { sleep .25; if said "$2"; then bad "$1" "$(since | tr '\n' ';')"; else ok "$1"; fi; }
quit() { tell quit; exec 3>&-; if until_ok 6 gone "$driver"; then ok "the driver ends"; else bad "the driver ends"; fi; }
gone() { ! kill -0 "$1" 2>/dev/null || [ "$(cut -d' ' -f3 "/proc/$1/stat" 2>/dev/null)" = Z ]; }
