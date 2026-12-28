#!/bin/bash
# Hotkey and paste through the desktop portals of GNOME and KDE, against a stand-in on a bus of its own.
#   app/linput/test/portal.sh
. "$(dirname "$0")/lib.sh"
need dbus-daemon dbus-send Xvfb xclip mkfifo stat
for python in python3 /usr/bin/python3 /usr/bin/python3.??; do "$python" -c 'import dbus, gi' 2>/dev/null && break; python=; done
[ -n "$python" ] || { echo "missing: python3 with dbus and gi"; exit 1; }
build
unset DISPLAY XDG_SESSION_TYPE HYPRLAND_INSTANCE_SIGNATURE NIRI_SOCKET SWAYSOCK APPIMAGE WAYLAND_DISPLAY
export XDG_RUNTIME_DIR=$tmp/run RECEIVED=$tmp/received DBUS_SESSION_BUS_ADDRESS=unix:path=$tmp/run/bus
mkdir -m 700 "$XDG_RUNTIME_DIR"
dbus-daemon --session --nofork --nopidfile --address="$DBUS_SESSION_BUS_ADDRESS" >"$tmp/bus" 2>&1 & kids+=($!)
"$python" "$here/mockwayland.py" "$XDG_RUNTIME_DIR/wayland-9" & kids+=($!)
until_ok 5 test -S "$XDG_RUNTIME_DIR/bus"; until_ok 5 test -S "$XDG_RUNTIME_DIR/wayland-9"
export WAYLAND_DISPLAY=wayland-9

portal= token=$OPENTALK_HOME/remote-desktop.token
# portal [HOW...]: a fresh desktop
desktop() {
  if [ -n "$portal" ]; then kill "$portal" 2>/dev/null; wait "$portal" 2>/dev/null; fi
  : >"$tmp/portal" # or the last one's "ready" is taken for this one's
  "$python" "$here/mockportal.py" "$@" >"$tmp/portal" 2>"$tmp/portal.err" & portal=$!; kids+=($portal)
  until_ok 10 grep -q '^ready$' "$tmp/portal" || { echo "no portal"; cat "$tmp/portal.err"; exit 1; }
  heard=0
}
user() { dbus-send --session --print-reply=literal --dest=org.freedesktop.portal.Desktop /org/freedesktop/portal/desktop org.test.User.Do "string:$1" | sed 's/^ *//'; }
mark_portal() { heard=$(wc -l <"$tmp/portal"); }
heard() { tail -n +$((heard + 1)) "$tmp/portal" | grep -Eq -- "$1"; }
# asks TITLE PATTERN: the portal was called like this, counted from the last mark_portal
asks() { if until_ok "${3:-4}" heard "$2"; then ok "$1"; else bad "$1" "no '$2' in: $(tail -n +$((heard + 1)) "$tmp/portal" | tr '\n' ';')"; fi; }

echo "== the hotkey"
desktop
drive
expect "finds the desktop" '^desktop .*Portal$'
asks "says who it is" '^register com.opentalk.OpenTalk$'
tell start Control+Super
expect "gets a key from the desktop" '^assigned Press Ctrl\+Alt\+Space$'; expect "starts" '^live$'
asks "wishes one with a main key" '^bind dictate .*preferred_trigger=CTRL\+ALT\+space$'
tell route; expect "knows it" '^route desktop Press Ctrl\+Alt\+Space$'
now; user press; expect "held" 'key .*Down'; silent "no release yet" 'key .*Up'; user release; expect "released" 'key .*Up'
now; user "keys Press F9"; expect "the user changed it in the system settings" '^assigned Press F9$'
tell capture; expect "recording one is not possible" '^capture cancelled$'

