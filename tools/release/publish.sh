#!/bin/bash
# Publishes the files in DIR as a GitHub release. Called by the release workflow; needs GH_TOKEN and GitHub's variables.
#
#   tools/release/publish.sh plan     what this run will publish, and whether it may; touches nothing
#   tools/release/publish.sh DIR      does it
#
# tools/release/channel holds one word:
#   next     The rolling release "latest" still offers the Rust app and is never touched. A push to main publishes
#            nothing, "Run workflow" replaces the rolling pre-release "next", and a tag is refused.
#   latest   A push to main or "Run workflow" replaces "latest". A tag v* makes a normal release, with the notes in
#            docs/releases/<tag>.md when that file exists. Both need the last release of the Rust app (its tag is in
#            tools/release/last_rust, how it is made in LAST_RUST.md): its disk image is the only one for macOS 13
#            and 14, and with the first build here it leaves "latest".
#
# A rolling release is changed in place and never deleted, so that files someone added by hand (OpenTalk.apk) cannot get
# lost, whatever fails here and whenever. A run that ended half-way is repaired by the next one.
set -euo pipefail
cd "$(dirname "$0")/../.."
. tools/native/config.sh
stop() { echo "$*" >&2; exit 1; }

# Without these there is no release. The others are added when their job made them.
required=(OpenTalk-windows-x64.zip OpenTalk.dmg OpenTalk-linux-x86_64.tar.gz OpenTalk-x86_64.AppImage)
optional=(OpenTalk-linux-aarch64.tar.gz OpenTalk-aarch64.AppImage)
# Made by the Rust app's releases. Without this list they would look added by hand and be offered for ever.
retired=(opentalk.exe)

channel=$(tr -d '[:space:]' < tools/release/channel)
last_rust=$(tr -d '[:space:]' < tools/release/last_rust)

# --- what this run publishes: none, next, latest or a tag ---
case "$channel" in next|latest) ;; *) stop "tools/release/channel says '$channel'; it must be next or latest" ;; esac
if [[ "$GITHUB_REF" == refs/tags/* ]]; then
  target=${GITHUB_REF#refs/tags/}
  [ "$channel" = latest ] || stop "The tag $target is refused while tools/release/channel says next. $last_rust, the last release of the Rust app, is made from an older commit: see tools/release/LAST_RUST.md."
  [ "$target" = "v$(app_version)" ] || stop "The tag $target does not fit the app, whose version is $(app_version) ($APP_MANIFEST)."
elif [ "$channel" = latest ]; then target=latest
elif [ "$GITHUB_EVENT_NAME" = workflow_dispatch ]; then target=next
else target=none
fi

rust_release="https://github.com/$GITHUB_REPOSITORY/releases/tag/$last_rust"
if [ "$target" != none ] && [ "$target" != next ]; then
  why="so nothing is published: macOS 13 and 14 would lose their only download. See tools/release/LAST_RUST.md."
  # shellcheck disable=SC2016 # jq's language
  found=$(gh release view "$last_rust" --json isDraft,assets --jq '(if .isDraft then "draft" else empty end), (.assets[] | select(.state == "uploaded" and .size > 0) | .name)') \
    || stop "The last release of the Rust app, $last_rust, was not found, $why"
  if grep -qx draft <<< "$found"; then stop "The last release of the Rust app, $last_rust, is only a draft, $why"; fi
  for f in opentalk.exe OpenTalk.dmg; do
    grep -qxF "$f" <<< "$found" || stop "The last release of the Rust app, $last_rust, does not hold $f, $why"
  done
fi

if [ "$1" = plan ]; then
  echo "channel $channel: this run publishes $target"
  [ -z "${GITHUB_OUTPUT:-}" ] || echo "target=$target" >> "$GITHUB_OUTPUT"
  exit
fi
[ "$target" != none ] || stop "This run publishes nothing: the channel is next and nobody asked for a preview."

# --- the files ---
dist=$1
for f in "${required[@]}"; do [ -s "$dist/$f" ] || stop "$f is missing"; done
files=()
for f in "${required[@]}" "${optional[@]}"; do
  [ -e "$dist/$f" ] || continue
  (cd "$dist" && sha256sum -c "$f.sha256")
  files+=("$dist/$f" "$dist/$f.sha256")
done

if [ "$target" != next ] && [ "$target" != latest ]; then
  notes="docs/releases/$target.md"
  if [[ -f "$notes" ]]; then set -- --notes-file "$notes"; else set -- --generate-notes; fi
  gh release create "$target" "${files[@]}" --title "OpenTalk $target" --latest "$@"
  exit
fi

# --- a rolling pre-release ---
# Ours: made by this workflow now or earlier. An optional file that was not built this time goes, because it belongs to an
# older commit.
ours() {
  local f
  for f in "${required[@]}" "${optional[@]}" "${retired[@]}"; do
    if [ "$1" = "$f" ] || [ "$1" = "$f.sha256" ]; then return 0; fi
  done
  return 1
}

notes="Windows 10 or later: OpenTalk-windows-x64.zip, unpack it and start opentalk.exe. macOS 15 or later: OpenTalk.dmg. Linux: OpenTalk-linux-x86_64.tar.gz with install.sh, or the AppImage. Windows and macOS may warn on the first start; the README explains what to click."
if [ "$target" = next ]; then
  title="Preview of the next version"
  notes="A preview of OpenTalk $(app_version), built from ${GITHUB_SHA::7}. It is not finished; for everyday use take the latest release. $notes"
else
  title="Latest build (main)"
  notes="Built from ${GITHUB_SHA::7} on main. $notes macOS 13 and 14: OpenTalk $last_rust, $rust_release."
fi
# Three tries
again() { local try; for try in 1 2 3; do "$@" && return; echo "failed, attempt $try: gh ${*:2:3}" >&2; sleep $((try * ${RETRY_SECONDS:-20})); done; return 1; }

if ! there=$(gh release view "$target" --json assets --jq '.assets[].name' 2>&1); then
  # Any other answer, a network that is down say, does not mean that there is none
  grep -qF "release not found" <<< "$there" || stop "GitHub does not say what the release $target holds, so it is left alone: $there"
  again gh release create "$target" "${files[@]}" --prerelease --latest=false --target "$GITHUB_SHA" --title "$title" --notes "$notes" \
    || stop "The release $target could not be created."
  exit
fi

kept=() stale=()
while IFS= read -r f; do
  [ -n "$f" ] || continue
  if ! ours "$f"; then kept+=("$f"); elif [ ! -e "$dist/$f" ]; then stale+=("$f"); fi
done <<< "$there"
[ ${#kept[@]} = 0 ] || notes+=" Not built from this commit, added by hand: ${kept[*]}."
# The new files first: until they are there, the old ones that they do not replace stay
again gh release upload "$target" "${files[@]}" --clobber || stop "The files could not be uploaded to the release $target. Run this again: it may hold some of the new ones already."
for f in ${stale[@]+"${stale[@]}"}; do again gh release delete-asset "$target" "$f" --yes || stop "$f, which this version no longer has, could not be taken from the release $target."; done
# The files are what counts; a tag at the commit before is no reason to fail
again gh api --silent --method PATCH "repos/$GITHUB_REPOSITORY/git/refs/tags/$target" -f "sha=$GITHUB_SHA" -F force=true \
  || echo "the tag $target could not be moved to this commit" >&2
again gh release edit "$target" --prerelease --latest=false --title "$title" --notes "$notes" || stop "The files of the release $target are new, but its text is not."
