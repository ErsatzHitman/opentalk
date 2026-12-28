#!/bin/bash
# Tests publish.sh against fake/gh: what each channel publishes, what it never touches, and when it stops.
#   tools/release/test_publish.sh
set -euo pipefail
cd "$(dirname "$0")/../.."
. tools/native/config.sh
real=$PWD root=$(mktemp -d); trap 'rm -rf "$root"' EXIT
export PATH="$PWD/tools/release/fake:$PATH" RETRY_SECONDS=0 FAKE_FAIL='' FAKE_GITHUB RUNNER_TEMP
export GITHUB_REPOSITORY=owner/repo GITHUB_SHA=0123456789abcdef0123456789abcdef01234567
unset GITHUB_OUTPUT
failed=0 cases=0 name=''
wrong() { echo "FAILED: $name: $*" >&2; failed=1; }

files() { # DIR FILE...: with their hashes
  local d=$1 f; shift; mkdir -p "$d"
  for f in "$@"; do echo "$d $f" > "$d/$f"; done
  write_sums "$d" "$@"
}
# A folder of its own with a copy of what publish.sh reads, so that the channel can be set; GitHub as it is before
# the first release of this app; and new packages
start() { # NAME CHANNEL
  name=$1; cases=$((cases + 1))
  tmp=$(mktemp -d "$root/case.XXXXXX"); FAKE_GITHUB=$tmp/github RUNNER_TEMP=$tmp/runner
  mkdir -p "$tmp/repo/tools/release" "$tmp/repo/tools/native" "$tmp/repo/$(dirname "$APP_MANIFEST")" "$tmp/repo/docs/releases" "$RUNNER_TEMP" "$FAKE_GITHUB"
  cp "$real/tools/native/config.sh" "$tmp/repo/tools/native/"
  cp "$real/tools/release/publish.sh" "$real/tools/release/last_rust" "$tmp/repo/tools/release/"
  cp "$real/$APP_MANIFEST" "$tmp/repo/$APP_MANIFEST"
  echo "$2" > "$tmp/repo/tools/release/channel"; last=$(cat "$tmp/repo/tools/release/last_rust")
  files "$FAKE_GITHUB/latest/assets" opentalk.exe OpenTalk.dmg; echo apk > "$FAKE_GITHUB/latest/assets/OpenTalk.apk"
  files "$FAKE_GITHUB/$last/assets" opentalk.exe OpenTalk.dmg
  files "$tmp/dist" OpenTalk-windows-x64.zip OpenTalk.dmg OpenTalk-linux-x86_64.tar.gz OpenTalk-x86_64.AppImage
  cp -R "$FAKE_GITHUB/latest" "$tmp/latest-before"
}
publish() { # EVENT REF ARG: leaves the exit code in rc and what was said in $tmp/said
  rc=0; (cd "$tmp/repo" && GITHUB_EVENT_NAME=$1 GITHUB_REF=$2 tools/release/publish.sh "$3") > "$tmp/said" 2>&1 || rc=$?
}
passes() { [ $rc = 0 ] || { wrong "exit code $rc"; cat "$tmp/said"; }; }
stops() { [ $rc != 0 ] || wrong "did not stop"; grep -qF -- "$1" "$tmp/said" || { wrong "did not say '$1'"; cat "$tmp/said"; }; }
says() { grep -qF -- "$1" "$tmp/said" || { wrong "did not say '$1'"; cat "$tmp/said"; }; }
latest_untouched() { diff -r "$tmp/latest-before" "$FAKE_GITHUB/latest" >/dev/null || wrong "latest was changed"; }
calls() { # what was changed on GitHub, in order; nothing without an argument
  local got=''; [ ! -e "$FAKE_GITHUB/.calls" ] || got=$(tr '\n' ',' < "$FAKE_GITHUB/.calls")
  [ "$got" = "${1:-}" ] || wrong "calls: $got"
}
holds() { # TAG FILE...: exactly these
  local tag=$1 got want; shift
  got=$(cd "$FAKE_GITHUB/$tag/assets" && printf '%s\n' * | sort); want=$(printf '%s\n' "$@" | sort)
  [ "$got" = "$want" ] || wrong "$tag holds: ${got//$'\n'/ }"
}
apk_stays() { [ "$(cat "$FAKE_GITHUB/latest/assets/OpenTalk.apk")" = apk ] || wrong "the apk is lost"; }
at_commit() { [ "$(cat "$FAKE_GITHUB/$1/commit")" = "$GITHUB_SHA" ] || wrong "the tag $1 was not moved"; }
option() { grep -qF -- "$2" "$FAKE_GITHUB/$1/options" || { wrong "$1 lacks the option $2"; cat "$FAKE_GITHUB/$1/options"; }; }
new=(OpenTalk-windows-x64.zip OpenTalk-windows-x64.zip.sha256 OpenTalk.dmg OpenTalk.dmg.sha256
  OpenTalk-linux-x86_64.tar.gz OpenTalk-linux-x86_64.tar.gz.sha256 OpenTalk-x86_64.AppImage OpenTalk-x86_64.AppImage.sha256)
