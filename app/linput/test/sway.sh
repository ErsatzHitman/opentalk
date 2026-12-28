#!/bin/bash
# Paste, clipboard, windows and the bindings a user puts into the configuration, on a headless sway.
#   app/linput/test/sway.sh
. "$(dirname "$0")/lib.sh"
need sway foot wtype wl-copy wl-paste mkfifo
build
unset WAYLAND_DISPLAY DISPLAY XDG_SESSION_TYPE HYPRLAND_INSTANCE_SIGNATURE NIRI_SOCKET SWAYSOCK DBUS_SESSION_BUS_ADDRESS APPIMAGE
export XDG_RUNTIME_DIR=$tmp/run WLR_BACKENDS=headless WLR_RENDERER=pixman WLR_LIBINPUT_NO_DEVICES=1
mkdir -m 700 "$XDG_RUNTIME_DIR"

# The program the bindings start: it notes how it was called.
mkdir "$tmp/with space"; prog="$tmp/with space/opentalk"
printf '#!/bin/sh\necho "$1" >> "%s"\n' "$tmp/called" >"$prog"; chmod +x "$prog"; : >"$tmp/called"
called_is() { [ "$(tr '\n' ' ' <"$tmp/called")" = "$1" ]; }

printf 'xwayland disable\ndefault_border none\n' >"$tmp/config"
sway -c "$tmp/config" >"$tmp/sway" 2>&1 & kids+=($!)
sock() { ls "$XDG_RUNTIME_DIR"/wayland-* 2>/dev/null | grep -v lock | head -n 1; }
socks() { [ -n "$(sock)" ] && ls "$XDG_RUNTIME_DIR"/sway-ipc.* ; }
until_ok 10 socks || { echo "sway did not start"; cat "$tmp/sway"; exit 1; }
WAYLAND_DISPLAY=$(basename "$(sock)"); SWAYSOCK=$(ls "$XDG_RUNTIME_DIR"/sway-ipc.*); export WAYLAND_DISPLAY SWAYSOCK
foot -T target sh -c "stty raw -echo; cat >> $tmp/typed" >"$tmp/foot" 2>&1 & kids+=($!)
tree() { swaymsg -t get_tree | grep -q "$1"; }
until_ok 10 tree '"target"'; sleep .5
typed() { cat "$tmp/typed"; }
typed_is() { [ "$(typed)" = "$1" ]; }
clip() { timeout 5 wl-paste -n "$@"; }
clip_is() { [ "$(clip)" = "$1" ]; }

export APPIMAGE=$prog
drive
expect "finds the desktop" '^desktop .*Wlroots$'
tell start Control+Super; expect "starts" '^live$'
tell front; expect "knows the app in front" '^is front class=foot '
tell capture; expect "recording a hotkey is not possible" '^capture cancelled$'

echo "== the lines for the configuration"
lines() { since | sed -n 's/^route command //p'; }
bind() { # HOTKEY: put the lines into sway's configuration
  tell hotkey "$1"; sleep .2; tell route; expect "$1: two lines" '^route command bindsym --release'
  printf 'xwayland disable\ndefault_border none\n' >"$tmp/config"; lines >>"$tmp/config"
  if sway -C -c "$tmp/config" >"$tmp/refused" 2>&1; then ok "$1: sway takes them"; else bad "$1: sway takes them" "$(cat "$tmp/refused")"; fi
  swaymsg reload >/dev/null; sleep .4
  : >"$tmp/called"
}
bind Super+F9
wtype -M logo -P F9 -s 1500 -p F9 -m logo & hold=$!
until_ok 1 called_is "--press "; is "pressing starts" "$(tr '\n' ' ' <"$tmp/called")" "--press "
wait $hold; until_ok 3 called_is "--press --release "; is "releasing stops" "$(tr '\n' ' ' <"$tmp/called")" "--press --release "
bind Control+Super
wtype -M ctrl -P Super_L -s 200 -p Super_L -m ctrl; until_ok 3 called_is "--press --release "
is "two modifiers" "$(tr '\n' ' ' <"$tmp/called")" "--press --release "

