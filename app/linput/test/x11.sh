#!/bin/bash
# Hotkey, front window and paste on X11: Xvfb with openbox. xdotool's keys are synthetic; the listener
# takes those like real ones.   app/linput/test/x11.sh
. "$(dirname "$0")/lib.sh"
need Xvfb openbox xterm zenity xdotool xclip setxkbmap python3 mkfifo
unset WAYLAND_DISPLAY XDG_SESSION_TYPE DBUS_SESSION_BUS_ADDRESS
build
xserver
openbox >"$tmp/openbox" 2>&1 & kids+=($!)
sleep .5
xterm -T target -e "stty raw -echo; cat >> $tmp/typed" 2>/dev/null & kids+=($!)
until_ok 10 xdotool search --name '^target$'
front() { xdotool search --name "^$1\$" windowactivate --sync; }
front target
typed() { cat "$tmp/typed"; }
typed_is() { [ "$(typed)" = "$1" ]; }
clip() { timeout 5 xclip -selection clipboard -o "$@"; }
clip_is() { [ "$(clip)" = "$1" ]; }

drive
expect "finds the desktop" '^desktop .*X11$'
tell start Control+Super
expect "starts" '^live$'
tell route; expect "sees the keys itself" '^route direct$'
tell front; expect "knows program and class of the window" '^is front class=XTerm exe=xterm$'

echo "== the hotkey"
now; xdotool keydown ctrl keydown super; expect "two modifiers held" 'key .*Down'
silent "no release yet" 'key .*Up'
xdotool keyup super keyup ctrl; expect "and released" 'key .*Up'
now; xdotool keydown super keydown ctrl; expect "the other order" 'key .*Down'
xdotool keyup ctrl keyup super; expect "and released" 'key .*Up'
now; xdotool keydown ctrl keydown super key e keyup super keyup ctrl; expect "another key makes it somebody else's shortcut" 'key .*Interrupted'
: >"$tmp/typed"
tell hotkey Control+Alt+Space; sleep .2
xdotool keydown ctrl keydown alt keydown space; expect "Ctrl+Alt+Space held" 'key .*Down'
xdotool keyup space keyup alt keyup ctrl; expect "and released" 'key .*Up'
xdotool type ab; until_ok 3 typed_is ab; is "the key was kept from the app" "$(typed)" ab
: >"$tmp/typed"
tell hotkey F9; sleep .2
xdotool key Num_Lock; xdotool keydown F9; expect "F9 with NumLock on" 'key .*Down'
xdotool keyup F9; expect "and released" 'key .*Up'; xdotool key Num_Lock
xdotool type c; until_ok 3 typed_is c; is "F9 was kept from the app" "$(typed)" c
: >"$tmp/typed"; xdotool keydown F9; tell esc on; sleep .7; tell esc off; sleep .3; xdotool keyup F9
is "also while Esc comes and goes during a hold" "$(typed)" ""
# The release may come while the listener asks for the window in front.
lag=$(python3 "$here/xtool.py" taps F9 80 "$tmp/out")
if [ "$lag" -lt 200 ]; then ok "every release is heard at once"; else bad "every release is heard at once" "one took $lag ms"; fi

echo "== the desktop's menu"
tell hotkey Control+Super; python3 "$here/xtool.py" menu >"$tmp/menu" & menu=$!; kids+=($menu); sleep .5
menus() { grep -c menu "$tmp/menu"; }
combo() { xdotool keydown ctrl keydown super; sleep .1; xdotool keyup super; sleep .1; xdotool keyup ctrl; sleep .3; }
xdotool key super; sleep .3; is "Super alone opens it" "$(menus)" 1
combo; is "the hotkey does not" "$(menus)" 1
tell mask off; combo; is "unless the user wants that" "$(menus)" 2
tell mask on; kill $menu; wait $menu 2>/dev/null; tell hotkey F9; sleep .2

echo "== another program holds the key"
python3 "$here/xtool.py" grab F8 & holder=$!; kids+=($holder); sleep .5
tell hotkey F8; expect "says that apps get the key too" '^not swallowed$'
now; xdotool keydown F8; expect "and the hotkey works" 'key .*Down'; xdotool keyup F8
kill $holder; wait $holder 2>/dev/null
tell hotkey F9; silent "a free key brings no such warning" 'not swallowed'

echo "== Esc"
: >"$tmp/typed"
now; xdotool key Escape; silent "not ours before a dictation" 'key'
is "the app gets it" "$(typed | od -An -tx1 | tr -d ' ')" 1b
: >"$tmp/typed"
tell esc on; sleep .2; xdotool key Escape; expect "ours during a dictation" 'key .*Escape'
is "the app does not get it" "$(typed)" ""
tell esc off; sleep .2; xdotool key Escape; until_ok 3 test -s "$tmp/typed"
is "the app gets it again" "$(typed | od -An -tx1 | tr -d ' ')" 1b

