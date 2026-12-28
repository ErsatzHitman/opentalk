#!/bin/bash
# Hotkey, front window, clipboard and paste in Wine: Xvfb with openbox and Notepad. xdotool's keys come in
# from the X server, so for Windows they are those of a keyboard; keys of the second driver are injected.
#   app/winput/test/wine.sh          DRIVE=path/to/driver.exe skips the build, KEEP=1 keeps the folder
# Without DRIVE the build needs a clang for Windows and import libraries: BLOOD_CC and LIB.
set -u
here=$(cd "$(dirname "$0")" && pwd)
app=$(cd "$here/../.." && pwd)
tmp=$(mktemp -d "${TMPDIR:-/tmp}/winput.XXXXXX")
export LC_ALL=C.UTF-8 WINEDEBUG=${WINEDEBUG:--all} WINEDLLOVERRIDES="mscoree,mshtml=" DISPLAY=:${TEST_DISPLAY:-86}
export WINEPREFIX=${WINEPREFIX:-$tmp/prefix}
wine=${WINELOADER:-/usr/lib/wine/wine64}
failed=0
kids=()
trap 'finish' EXIT
trap 'exit 1' INT TERM
trap '' PIPE

finish() {
  local rc=$?
  trap - EXIT
  exec 3>&- 4>&- 2>/dev/null
  sleep .3
  for p in "${kids[@]}"; do kill "$p" 2>/dev/null; done
  for p in "${kids[@]}"; do wait "$p" 2>/dev/null; done
  if [ $failed -gt 0 ] || [ $rc -ne 0 ]; then
    echo "FAILED: $failed checks"; echo "--- what the drivers said"; tail -n 60 "$tmp"/out.* "$tmp"/err.* 2>/dev/null; rc=1
  else echo "all ok"; fi
  [ -n "${KEEP:-}" ] || rm -rf "$tmp"
  exit $rc
}
ok() { echo "ok    $1"; }
bad() { echo "WRONG $1${2:+: $2}"; failed=$((failed + 1)); }
until_ok() { local end=$((SECONDS + $1)); shift; while [ $SECONDS -le $end ]; do "$@" >/dev/null 2>&1 && return 0; sleep .05; done; return 1; }

# Two drivers: `d` is the app, `u` is what the user does in other programs.
drive() { # d|u  descriptor
  rm -f "$tmp/in.$1"; mkfifo "$tmp/in.$1"; : >"$tmp/out.$1"
  "$wine" "$DRIVE" <"$tmp/in.$1" >"$tmp/out.$1" 2>"$tmp/err.$1" & kids+=($!); eval "pid_$1=$!"
  eval "exec $2>\"$tmp/in.$1\""
}
now() { mark_d=$(wc -l <"$tmp/out.d"); mark_u=$(wc -l <"$tmp/out.u"); }
tell() { now; echo "$*" >&3; }
user() { now; echo "$*" >&4; }
since() { local m="mark_$1"; tail -n +$((${!m} + 1)) "$tmp/out.$1"; }
said() { since "$1" | tr -d '\r' | grep -Eq -- "$2"; }
expect_of() { if until_ok "${4:-4}" said "$1" "$3"; then ok "$2"; else bad "$2" "no line '$3' in: $(since "$1" | tr '\n' ';')"; fi; }
expect() { expect_of d "$@"; }
expect_u() { expect_of u "$@"; }
silent() { sleep .3; if said d "$2"; then bad "$1" "$(since d | tr '\n' ';')"; else ok "$1"; fi; }
# ask_until TITLE COMMAND PATTERN: the second driver is asked again and again
ask_until() { local end=$((SECONDS + 4)); while [ $SECONDS -le $end ]; do user "$2"; until_ok 1 said u "^${2%% *} " && said u "$3" && { ok "$1"; return; }; sleep .1; done; bad "$1" "$(since u | tr '\n' ';')"; }
clip_is() { ask_until "$1" read "^read $2\$"; }
typed_is() { ask_until "$1" typed "^typed $2\$"; }
clear_it() { user clear; until_ok 3 said u '^cleared$'; }
gone() { ! kill -0 "$1" 2>/dev/null || [ "$(cut -d' ' -f3 "/proc/$1/stat" 2>/dev/null)" = Z ]; }