echo "== paste"
printf 'USER Ωmega' | wl-copy; sleep .3
tell prepare
tell paste 1 restore 'Hello Ünïcode 日本 '; expect "foot" '^pasted 1 .*Pasted'
until_ok 3 typed_is 'Hello Ünïcode 日本 '; is "foot got it" "$(typed)" 'Hello Ünïcode 日本 '
until_ok 3 clip_is 'USER Ωmega'; is "the clipboard is back" "$(clip)" 'USER Ωmega'
: >"$tmp/typed"
tell paste 2 restore 'one '; tell paste 3 restore 'two '; expect "two in a row" '^pasted 3 .*Pasted' 6
until_ok 3 typed_is 'one two '; is "both arrive in order" "$(typed)" 'one two '
until_ok 3 clip_is 'USER Ωmega'; is "the first clipboard is back" "$(clip)" 'USER Ωmega'

echo "== with a clipboard history"
wl-paste --watch sh -c 'cat >> "$0"; echo >> "$0"' "$tmp/history" 2>/dev/null & kids+=($!); sleep .4
: >"$tmp/typed"
tell paste 4 restore 'watched '; expect "pastes" '^pasted 4 .*Pasted'; until_ok 3 typed_is 'watched '
is "arrives" "$(typed)" 'watched '; until_ok 3 clip_is 'USER Ωmega'; is "the clipboard is back" "$(clip)" 'USER Ωmega'

echo "== a large clipboard that is no text"
head -c 3000000 /dev/urandom >"$tmp/big"
wl-copy -t application/x-test <"$tmp/big"; sleep .3
tell paste 5 restore 'big '; expect "pastes" '^pasted 5 .*Pasted' 8
sleep .7; clip -t application/x-test >"$tmp/back"
if cmp -s "$tmp/big" "$tmp/back"; then ok "3 MB are back, byte for byte"; else bad "3 MB are back" "$(wc -c <"$tmp/back") bytes"; fi

echo "== the clipboard belongs to the user"
tell paste 6 restore 'x '; expect "pastes" '^pasted 6 .*Pasted'
printf 'newer' | wl-copy; sleep .8; is "what was copied after the paste stays" "$(clip)" newer
tell paste 7 keep 'stays '; expect "without restoring" '^pasted 7 .*Pasted'; is "the text stays" "$(clip)" 'stays '
if clip -l | grep -q passwordManager; then bad "a text that stays is no secret"; else ok "a text that stays is no secret"; fi
wl-copy --clear; sleep .3
tell paste 8 restore 'empty '; expect "with an empty clipboard" '^pasted 8 .*Pasted'; sleep .7; is "it is empty again" "$(clip 2>/dev/null)" ""
tell copy 'by the button'; expect "copy" '^copied true'; is "arrives" "$(clip)" 'by the button'
tell read; expect "reads its own" '^read by the button$'
printf 'read me ü' | wl-copy; sleep .3; tell read; expect "reads another app's" '^read read me ü$'

echo "== another window"
foot -T other -a other sleep 60 >/dev/null 2>&1 & kids+=($!)
until_ok 10 tree '"other"'; now; tell front; expect "in front" '^is front class=other '
now; swaymsg '[title="target"] focus' >/dev/null; expect "tells about the change" '^front class=foot '
tell finish; expect "finishes" '^finished$'
quit

echo "== two windows of one program"
drive
foot -T twin sh -c "stty raw -echo; cat >> $tmp/twin" >/dev/null 2>&1 & kids+=($!)
until_ok 10 tree '"twin"'; sleep .5; tell start F9; expect "starts" '^live$'
swaymsg '[title="target"] focus' >/dev/null; sleep .3; : >"$tmp/typed"
tell paste 10 restore 'here '; expect "pastes" '^pasted 10 .*Pasted'; until_ok 3 typed_is 'here '; is "into the one in front" "$(typed)" 'here '
tell aim; swaymsg '[title="twin"] focus' >/dev/null; sleep .3; : >"$tmp/typed"
tell paste 11 restore 'back '; expect "after the user went to the other" '^pasted 11 .*Pasted'; until_ok 3 typed_is 'back '
is "the text goes where the dictation began" "$(typed)" 'back '; is "and nothing to the other" "$(cat "$tmp/twin")" ""
quit

echo "== the compositor ends"
drive; tell start F9; expect "starts" '^live$'
swaymsg exit >/dev/null 2>&1; sleep .5
tell copy x; expect "a copy ends with words" '^copied false$'
tell paste 9 restore x; expect "a paste too" '^pasted 9 .*CopiedOnly'
quit
if grep -Eq 'USER|Hello|newer' "$tmp/err"; then bad "no text in the log"; else ok "no text in the log"; fi
