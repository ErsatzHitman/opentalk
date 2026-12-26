#!/bin/bash
# Makes a GitHub macOS runner fit for the desktop tests and the screenshots. Not for your own Mac.
#
# - The runner images turn Reduce Transparency and Reduce Motion on: glass would be drawn opaque and
#   animations skipped.
# - BlackHole is a loopback sound device: what a test plays into it can be recorded again.
set -euo pipefail
defaults write com.apple.universalaccess reduceTransparency -bool false
defaults write com.apple.universalaccess reduceMotion -bool false
killall cfprefsd || true
reduced="$(osascript -l JavaScript -e 'ObjC.import("AppKit"); const w = $.NSWorkspace.sharedWorkspace; w.accessibilityDisplayShouldReduceTransparency || w.accessibilityDisplayShouldReduceMotion')"
[ "$reduced" = false ] || echo "::warning::Reduce Transparency or Reduce Motion is still on; the screenshots will show no real glass"

if [ "${1:-}" = --loopback ]; then
  HOMEBREW_NO_AUTO_UPDATE=1 brew install --cask blackhole-2ch
  sudo killall coreaudiod # loads the new driver
  for _ in $(seq 20); do
    if system_profiler SPAudioDataType | grep "BlackHole 2ch" >/dev/null; then exit 0; fi
    sleep 1
  done
  echo "BlackHole 2ch did not appear" >&2
  system_profiler SPAudioDataType >&2
  exit 1
fi