for p in Xvfb openbox xdotool mkfifo wineserver "$wine"; do command -v "$p" >/dev/null || { echo "missing: $p"; exit 1; }; done
if [ -z "${DRIVE:-}" ]; then
  DRIVE=$tmp/drive.exe
  (cd "$app" && PATH="$PATH:$HOME/.blood/bin" BLOOD_NATIVE_TARGET=windows-x64 blood build winput.main.main -o "$DRIVE") >"$tmp/build.log" 2>&1 || { cat "$tmp/build.log"; exit 1; }
fi
Xvfb "$DISPLAY" -screen 0 1000x700x24 -nolisten tcp >"$tmp/xvfb" 2>&1 & kids+=($!)
until_ok 10 xdotool getmouselocation || { echo "no X server"; exit 1; }
openbox >"$tmp/openbox" 2>&1 & kids+=($!)
until_ok 20 xdotool get_num_desktops || { echo "openbox does not answer"; exit 1; }
[ -e "$WINEPREFIX/system.reg" ] || "$wine" wineboot -i >"$tmp/wineboot" 2>&1
"$wine" notepad >/dev/null 2>&1 & kids+=($!)
until_ok 20 xdotool search --name 'Notepad$' || { echo "no Notepad"; exit 1; }
notepad=$(xdotool search --name 'Notepad$' | head -n 1)
xdotool windowactivate --sync "$notepad"; sleep .5
drive d 3; drive u 4; now
user clear; until_ok 10 said u '^cleared$'

tell start Control+Super real
expect "the hook is there" '^live$' 10
expect "tells the window in front" '^front class=Notepad exe=notepad.exe$'
tell front; expect "and says it when asked" '^is front class=Notepad exe=notepad.exe$'

echo "== the hotkey"
now; xdotool keydown ctrl keydown super; expect "two modifiers held" 'key .*Down'
silent "no release yet" 'key .*Up'
xdotool keyup super keyup ctrl; expect "and released" 'key .*Up'
now; xdotool keydown super keydown ctrl; expect "the other order" 'key .*Down'
xdotool keyup ctrl keyup super; expect "and released" 'key .*Up'
now; xdotool keydown ctrl keydown super key j keyup super keyup ctrl; expect "another key does not end it" 'key .*Up'; silent "nor is it an interruption" 'Interrupted'
for on in on off; do
  tell mask $on; user watch log 1500; until_ok 3 said u '^watching true'
  xdotool keydown ctrl keydown super; sleep .1; xdotool keyup super keyup ctrl; until_ok 4 said u '^watched'
  if said u '^saw 232 down'; then got=on; else got=off; fi
  if [ $got = $on ]; then ok "the key in between that keeps the Start menu shut: $on"; else bad "the key in between: $on"; fi
done
tell mask on
clear_it; tell hotkey F9; sleep .2
xdotool keydown F9; expect "F9 held" 'key .*Down'; xdotool keyup F9; expect "and released" 'key .*Up'
tell hotkey Control+Alt+K; sleep .2
now; xdotool keydown ctrl keydown alt keydown k; expect "Ctrl+Alt+K held" 'key .*Down'
xdotool keyup k keyup alt keyup ctrl; expect "and released" 'key .*Up'
tell hotkey K; sleep .2; now; xdotool keydown k; expect "a letter held" 'key .*Down'; xdotool keyup k; expect "and released" 'key .*Up'
xdotool key a; typed_is "the letter was kept from the app, others were not" a
tell hotkey K; sleep .2; user key 75 0; echo "key 75 2" >&4; silent "a key that another program presses is not the user's" 'key'
typed_is "and goes to the app" ak

echo "== injected keys, when they are allowed"
clear_it; tell start K any; sleep .2; now; echo "key 75 0" >&4; expect "held" 'key .*Down'; echo "key 75 2" >&4; expect "and released" 'key .*Up'
typed_is "and kept from the app" ''
tell start F9 real; expect "a second start says how it went too" '^live$'

