#!/bin/bash
# Packs a built OpenTalk for Linux.
#
#   tools/linux/package.sh [--exe FILE] [OUT_DIR]        OUT_DIR defaults to dist
#
# Builds the program, unless --exe names one built the same way (see below), and writes
# OpenTalk-linux-<arch>.tar.gz and OpenTalk-<arch>.AppImage, each with a .sha256.
# Needs what tools/native/build.sh made, and mksquashfs and curl. What a release needs to run elsewhere comes from
# the AlmaLinux 9 container in build.yml: a program built on a newer system needs that system's glibc, and check.sh
# refuses it (OPENTALK_GLIBC_MAX raises the limit for a package that stays on this machine).
set -euo pipefail
exe=''; if [ "${1:-}" = --exe ]; then exe=$(realpath "$2"); shift 2; fi
out=$(realpath -m "${1:-dist}")
cd "$(dirname "$0")/../.."
. tools/native/config.sh
id=com.opentalk.OpenTalk arch=$(uname -m)
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
mkdir -p "$out"
for lib in "$BRIDGE_VENDOR/linux/librunebridge.so" "$LOOPBACK_DIR/ot-net.so"; do
  [ -f "$lib" ] || { echo "$lib is missing: run tools/native/build.sh" >&2; exit 1; }
done

if [ -z "$exe" ]; then
  exe=$PWD/build/linux/opentalk; mkdir -p build/linux
  # x86-64: Blood's default needs AVX2, which PCs before 2013 and some newer Pentiums lack
  case "$arch" in x86_64) cpu=x86-64 ;; *) cpu=generic ;; esac
  (cd "$APP_DIR" && BLOOD_CPU=$cpu BLOOD_NO_RELR=1 BLOOD_CC="$OLDPWD/tools/linux/cc/clang" blood build "$APP_ENTRY" -o "$exe")
fi

# --- the folder ---
dir="$tmp/opentalk"
mkdir -p "$dir/lib" "$dir/share/applications"
install -m 755 "$exe" "$dir/opentalk"
install -m 755 "$BRIDGE_VENDOR/linux/librunebridge.so" "$dir/lib/"
install -m 755 "$LOOPBACK_DIR/ot-net.so" "$dir/"
install -m 644 "assets/linux/$id.desktop" "$dir/share/applications/"
for size in 16 32 64 128 256 512; do
  icon="$dir/share/icons/hicolor/${size}x$size/apps"; mkdir -p "$icon"
  case $size in 64) from=32x32@2x ;; *) from=${size}x$size ;; esac
  install -m 644 "assets/macos/OpenTalk.iconset/icon_$from.png" "$icon/$id.png"
done
install -m 644 LICENSE THIRD_PARTY_NOTICES.md "$dir/"
install -m 755 tools/linux/install.sh "$dir/"
tools/linux/check.sh "$dir"

# --- archive: same input, same bytes ---
time_=$(git log -1 --format=%ct 2>/dev/null || echo 0)
tar --sort=name --owner=0 --group=0 --numeric-owner --mtime="@$time_" -C "$tmp" -cf - opentalk | gzip -9n > "$out/OpenTalk-linux-$arch.tar.gz"

# --- AppImage: the runtime, then a squashfs image of the folder ---
case "$arch" in
  x86_64)  sum=2fca8b443c92510f1483a883f60061ad09b46b978b2631c807cd873a47ec260d ;;
  aarch64) sum=00cbdfcf917cc6c0ff6d3347d59e0ca1f7f45a6df1a428a0d6d8a78664d87444 ;;
esac
fetch "https://github.com/AppImage/type2-runtime/releases/download/20251108/runtime-$arch" "$sum" "$tmp/runtime"
app="$tmp/AppDir"; cp -R "$dir" "$app"; rm "$app/install.sh"
ln -s opentalk "$app/AppRun"
cp "$app/share/applications/$id.desktop" "$app/"
cp "$app/share/icons/hicolor/256x256/apps/$id.png" "$app/$id.png"; ln -s "$id.png" "$app/.DirIcon"
mksquashfs "$app" "$tmp/app.squashfs" -root-owned -noappend -quiet -no-progress -comp zstd -Xcompression-level 19 -mkfs-time "$time_" -all-time "$time_"
cat "$tmp/runtime" "$tmp/app.squashfs" > "$out/OpenTalk-$arch.AppImage"
chmod +x "$out/OpenTalk-$arch.AppImage"

for f in "OpenTalk-linux-$arch.tar.gz" "OpenTalk-$arch.AppImage"; do
  size=$(stat -c %s "$out/$f"); echo "$f: $size bytes (budget 30,000,000)"
  [ "$size" -le 30000000 ] || { echo "over the size budget" >&2; exit 1; }
done
write_sums "$out" "OpenTalk-linux-$arch.tar.gz" "OpenTalk-$arch.AppImage"