echo "== paste"
asks "asks for the keyboard, to be remembered" '^devices persist_mode=2 types=1$'
asks "is allowed" '^started$'; until_ok 3 test -s "$token"
is "the token is for this user only" "$(stat -c %a "$token")" 600
first=$(cat "$token")
tell prepare; mark_portal
tell paste 1 restore 'Hello Ünïcode 日本 '; expect "pastes" '^pasted 1 .*Pasted'
asks "presses Shift+Insert" '^shift\+insert$'; asks "the app gets the text" '^received Hello Ünïcode 日本 $'
asks "a passing text is marked" '^offered .*passwordManagerHint'
sleep .5; mark_portal; user "ask text/plain;charset=utf-8"; asks "the clipboard is back" '^received USER clipboard$'
tell read; expect "reads its own" '^read USER clipboard$'
user "copy newer ü"; sleep .1; tell read; expect "reads another app's" '^read newer ü$'
head -c 3000000 /dev/urandom >"$tmp/big"; user "copybig $tmp/big"; sleep .2
tell paste 2 restore 'big '; expect "over a large clipboard" '^pasted 2 .*Pasted' 6
sleep .5; mark_portal; user "ask application/x-test"; asks "it is asked for" '^received 3000000$'
if cmp -s "$tmp/big" "$RECEIVED"; then ok "3 MB are back, byte for byte"; else bad "3 MB are back"; fi
mark_portal; tell paste 3 restore 'x '; expect "pastes" '^pasted 3 .*Pasted'; user "copy later"; sleep .5; tell read; expect "what was copied after the paste stays" '^read later$'
mark_portal; tell paste 4 keep 'stays'; expect "without restoring" '^pasted 4 .*Pasted'; tell read; expect "the text stays" '^read stays$'

quit
echo "== the desktop ends the session, as it does when the screen is locked"
# In place of XWayland, which shares its clipboard with everybody else on GNOME.
xserver; until_ok 10 xclip -selection clipboard -i /dev/null
xclip_is() { [ "$(timeout 5 xclip -selection clipboard -o)" = "$1" ]; }
desktop; drive; asks "is allowed" '^started$'; until_ok 3 test -s "$token"; first=$(cat "$token"); sleep .1
mark_portal; user close; sleep .2
tell paste 5 restore 'x'; expect "words, and the text on the clipboard" '^pasted 5 .*CopiedOnly.*allow it to control the keyboard'
if until_ok 3 xclip_is x; then ok "the text is there"; else bad "the text is there"; fi
tell prepare; asks "comes back with the token" "restore_token=$first"; asks "without a question" '^started$'; sleep .1
tell paste 6 restore 'again '; expect "pastes again" '^pasted 6 .*Pasted'
quit
second=$(cat "$token"); if [ "$first" != "$second" ]; then ok "a token is used once"; else bad "a token is used once"; fi

echo "== the next start"
desktop ask; drive
asks "is silent with the token" "restore_token=$second"
tell paste 7 restore 'early'; expect "while the question is open" '^pasted 7 .*CopiedOnly.*answer your desktop' 6
tell start F9; expect "the hotkey does not wait for the answer" '^live$'
user allow; asks "allowed" '^started$'; sleep .1
tell paste 8 restore 'late '; expect "pastes" '^pasted 8 .*Pasted'
quit

echo "== the user says no"
desktop deny; drive; asks "is refused" '^start denied$'; sleep .1
tell paste 9 restore 'x'; expect "words instead of a paste" '^pasted 9 .*CopiedOnly.*restart OpenTalk and allow'
tell prepare; sleep .3; is "no second question" "$(grep -c denied "$tmp/portal")" 1
if [ -e "$token" ]; then bad "the token is gone"; else ok "the token is gone"; fi
quit

echo "== the portal ends while its question is open"
desktop ask; drive; tell start F9; expect "a hotkey" '^live$'
tell paste 21 restore 'x'; expect "the question is open" '^pasted 21 .*CopiedOnly.*answer your desktop'
now; kill "$portal"; expect "the hotkey is gone" '^lost The desktop took the hotkey back$'
tell paste 22 restore 'x'; expect "nothing to answer any more" '^pasted 22 .*CopiedOnly.*does not let OpenTalk paste'
now; desktop; expect "the portal starts again: so does the hotkey" '^assigned Press Ctrl\+Alt\+Space$'; expect "and it works" '^live$'
now; user press; expect "held" 'key .*Down'; user release; expect "released" 'key .*Up'
quit