main=refs/heads/main version=v$(app_version)

# --- channel next ---
start "next, push to main" next
publish push $main plan; passes; says "publishes none"
publish push $main "$tmp/dist"; stops "publishes nothing"; calls; latest_untouched

start "next, run by hand, first time" next
GITHUB_OUTPUT="$tmp/output" publish workflow_dispatch $main plan; passes; calls
[ "$(cat "$tmp/output")" = target=next ] || wrong "output: $(cat "$tmp/output")"
publish workflow_dispatch $main "$tmp/dist"; passes; calls "create next,"; holds next "${new[@]}"; latest_untouched
option next --prerelease; option next --latest=false; option next "$GITHUB_SHA"

start "next, run by hand again, from another branch" next
files "$FAKE_GITHUB/next/assets" OpenTalk-windows-x64.zip OpenTalk-linux-aarch64.tar.gz; echo note > "$FAKE_GITHUB/next/assets/by-hand.txt"
publish workflow_dispatch refs/heads/other "$tmp/dist"; passes; calls "upload next,drop OpenTalk-linux-aarch64.tar.gz,drop OpenTalk-linux-aarch64.tar.gz.sha256,tag next,edit next,"; holds next "${new[@]}" by-hand.txt; at_commit next; latest_untouched

start "next needs no last Rust release" next
mv "$FAKE_GITHUB/$last" "$tmp/gone"; publish workflow_dispatch $main "$tmp/dist"; passes; latest_untouched

for tag in "$version" v2.0.1 v1.1.0 v3; do
  start "next, tag $tag" next
  for step in plan "$tmp/dist"; do publish push "refs/tags/$tag" "$step"; stops "is refused"; done
  calls; latest_untouched
done

start "a channel nobody knows" stable
publish push $main "$tmp/dist"; stops "must be next or latest"; calls

# --- channel latest ---
# What makes the release of the Rust app one of this app, without ever deleting it
replaced="upload latest,drop opentalk.exe,drop opentalk.exe.sha256,tag latest,edit latest,"
start "latest, push to main" latest
publish push $main plan; passes; says "publishes latest"; calls
publish push $main "$tmp/dist"; passes; calls "$replaced"; holds latest "${new[@]}" OpenTalk.apk; apk_stays; at_commit latest
cmp -s "$tmp/dist/OpenTalk.dmg" "$FAKE_GITHUB/latest/assets/OpenTalk.dmg" || wrong "the old disk image stayed"
option latest --prerelease; option latest --latest=false; option latest "added by hand: OpenTalk.apk."; option latest "releases/tag/$last"
holds "$last" opentalk.exe opentalk.exe.sha256 OpenTalk.dmg OpenTalk.dmg.sha256

start "latest, run by hand" latest
publish workflow_dispatch $main "$tmp/dist"; passes; calls "$replaced"
publish push $main "$tmp/dist"; passes; calls "${replaced}upload latest,tag latest,edit latest,"; holds latest "${new[@]}" OpenTalk.apk; apk_stays

start "latest, first release ever" latest
mv "$FAKE_GITHUB/latest" "$tmp/gone"; publish push $main "$tmp/dist"; passes; calls "create latest,"; holds latest "${new[@]}"