echo "== Esc"
tell esc off; sleep .1; now; xdotool key Escape; silent "not ours before a dictation" 'key'
tell esc on; sleep .2; echo "watch log 1500" >&4; until_ok 3 said u '^watching true'; xdotool key Escape
expect "ours during a dictation" 'key .*Escape'; until_ok 4 said u '^watched'
tell esc off

echo "== recording a hotkey"
clear_it; tell capture; sleep .2; xdotool keydown ctrl keydown super; expect "shows the keys held" '^capturing .*Control'
xdotool keyup super keyup ctrl; expect "two modifiers" '^captured .*Control.*Super$|^captured .*Super.*Control$'
tell capture; sleep .2; xdotool keydown ctrl keydown shift keydown k; sleep .1; xdotool keyup k keyup shift keyup ctrl
expect "a combination" '^captured .*K$'; typed_is "none of it reached the app" ''
tell capture; sleep .2; xdotool key Escape; expect "Esc ends it" '^capture cancelled$'
tell endcapture; sleep .2; xdotool key F9; expect "the hotkey works again" 'key .*Down'

echo "== a hook that hears nothing"
tell reset; silent "a reset is no news" 'lost|live'; now; xdotool key F9; expect "and the hotkey works" 'key .*Up'
# Wine does not count a key that a hook keeps as input, so the pointer moves too.
user watch eat 16000; until_ok 3 said u '^watching true'
now; xdotool key F9; silent "a newer hook keeps the key" 'key'
end=$((SECONDS + 14)); heard=
while [ $SECONDS -lt $end ] && [ -z "$heard" ]; do xdotool mousemove $((100 + SECONDS)) 200 key F9; sleep .3; said d 'key .*Down' && heard=1; done
if [ -n "$heard" ]; then ok "ours is set again by itself, in front of the other"; else bad "ours is set again by itself"; fi
until_ok 18 said u '^watched'

echo "== windows"
# Wine 9 has no event for the window in front; the second driver sends it.
"$wine" regedit >/dev/null 2>&1 & kids+=($!)
until_ok 10 xdotool search --name '^Registry Editor$'; sleep .5; user announce
expect "tells about another window" '^front class=RegEdit.* exe=regedit.exe$' 8
xdotool windowactivate --sync "$notepad"; sleep .3; user announce; expect "and back" '^front class=Notepad exe=notepad.exe$'

echo "== paste"
clear_it; user copy 'USER Ωmega'; expect_u "the user copies" '^copied true'
tell prepare
tell paste 1 restore 'Hello Ünïcode 日本|second '; expect "Notepad" '^pasted 1 .*Pasted'
typed_is "has the text" 'Hello Ünïcode 日本\|second '; clip_is "the clipboard is back" 'USER Ωmega'
clear_it; now; echo "paste 2 restore one " >&3; echo "paste 3 restore two " >&3; expect "two in a row" '^pasted 3 .*Pasted' 6
typed_is "both arrive in order" 'one two '; sleep .5; clip_is "the first clipboard is back" 'USER Ωmega'
clear_it; now; echo "paste 15 restore one " >&3; echo "paste 16 restore two " >&3; expect "again two in a row" '^pasted 15 .*Pasted'
echo "copy between" >&4; expect "the second waits for the app" '^pasted 16 .*Pasted' 6
typed_is "both arrive" 'one two '; sleep .7; clip_is "what the user copied meanwhile comes back" between
user copy 'USER Ωmega'; expect_u "the user copies" '^copied true'; clear_it
tell hotkey Control; sleep .2; tell paste 4 restore 'own '; expect "with Ctrl as the hotkey" '^pasted 4 .*Pasted'; silent "Ctrl of our Ctrl+V is not the hotkey" '^key'
tell hotkey F9
user watch log 2500; until_ok 3 said u '^watching true'; echo "terminal 5 restore t " >&3; until_ok 5 said u '^watched'
# 232 is our question whether the hook is still there
keys=$(since u | tr -d '\r' | grep '^saw' | grep -v ' 232 ' | sed 's/saw //' | tr '\n' ',')
if [ "$keys" = "162 down,160 down,86 down,86 up,160 up,162 up," ]; then ok "a terminal gets Ctrl+Shift+V"; else bad "a terminal gets Ctrl+Shift+V" "$keys"; fi