echo "== recording a hotkey"
: >"$tmp/typed"
tell capture; sleep .2; xdotool keydown ctrl keydown super; expect "shows the keys held" '^capturing .*Control'
xdotool keyup super keyup ctrl; expect "two modifiers" '^captured .*Control.*Super$|^captured .*Super.*Control$'
tell capture; sleep .2; xdotool keydown ctrl keydown shift keydown k; sleep .1; xdotool keyup k keyup shift keyup ctrl
expect "a combination" '^captured .*K$'
is "none of it reached the app" "$(typed)" ""
tell capture; sleep .2; xdotool key Escape; expect "Esc ends it" '^capture cancelled$'
tell endcapture; sleep .2; xdotool key F9; expect "the hotkey works again" 'key .*Down'

echo "== another keyboard layout"
tell hotkey Control+Alt+Z; sleep .2
setxkbmap de; sleep .5
now; xdotool keydown ctrl keydown alt keydown z; expect "Z is found where it is now" 'key .*Down'; xdotool keyup z keyup alt keyup ctrl
setxkbmap fr; sleep .5; tell hotkey Control+6; sleep .2
now; xdotool keydown ctrl keydown 15; expect "a digit that needs Shift is found" 'key .*Down'; xdotool keyup 15 keyup ctrl
setxkbmap us,ru; sleep .5; python3 "$here/xtool.py" group 1; tell hotkey Control+Alt+Z; sleep .3; : >"$tmp/typed"
now; xdotool keydown 37 keydown 64 keydown 52; expect "Z while another alphabet is on" 'key .*Down'; xdotool keyup 52 keyup 64 keyup 37
sleep .2; is "and it is kept from the app" "$(typed)" ""
python3 "$here/xtool.py" group 0; setxkbmap us; sleep .5; : >"$tmp/typed"

echo "== windows"
now
zenity --entry --title=entry --text=x >"$tmp/entry" 2>/dev/null & kids+=($!)
until_ok 10 xdotool search --name '^entry$'; front entry
expect "tells about another window" '^front class=[Zz]enity exe=zenity$'
now; front target; expect "and back" '^front class=XTerm exe=xterm$'

echo "== paste"
printf 'USER Ωmega' | xclip -selection clipboard -i
printf 'selected' | xclip -selection primary -i
sleep .2; tell prepare
tell paste 1 restore 'Hello Ünïcode 日本 '; expect "xterm" '^pasted 1 .*Pasted'
until_ok 3 typed_is 'Hello Ünïcode 日本 '; is "xterm got it" "$(typed)" 'Hello Ünïcode 日本 '
until_ok 3 clip_is 'USER Ωmega'; is "the clipboard is back" "$(clip)" 'USER Ωmega'
is "the selected text is back" "$(timeout 5 xclip -selection primary -o)" selected
: >"$tmp/typed"
tell paste 2 restore 'one '; tell paste 3 restore 'two '; expect "two in a row" '^pasted 3 .*Pasted' 6
until_ok 3 typed_is 'one two '; is "both arrive in order" "$(typed)" 'one two '
until_ok 3 clip_is 'USER Ωmega'; is "the first clipboard is back" "$(clip)" 'USER Ωmega'
front entry; sleep .2
tell paste 4 restore 'into GTK é'; expect "a GTK entry" '^pasted 4 .*Pasted'
until_ok 3 clip_is 'USER Ωmega'; is "the clipboard is back" "$(clip)" 'USER Ωmega'
xdotool key Return; until_ok 3 test -s "$tmp/entry"; is "the entry got it" "$(cat "$tmp/entry")" 'into GTK é'
front target; sleep .2; : >"$tmp/typed"
tell aim; zenity --entry --title=between --text=x >"$tmp/between" 2>/dev/null & kids+=($!)
until_ok 10 xdotool search --name '^between$'; front between; sleep .2
tell paste 15 restore 'home '; expect "after the user went to another window" '^pasted 15 .*Pasted'
until_ok 3 typed_is 'home '; is "the text goes where the dictation began" "$(typed)" 'home '; tell "aim off"
front between; xdotool key Escape; front target; sleep .2; : >"$tmp/typed"
now; silent "our own keys are not the hotkey" 'key'
tell hotkey Control+Shift; sleep .2; now; zenity --entry --title=entry2 --text=x >"$tmp/entry2" 2>/dev/null & kids+=($!)
until_ok 10 xdotool search --name '^entry2$'; front entry2; sleep .2
tell hotkey Control; sleep .2; tell paste 5 restore 'own keys'; expect "with Ctrl as the hotkey" '^pasted 5 .*Pasted'
if said 'key '; then bad "Ctrl of our Ctrl+V is not the hotkey" "$(since | tr '\n' ';')"; else ok "Ctrl of our Ctrl+V is not the hotkey"; fi
now; xdotool keydown ctrl; expect "a real Ctrl is" 'key .*Down'; xdotool keyup ctrl
tell hotkey F9; xdotool key Return; front target; sleep .2; : >"$tmp/typed"

