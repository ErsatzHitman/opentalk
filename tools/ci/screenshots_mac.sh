#!/bin/bash
# Screenshots of the pill and the popup on a real macOS desktop, over a colourful desktop picture, in
# light and dark mode. Uses the demo commands `--pill-demo <state> <seconds>` and
# `--popup-demo <route> <seconds>`. Whole-screen pictures, because the system draws glass only there.
#
#   tools/ci/screenshots_mac.sh [executable] [output folder]
#
# PILL_STATES and POPUP_ROUTES (space separated) replace the lists below. The desktop picture and the
# light/dark setting are put back at the end.
set -euo pipefail
cd "$(dirname "$0")/../.."
exe="${1:-build/macos/OpenTalk.app/Contents/MacOS/OpenTalk}"
out="${2:-build/screenshots}"
pill_states="${PILL_STATES:-idle tooltip recording thinking cancel copied error}"
popup_routes="${POPUP_ROUTES:-home setup settings settings:preferences settings:hotkeys settings:stt stt:cloud stt:local settings:cleanup settings:privacy settings:about history dictionary snippets}"
mkdir -p "$out"
home="$(mktemp -d)"
export OPENTALK_HOME="$home"

desktop_picture() { # prints the picture; with an argument, sets it on every screen
  osascript -l JavaScript - "$@" <<'JS'
ObjC.import("AppKit");
function run(argv) {
  const ws = $.NSWorkspace.sharedWorkspace, screens = $.NSScreen.screens;
  if (argv.length === 0) return ws.desktopImageURLForScreen(screens.objectAtIndex(0)).path.js;
  for (let i = 0; i < screens.count; i++) {
    if (!ws.setDesktopImageURLForScreenOptionsError($.NSURL.fileURLWithPath(argv[0]), screens.objectAtIndex(i), $({}), null)) {
      throw new Error("cannot set the desktop picture " + argv[0]);
    }
  }
}
JS
}

# A newly started app reads the light/dark setting from the defaults.
appearance() {
  if [ "$1" = dark ]; then defaults write -g AppleInterfaceStyle Dark; else defaults delete -g AppleInterfaceStyle 2>/dev/null || true; fi
}

old_picture="$(desktop_picture || true)"
old_appearance=light
if [ "$(defaults read -g AppleInterfaceStyle 2>/dev/null || true)" = Dark ]; then old_appearance=dark; fi
restore() {
  appearance "$old_appearance"
  if [ -n "$old_picture" ]; then desktop_picture "$old_picture" || true; fi
  rm -rf "$home"
}
trap restore EXIT

failed=0
shoot() { # file, command and argument of the demo
  local file="$out/$1.png" pid
  shift
  # alarm: ends a demo that hangs.
  perl -e 'alarm shift; exec @ARGV or die' 20 "$exe" "$@" 3 &
  pid=$!
  sleep 1.8
  screencapture -x "$file"
  if ! wait "$pid"; then
    echo "FAILED: $exe $* 3" >&2
    failed=1
  fi
}

for mode in light dark; do
  appearance "$mode"
  for picture in gradient busy-text; do
    desktop_picture "$PWD/tests/fixtures/pill_backdrops/$picture.png"
    sleep 1
    for s in $pill_states; do shoot "pill-$s-$picture-$mode" --pill-demo "$s"; done
  done
  desktop_picture "$PWD/tests/fixtures/pill_backdrops/gradient.png"
  sleep 1
  for r in $popup_routes; do shoot "popup-${r//:/-}-$mode" --popup-demo "$r"; done
done
echo "$(find "$out" -name '*.png' | wc -l | tr -d ' ') screenshots in $out"
exit "$failed"