clear_it; tell aim; until_ok 2 said d aimed; xdotool windowactivate --sync $(xdotool search --name '^Registry Editor$'); sleep .3
tell front; expect "another window is in front" 'exe=regedit.exe'
tell paste 13 restore 'back '; expect "pastes" '^pasted 13 .*Pasted'; typed_is "into the window where the dictation began" 'back '
tell front; expect "which is in front again" 'exe=notepad.exe'

xdotool windowactivate --sync $(xdotool search --name '^Registry Editor$'); sleep .3
tell paste 14 restore 'nobody '; expect "a tree takes no text, says UI Automation" '^pasted 14 .*NoTextField'; clip_is "so it stays on the clipboard" 'nobody '
xdotool windowactivate --sync "$notepad"; user copy again; until_ok 3 said u '^copied true'

echo "== a large clipboard that is no text"
sleep .6; user binary copy 3000000; expect_u "3 MB copied" '^binary copied true'
tell prepare; tell paste 6 restore 'big '; expect "pastes" '^pasted 6 .*Pasted'
sleep .7; user binary check 3000000; expect_u "they are back, byte for byte" '^binary there true'

echo "== the clipboard belongs to the user"
tell paste 7 restore 'x '; expect "pastes" '^pasted 7 .*Pasted'; user copy newer; expect_u "the user copies" '^copied true'
sleep .8; clip_is "what was copied after the paste stays" newer
tell paste 8 keep 'stays '; expect "without restoring" '^pasted 8 .*Pasted'; sleep .7; clip_is "the text stays" 'stays '
user copy kept; expect_u "the user copies" '^copied true'; clear_it
xdotool keydown shift; tell paste 9 restore 'late '; sleep .2; echo "cancel 9" >&3; expect "taken back while a key is held" '^pasted 9 .*Cancelled'
xdotool keyup shift; clip_is "the clipboard is as before" kept; typed_is "nothing was typed" ''
xdotool keydown shift; tell paste 10 restore 'held '; expect "a key held for too long" '^pasted 10 .*Release the hotkey' 5
xdotool keyup shift; clip_is "leaves the text" 'held '
tell copy 'by the button'; expect "copy" '^copied true'; clip_is "arrives" 'by the button'
user copy 'read me ü'; expect_u "the user copies" '^copied true'; tell read; expect "read" '^read read me ü$'

echo "== quitting"
tell paste 11 restore 'last '; expect "pastes" '^pasted 11 .*Pasted'
from=$(date +%s%N); tell finish; expect "gives the clipboard back" '^finished$'; ms=$((($(date +%s%N) - from) / 1000000))
if [ $ms -lt 1100 ]; then ok "within a second ($ms ms)"; else bad "within a second" "$ms ms"; fi
tell quit; exec 3>&-; if until_ok 6 gone "$pid_d"; then ok "the driver ends"; else bad "the driver ends"; fi
clip_is "the user's clipboard survives us" 'read me ü'
drive d 3; now; echo "esc on" >&3; echo "start F9 real" >&3; expect "starts again" '^live$' 8
now; xdotool key Escape; expect "with what it was told before the start" 'key .*Escape'; tell esc off
tell paste 12 restore 'last '; expect "pastes" '^pasted 12 .*Pasted'; echo quit >&3; exec 3>&-
if until_ok 6 gone "$pid_d"; then ok "the driver ends without a word"; else bad "the driver ends"; fi
clip_is "and still gives the clipboard back" 'read me ü'
if grep -q . "$tmp"/err.d; then bad "nothing on standard error" "$(head -n 3 "$tmp/err.d")"; else ok "nothing on standard error"; fi
user quit; exec 4>&-; until_ok 6 gone "$pid_u" || bad "the second driver ends"
