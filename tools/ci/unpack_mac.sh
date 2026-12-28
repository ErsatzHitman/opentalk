#!/bin/bash
# Takes OpenTalk.app out of the disk image, as a user does by dragging it, for the tests of the finished package.
#
#   tools/ci/unpack_mac.sh OpenTalk.dmg OUT.app      OpenTalk.dmg.sha256 lies beside the image
set -euo pipefail
dmg=$1 out=$2
[ ! -e "$out" ] || { echo "$out is there already" >&2; exit 1; }
(cd "$(dirname "$dmg")" && shasum -a 256 -c "$(basename "$dmg").sha256")
mount=$(mktemp -d "${TMPDIR:-/tmp}/opentalk-dmg.XXXXXX")
# With force when something looks into it, such as Spotlight: an image that stays open cannot be opened elsewhere
trap 'hdiutil detach -quiet "$mount" || hdiutil detach -quiet -force "$mount" || true' EXIT
hdiutil attach -quiet -nobrowse -readonly -mountpoint "$mount" "$dmg"
ditto "$mount/OpenTalk.app" "$out"
echo "unpacked $dmg to $out"