echo "== a large clipboard that is no text"
head -c 3000000 /dev/urandom >"$tmp/big"
xclip -selection clipboard -t application/x-test -i "$tmp/big"; sleep .2; tell prepare
tell paste 6 restore 'big '; expect "pastes" '^pasted 6 .*Pasted' 8
sleep .6; clip -t application/x-test >"$tmp/back"
if cmp -s "$tmp/big" "$tmp/back"; then ok "3 MB are back, byte for byte"; else bad "3 MB are back" "$(wc -c <"$tmp/back") bytes"; fi

echo "== the clipboard belongs to the user"
tell paste 7 restore 'x '; expect "pastes" '^pasted 7 .*Pasted'
printf 'newer' | xclip -selection clipboard -i; sleep .8; is "what was copied after the paste stays" "$(clip)" newer
tell paste 8 keep 'stays '; expect "without restoring" '^pasted 8 .*Pasted'; is "the text stays" "$(clip)" 'stays '
if clip -t TARGETS | grep -q passwordManager; then bad "a text that stays is no secret"; else ok "a text that stays is no secret"; fi
printf 'kept' | xclip -selection clipboard -i; : >"$tmp/typed"
xdotool keydown shift; tell paste 9 restore 'late '; sleep .2; echo "cancel 9" >&3; expect "taken back while a key is held" '^pasted 9 .*Cancelled'
xdotool keyup shift; is "the clipboard is as before" "$(clip)" kept; is "nothing was typed" "$(typed)" ""
xdotool keydown shift; tell paste 10 restore 'held '; expect "a key held for too long" '^pasted 10 .*Release the hotkey' 5
xdotool keyup shift; is "leaves the text" "$(clip)" 'held '
python3 "$here/xtool.py" window deaf & kids+=($!); until_ok 5 xdotool search --name '^deaf$'; front deaf; sleep .2
tell paste 11 restore 'nobody '; expect "an app that takes no text" '^pasted 11 .*NoTextField' 6
is "leaves the text" "$(clip)" 'nobody '
tell copy 'by the button'; expect "copy" '^copied true'; is "arrives" "$(clip)" 'by the button'
printf 'read me ü' | xclip -selection clipboard -i; sleep .2; tell read; expect "read" '^read read me ü$'
python3 "$here/xtool.py" drip & drip=$!; kids+=($drip); sleep .4
tell paste 16 restore 'x'; expect "a program that never gets to the end of its data" '^pasted 16 .*ClipboardPreserved' 7
kill $drip; wait $drip 2>/dev/null

echo "== quitting"
python3 "$here/xtool.py" manager & kids+=($!); sleep .5
tell paste 17 restore 'under way '; sleep .2; from=$(ms); tell finish; expect "while an app is slow to take a text" '^finished$'
if [ $(($(ms) - from)) -lt 1000 ]; then ok "it does not wait long"; else bad "it does not wait long" "$(($(ms) - from)) ms"; fi
tell paste 18 restore 'too late'; expect "nothing is pasted any more" '^pasted 18 .*Cancelled'
tell copy 'survives'; expect "copy" '^copied true'
tell finish; expect "hands the clipboard over" '^finished$'
quit
until_ok 3 clip_is survives; is "the clipboard survives us" "$(clip)" survives

echo "== without an X server"
drive; expect "starts again" '^desktop .*X11$'; tell start F9; expect "listens" '^live$'
now; kill $server; expect "says that the connection is gone" '^lost The connection to the X server was lost$'
tell hotkey F8; expect "another hotkey does not help" '^lost The connection to the X server was lost$'
tell paste 12 restore 'x'; expect "a paste ends with words" '^pasted 12 .*CopiedOnly'
tell copy x; expect "a copy too" '^copied false$'
quit
xserver -extension XTEST
drive; expect "a server without XTEST" '^desktop .*X11$'
tell paste 14 restore 'by hand'; expect "words" '^pasted 14 .*CopiedOnly.*does not let OpenTalk paste'
until_ok 3 clip_is 'by hand'; is "the text is there" "$(clip)" 'by hand'
quit
unset DISPLAY; drive; expect "no desktop at all" '^desktop .*Bare$'; tell start F9; expect "lives" '^live$'
tell route; expect "a command for the system settings" '^route command .*--toggle$'
tell paste 13 restore x; expect "a paste ends with words" '^pasted 13 .*CopiedOnly'
quit
if grep -Eq 'USER|Hello|survives' "$tmp/err"; then bad "no text in the log"; else ok "no text in the log"; fi
