#!/bin/bash
# The whole program on a desktop of its own: Xvfb, openbox, PulseAudio with a null sink as the microphone, and the
# built-in mock provider. Dictates into xterm by hotkey, retries a failure, streams, changes a setting, quits, and looks
# after the speakers when the display dies. Nothing of the user's session is touched.
#
#   app/opentalk/test/desktop.sh <program> [folder for logs and pictures]
#
# Needs Xvfb, openbox, flock, xterm, xdotool, dbus-daemon, pulseaudio with pactl and paplay, ImageMagick and curl. DISPLAY_NO and
# PORT choose what others use already.
set -uo pipefail
exe=$(realpath "$1"); out=$(realpath -m "${2:-$(mktemp -d)}")
root=$(cd "$(dirname "$0")/../../.." && pwd)
D=${DISPLAY_NO:-97}; PORT=${PORT:-18631}
wav="$root/tests/fixtures/tts_fillers.wav"
rm -rf "$out"; mkdir -p "$out/run" "$out/home"; chmod 700 "$out/run"
unset WAYLAND_DISPLAY PULSE_SERVER
export DISPLAY=:$D XDG_RUNTIME_DIR=$out/run XDG_SESSION_TYPE=x11 DBUS_SESSION_BUS_ADDRESS=unix:path=$out/run/bus
export OPENTALK_HOME=$out/home OPENTALK_ALLOW_INJECTED=1 OPENTALK_LOG=debug OPENTALK_SECRET_OPENAI=k OPENTALK_SECRET_DEEPGRAM=k
export OPENTALK_STT_BASE_URL=http://127.0.0.1:$PORT/v1 OPENTALK_STT_WS_BASE_URL=ws://127.0.0.1:$PORT OPENTALK_LLM_BASE_URL=http://127.0.0.1:$PORT/v1
log=$OPENTALK_HOME/logs/daemon.log
pids=(); mock=; app=; failed=0
start() { "$@" >>"$out/$(basename "$1").log" 2>&1 & last=$!; pids+=("$last"); }
finish() { for p in $app $mock "${pids[@]}"; do kill "$p" 2>/dev/null; done; wait 2>/dev/null; }
trap finish EXIT
ok() { echo "ok      $*"; }
bad() { echo "FAILED  $*"; failed=1; }
check() { local what=$1; shift; if "$@"; then ok "$what"; else bad "$what"; fi; }
# A monitor of a sink does not count as a microphone, so there is a source of its own over it.
# until_ <tenths of a second> <command...>
until_() { local n=$1; shift; while ! "$@" 2>/dev/null; do n=$((n - 1)); [ "$n" -gt 0 ] || return 1; sleep 0.1; done; }
muted() { [ "$(pactl get-sink-mute speakers)" = "Mute: yes" ]; }
unmuted() { [ "$(pactl get-sink-mute speakers)" = "Mute: no" ]; }
phase() { "$exe" --bench phase 2>/dev/null | grep -q "\"$1\""; }
gone() { ! kill -0 "$app" 2>/dev/null; }
lines() { grep -c "$1" "$log" 2>/dev/null; }
picture() { import -window root "$out/$1.png"; }
mock() { [ -z "$mock" ] || { kill "$mock"; wait "$mock" 2>/dev/null; }; "$exe" --mock-stt --port "$PORT" "$@" >>"$out/mock.log" 2>&1 & mock=$!; until_ 50 curl -s -o /dev/null "http://127.0.0.1:$PORT/"; }
hotkey() { xdotool keydown Control_L keydown Super_L; sleep 0.05; xdotool keyup Super_L keyup Control_L; }
# The hotkey has to work 300 ms after the start.
app() { "$exe" "$@" >>"$out/app.out" 2>&1 & app=$!; sleep 0.3; "$exe" --bench wait-ready 10 >/dev/null || bad "the app gets ready"; }
# Speaks into the microphone between two presses of the hotkey.
dictate() {
  hotkey; until_ 30 phase recording || return 1
  paplay --device=voice "$wav"; [ $# -eq 0 ] || "$@"; hotkey
}
typed() { grep -q "$1" "$out/typed.txt"; }
settings() { cat >"$OPENTALK_HOME/config.json"; }

start Xvfb ":$D" -screen 0 1280x800x24
until_ 50 xdotool getdisplaygeometry >/dev/null || { echo "no display"; exit 1; }
start dbus-daemon --session "--address=$DBUS_SESSION_BUS_ADDRESS" --nofork
start openbox
start pulseaudio -n --daemonize=no --exit-idle-time=-1 -L module-native-protocol-unix -L "module-null-sink sink_name=speakers" -L "module-null-sink sink_name=voice"
until_ 50 pactl set-default-sink speakers; until_ 50 pactl load-module module-remap-source master=voice.monitor source_name=microphone >/dev/null; pactl set-default-source microphone
# Null sinks work in blocks of up to two seconds unless somebody asks for less.
start parec --latency-msec=5 -d microphone --raw /dev/null
mock --text "Um, so the quick brown fox jumps."
start xterm -geometry 90x12+20+20 -e "stty -icanon -echo; exec cat > '$out/typed.txt'"
xterm=$last
until_ 50 xdotool search --class xterm >/dev/null; sleep 0.5
xdotool search --class xterm windowfocus

echo '{"version":3,"stt":{"provider":"openai"}}' | settings
app --hidden
sed -n 's/^.*ready in/        ready in/p' "$log"
picture 1-idle
unmuted || bad "speakers start unmuted"
speaking() { until_ 20 muted && ok "speakers are muted while it listens" || bad "speakers are muted while it listens"; picture 2-recording; check "the pill shows" test "$(pill_colours 2-recording)" -gt 20; }
# The lower right corner of the empty desktop has one colour.
pill_colours() { convert "$out/$1.png" -crop 180x60+1090+740 -format %k info:; }
dictate speaking || bad "the hotkey starts a recording"
until_ 100 typed "quick brown fox jumps" && ok "the text arrives in xterm by hotkey" || bad "the text arrives in xterm by hotkey"
check "the speakers come back" until_ 30 unmuted
picture 3-pasted

mock --status 500
dictate; until_ 100 phase idle; sleep 0.7; picture 4-failed
[ "$(lines 'mock stt error')" -gt 0 ] || [ "$(lines ERROR)" -gt 0 ] || bad "the failure is in the log"
mock --text "Second try works."
"$exe" --retry
until_ 100 typed "Second try works" && ok "a failure is tried again" || bad "a failure is tried again"

"$exe" --settings preferences; until_ 50 xdotool search --name '^OpenTalk$' >/dev/null; sleep 1; picture 5-preferences
# Without a graphics driver the pill is a window of that name too, and a small one.
for win in $(xdotool search --onlyvisible --name '^OpenTalk$'); do
  eval "$(xdotool getwindowgeometry --shell "$win")"; [ "$HEIGHT" -lt 300 ] || break
done
check "the popup opens" test "${HEIGHT:-0}" -ge 300
before=$(cat "$OPENTALK_HOME/config.json")
# The switch of the first line that has one.
for y in $(seq $((Y + 70)) 12 $((Y + HEIGHT - 10))); do
  xdotool mousemove $((X + WIDTH - 40)) "$y" click 1; sleep 0.4
  [ "$(cat "$OPENTALK_HOME/config.json")" != "$before" ] && break
done
picture 6-changed
diff <(echo "$before") "$OPENTALK_HOME/config.json" | sed 's/^/        /' | cut -c1-200 | head -8
check "a click changes that setting on disk" grep -q '"audio_cues": false' "$OPENTALK_HOME/config.json"
"$exe" --quit; check "it quits" until_ 60 gone; wait "$app"; check "with code 0" test $? -eq 0
check "the speakers are on after it" unmuted

mock --text "Um, a live dictation of the fox."
echo '{"version":3,"stt":{"provider":"deepgram","prefer_streaming":true}}' | settings
app --hidden
xdotool windowfocus "$(xdotool search --class xterm | tail -1)"
dictate; until_ 100 typed "live dictation of the fox" && ok "a live dictation arrives" || bad "a live dictation arrives"
# The text would be the same if the whole recording had been sent at the end.
check "and it was streamed" until_ 20 grep -q "latency .*streamed=1 provider=deepgram" "$log"

hotkey; until_ 30 phase recording; until_ 20 muted || bad "muted again"
"$exe" --quit; check "it quits during a recording" until_ 60 gone
check "and the speakers are on" unmuted

app --hidden
hotkey; until_ 30 phase recording; until_ 20 muted || bad "muted once more"
kill -9 "${pids[0]}"
check "without its display it ends" until_ 100 gone; wait "$app"; check "with code 1" test $? -eq 1
check "and the speakers are on again" unmuted
free() { [ ! -e "$OPENTALK_HOME/daemon.sock" ] && flock -n "$OPENTALK_HOME/daemon.lock" true; }
check "no lock is left" free
timeout 5 "$exe" >"$out/none.out" 2>&1; check "without a display it ends with code 1" test $? -eq 1
check "says why" grep -q "OpenTalk cannot show its windows: " "$out/none.out"
check "and leaves no lock" free

grep -iE "warn|error" "$log" | sed 's/^/        /' | head -20
[ "$failed" -eq 0 ] && echo "all well; logs and pictures in $out"
exit "$failed"