start "latest, arm64 packages: new ones join, old ones go" latest
files "$FAKE_GITHUB/latest/assets" OpenTalk-aarch64.AppImage; files "$tmp/dist" OpenTalk-linux-aarch64.tar.gz
publish push $main "$tmp/dist"; passes; holds latest "${new[@]}" OpenTalk.apk OpenTalk-linux-aarch64.tar.gz OpenTalk-linux-aarch64.tar.gz.sha256

for lack in all draft opentalk.exe OpenTalk.dmg empty; do
  for ref in $main "refs/tags/$version"; do
    start "latest, $ref, last Rust release lacks: $lack" latest
    case $lack in
      all) mv "$FAKE_GITHUB/$last" "$tmp/gone" ;;
      draft) : > "$FAKE_GITHUB/$last/draft" ;;
      empty) : > "$FAKE_GITHUB/$last/assets/OpenTalk.dmg" ;;
      *) mv "$FAKE_GITHUB/$last/assets/$lack" "$tmp/gone" ;;
    esac
    for step in plan "$tmp/dist"; do publish push "$ref" "$step"; stops LAST_RUST.md; done
    calls; latest_untouched
  done
done

start "latest, tag" latest
publish push "refs/tags/$version" "$tmp/dist"; passes; calls "create $version,"; holds "$version" "${new[@]}"; latest_untouched
option "$version" --latest; option "$version" --generate-notes
start "latest, tag with notes" latest
echo notes > "$tmp/repo/docs/releases/$version.md"
publish push "refs/tags/$version" "$tmp/dist"; passes; option "$version" "docs/releases/$version.md"
start "latest, tag of another version" latest
publish push refs/tags/v9.9.9 "$tmp/dist"; stops "does not fit the app"; calls

start "GitHub does not answer" latest
real_gh=$(command -v gh)
# Only the question about the rolling release fails, as in a network that went away meanwhile
mkdir "$tmp/bin"; printf '#!/bin/bash\nif [ "$2 $3" = "view latest" ]; then echo "connection reset" >&2; exit 1; fi\nexec "%s" "$@"\n' "$real_gh" > "$tmp/bin/gh"; chmod +x "$tmp/bin/gh"
PATH="$tmp/bin:$PATH" publish push $main "$tmp/dist"; stops "is left alone: connection reset"; calls; latest_untouched
start "nothing can be uploaded" latest
FAKE_FAIL=upload publish push $main "$tmp/dist"; stops "could not be uploaded"; calls; latest_untouched
start "an upload breaks off once" latest
FAKE_FAIL=upload1 publish push $main "$tmp/dist"; passes; calls "upload latest,$replaced"; holds latest "${new[@]}" OpenTalk.apk; apk_stays
start "the tag cannot be moved" latest
FAKE_FAIL=api publish push $main "$tmp/dist"; passes; says "could not be moved"; holds latest "${new[@]}" OpenTalk.apk; apk_stays
for step in delete-asset edit; do
  start "$step fails, the next run repairs it" latest
  FAKE_FAIL=$step publish push $main "$tmp/dist"; stops "$([ $step = edit ] && echo "its text is not" || echo "could not be taken from")"; apk_stays
  publish push $main "$tmp/dist"; passes; holds latest "${new[@]}" OpenTalk.apk; apk_stays; option latest "releases/tag/$last"
done
start "a package is missing" latest
mv "$tmp/dist/OpenTalk.dmg" "$tmp/gone"; publish push $main "$tmp/dist"; stops "OpenTalk.dmg is missing"; calls; latest_untouched
start "a package is damaged" latest
echo x >> "$tmp/dist/OpenTalk.dmg"; publish push $main "$tmp/dist"; stops "did NOT match"; calls; latest_untouched
start "creating fails once" next
FAKE_FAIL=create1 publish workflow_dispatch $main "$tmp/dist"; passes; holds next "${new[@]}"
start "creating fails for good" next
FAKE_FAIL=create publish workflow_dispatch $main "$tmp/dist"; stops "could not be created"; latest_untouched

[ $failed != 0 ] || echo "publish.sh: all $cases cases pass"
exit $failed