echo "== a desktop that says nothing about what was copied before"
desktop quiet; drive; asks "is allowed" '^started$'; sleep .1
tell prepare; tell paste 23 restore 'first '; expect "pastes" '^pasted 23 .*Pasted'
sleep .5; mark_portal; user "ask text/plain;charset=utf-8"; asks "the clipboard is back" '^received USER clipboard$'
quit

echo "== a portal without a clipboard, and no other"
unset DISPLAY; desktop noclipboard; drive; asks "is allowed" '^started$'; sleep .1
tell paste 10 restore $'Aé\t日'; expect "types" '^pasted 10 .*Pasted'; is "every character" "$(user typed)" $'Aé\t日'
quit

echo "== no shortcut from the desktop"
desktop noshortcut; drive; tell start F9; expect "says so" '^lost The desktop gave OpenTalk no hotkey$'
tell route; expect "and how else" '^route command .*--toggle$'
mark_portal; tell hotkey F10; asks "another wish: the old session is given back" '^closed$'; asks "and the desktop is asked again" '^bind dictate .*F10$'; sleep .1
now; user "keys Press F9"; expect "until the user sets one" '^assigned Press F9$'; expect "then it works" '^live$'
quit
desktop oldshortcuts; drive; asks "is allowed" '^started$'; tell start F9; expect "a desktop that has none" '^live$'
tell route; expect "the command for its settings" '^route command .*--toggle$'
now; kill "$portal"; until_ok 3 gone "$portal"; sleep .3
tell paste 11 restore 'x'; expect "the portal is gone: words" '^pasted 11 .*CopiedOnly'
quit
if grep -Eq 'USER|Hello|newer' "$tmp/err"; then bad "no text in the log"; else ok "no text in the log"; fi

if command -v sway foot wtype wl-copy >/dev/null; then
  echo "== KDE: keys from the portal, the clipboard from the compositor"
  export WLR_BACKENDS=headless WLR_RENDERER=pixman WLR_LIBINPUT_NO_DEVICES=1; rm -f "$XDG_RUNTIME_DIR/wayland-9"
  printf 'xwayland disable\n' >"$tmp/config"; env -u WAYLAND_DISPLAY sway -c "$tmp/config" >"$tmp/sway" 2>&1 & kids+=($!)
  sock() { ls "$XDG_RUNTIME_DIR"/wayland-* 2>/dev/null | grep -v lock | head -n 1; }
  until_ok 10 eval '[ -n "$(sock)" ]'; WAYLAND_DISPLAY=$(basename "$(sock)"); sleep .5
  foot -T target sh -c "stty raw -echo; cat >> $tmp/typed" >"$tmp/foot" 2>&1 & kids+=($!)
  shown() { swaymsg -s "$(ls "$XDG_RUNTIME_DIR"/sway-ipc.*)" -t get_tree | grep -q '"target"'; }
  until_ok 10 shown; sleep .5 # until its shell reads
  printf 'USER Ω' | wl-copy; printf 'by mouse' | wl-copy -p; sleep .2
  desktop noclipboard wtype; LINPUT_DESKTOP=Portal drive; asks "is allowed" '^started$'; sleep .1
  tell paste 12 restore 'für KDE '; expect "pastes" '^pasted 12 .*Pasted'
  until_ok 3 eval '[ "$(cat "$tmp/typed")" = "für KDE " ]'; is "the app got it" "$(cat "$tmp/typed")" 'für KDE '
  sleep .4; is "the clipboard is back" "$(timeout 5 wl-paste -n)" 'USER Ω'
  is "the selected text is back" "$(timeout 5 wl-paste -n -p)" 'by mouse'
  quit
  echo "== wlroots with a portal that gives a key"
  drive; expect "finds the desktop" '^desktop .*Wlroots$'; tell start F9; expect "gets a key" '^assigned Press Ctrl\+Alt\+Space$'
  tell route; expect "knows it" '^route desktop Press Ctrl\+Alt\+Space$'
  now; user press; expect "held" 'key .*Down'
  now; kill "$portal"; expect "the portal ends: so does the dictation" 'key .*Interrupted'; expect "says so" '^lost The desktop took the hotkey back$'
  tell route; expect "and how else" '^route command .*--toggle$'
  quit
fi
