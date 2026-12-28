#!/bin/bash
# Builds the libraries OpenTalk needs that are not part of the system. Those it links go into the packages'
# vendor folders:
#   bridge    all systems   the UI library around Rune (Rust, shared)
#   sodium    macOS, Linux  libsodium (static; on macOS for both architectures)
#   curl      Windows       libcurl (DLL, Schannel); on Linux with MinGW, for tests under Wine
#   loopback  all systems   ot-net, which keeps the local speech server on 127.0.0.1 (tools/loopback)
#   tear      all systems   Tear's property tests (static); only our tests link it, so it is not in the default
#
#   tools/native/build.sh [PART ...]      default: what the program needs on this system
#
# Runs on the system it builds for; on Windows in Git Bash. JOBS limits the processors it uses. CI caches the
# result by the hash of the sources, because the bridge takes 10 to 20 minutes (Rune is large and is optimised
# as a whole).
set -euo pipefail
cd "$(dirname "$0")/../.."
. tools/native/config.sh
root=$PWD
work="$root/build/native"; mkdir -p "$work"
jobs=${JOBS:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 2)}
export CARGO_BUILD_JOBS=$jobs

case "$(uname -s)" in
  Linux) os=linux; parts=(bridge sodium loopback) ;;
  Darwin) os=mac; parts=(bridge sodium loopback) ;;
  MINGW*|MSYS*) os=win; parts=(bridge curl loopback) ;;
  *) echo "unknown system $(uname -s)" >&2; exit 1 ;;
esac
[ $# = 0 ] || parts=("$@")

bridge() {
  local out="$root/$BRIDGE_VENDOR/$os" t; mkdir -p "$out"
  export CARGO_TARGET_DIR="$work/bridge"
  local cargo=(cargo "+$RUST_VERSION" build --locked --profile ship --manifest-path "$BRIDGE_CRATE/Cargo.toml")
  case $os in
    linux)
      "${cargo[@]}"
      cp "$CARGO_TARGET_DIR/ship/librunebridge.so" "$out/" ;;
    mac)
      # The app looks for it in Contents/Frameworks; without this, cargo's build folder is written into the app
      export RUSTFLAGS="-Clink-arg=-Wl,-install_name,@rpath/librunebridge.dylib"
      local slices=()
      for t in aarch64-apple-darwin x86_64-apple-darwin; do
        "${cargo[@]}" --target "$t"; slices+=("$CARGO_TARGET_DIR/$t/ship/librunebridge.dylib")
      done
      lipo -create -output "$out/librunebridge.dylib" "${slices[@]}" ;;
    win)
      # crt-static: the DLL then needs no Visual C++ runtime
      export RUSTFLAGS="-Ctarget-feature=+crt-static"
      "${cargo[@]}" --target x86_64-pc-windows-msvc
      cp "$CARGO_TARGET_DIR/x86_64-pc-windows-msvc/ship/runebridge.dll" "$out/"
      cp "$CARGO_TARGET_DIR/x86_64-pc-windows-msvc/ship/runebridge.dll.lib" "$out/runebridge.lib"
      import_library "$out/runebridge.lib" runebridge ;;
  esac
  unset CARGO_TARGET_DIR RUSTFLAGS
}

# $1 .lib, $2 NAME of the DLL. Beside the import library of a DLL a build also leaves static libraries with names like
# it; with one of those the program would hold a copy of the DLL's code, or not link at all.
import_library() {
  # Microsoft's linker and LLVM's name the DLL in the first of these symbols, MinGW's dlltool in the second
  LC_ALL=C grep -qaE "__IMPORT_DESCRIPTOR_$2([^A-Za-z0-9_]|\$)|_head_([A-Za-z0-9_]*_)?$2_dll" "$1" || { echo "$1 is not the import library of $2.dll" >&2; return 1; }
}

# Runs a command and shows what it says only when it fails
quietly() { "$@" > "$work/last.log" 2>&1 || { tail -n 60 "$work/last.log" >&2; echo "failed: $*" >&2; return 1; }; }

sodium() {
  local name="libsodium-$SODIUM_VERSION" out="$root/$SODIUM_VENDOR" archs=("") a flags; mkdir -p "$out"
  fetch "https://github.com/jedisct1/libsodium/releases/download/$SODIUM_VERSION-RELEASE/$name.tar.gz" "$SODIUM_SHA256" "$work/$name.tar.gz"
  [ $os = linux ] || archs=(arm64 x86_64)
  local slices=()
  for a in "${archs[@]}"; do
    local d="$work/sodium$a"; rm -rf "$d"; mkdir "$d"
    tar -xzf "$work/$name.tar.gz" -C "$d" --strip-components=1
    flags="-O2 -fPIC"; [ -z "$a" ] || flags="-O2 -arch $a -mmacosx-version-min=$MACOSX_DEPLOYMENT_TARGET"
    local host=(); [ -z "$a" ] || host=("--host=${a/arm64/aarch64}-apple-darwin")
    (cd "$d" && CFLAGS="$flags" ./configure --disable-shared --enable-static --disable-dependency-tracking ${host[@]+"${host[@]}"} >/dev/null)
    # Without the AVX variants, which libsodium would choose at run time: tools/linux/check.sh can then tell from the
    # program alone that Blood made no AVX code. A few small secrets do not need the speed.
    [ $os != linux ] || find "$d" -name Makefile -exec sed -i -E 's/-DHAVE_AVX(2|512F)?INTRIN_H=1//g' {} +
    quietly make -C "$d" -j"$jobs"
    [ $os != linux ] || quietly make -C "$d" -j"$jobs" check
    slices+=("$d/src/libsodium/.libs/libsodium.a")
  done
  # Under another name, so that the linker cannot take a shared libsodium of the build machine instead
  if [ $os = mac ]; then lipo -create -output "$out/libsodium_static.a" "${slices[@]}"; else cp "${slices[0]}" "$out/libsodium_static.a"; fi
}

curl_dll() {
  local name="curl-$CURL_VERSION" out="$root/$CURL_VENDOR" build="$work/curl-build" opt; mkdir -p "$out"
  fetch "https://curl.se/download/$name.tar.gz" "$CURL_SHA256" "$work/$name.tar.gz"
  rm -rf "${work:?}/$name" "$build"; tar -xzf "$work/$name.tar.gz" -C "$work"
  # Schannel and HTTP(S) only. No compression, no cookies: the app uses none of them.
  local on=(CURL_USE_SCHANNEL BUILD_SHARED_LIBS USE_WIN32_IDN CURL_DISABLE_ALTSVC CURL_DISABLE_HSTS
    CURL_DISABLE_COOKIES CURL_DISABLE_NETRC CURL_DISABLE_WEBSOCKETS ENABLE_UNICODE)
  for opt in DICT FILE FTP GOPHER IMAP IPFS LDAP LDAPS MQTT POP3 RTSP SMTP TELNET TFTP; do on+=("CURL_DISABLE_$opt"); done
  local off=(BUILD_CURL_EXE BUILD_STATIC_LIBS BUILD_LIBCURL_DOCS BUILD_MISC_DOCS ENABLE_CURL_MANUAL BUILD_TESTING BUILD_EXAMPLES
    CURL_ZLIB CURL_BROTLI CURL_ZSTD USE_NGHTTP2 USE_LIBIDN2 CURL_USE_LIBPSL CURL_USE_LIBSSH2)
  local args=(-DCURL_TARGET_WINDOWS_VERSION=0x0A00)
  for opt in "${on[@]}"; do args+=("-D$opt=ON"); done; for opt in "${off[@]}"; do args+=("-D$opt=OFF"); done
  # On Linux with MinGW: for Wine, never for a release
  if [ $os = win ]; then args+=(-A x64)
  else args+=(-DCMAKE_BUILD_TYPE=MinSizeRel -DCMAKE_SYSTEM_NAME=Windows -DCMAKE_C_COMPILER=x86_64-w64-mingw32-gcc -DCMAKE_RC_COMPILER=x86_64-w64-mingw32-windres); fi
  cmake -S "$work/$name" -B "$build" "${args[@]}" 2>&1 | tee "$work/curl.log"
  # CMake only warns about an option that this version of curl no longer has, and what it switched off would be back
  if grep -A9 'Manually-specified variables were not used' "$work/curl.log" >&2; then echo "curl $CURL_VERSION does not know these options" >&2; return 1; fi
  grep -qx 'supported_protocols="HTTP HTTPS"' "$build/libcurl.pc" || { grep supported_protocols "$build/libcurl.pc" >&2; echo "libcurl has more than HTTP and HTTPS" >&2; return 1; }
  cmake --build "$build" --config MinSizeRel --parallel "$jobs"
  # Not `libcurl*.lib`: Visual Studio also leaves libcurl_object.lib, all of curl as a static library
  local made="$build/lib/MinSizeRel" lib=libcurl_imp.lib; [ $os = win ] || { made="$build/lib"; lib=libcurl.dll.a; }
  import_library "$made/$lib" libcurl
  cp "$made/libcurl.dll" "$out/libcurl.dll"; cp "$made/$lib" "$out/libcurl.lib"
}

tear() {
  local src="$work/tear" lib=libtear_pbt_ffi.a sys; case $os in linux) sys=linux ;; mac) sys=macos ;; win) sys=windows lib=tear_pbt_ffi.lib ;; esac
  if [ "$(git -C "$src" rev-parse HEAD 2>/dev/null || true)" != "$TEAR_REV" ]; then
    rm -rf "$src"; git init -q "$src"
    git -C "$src" fetch -q --depth 1 https://github.com/anomalyco/tear "$TEAR_REV"
    git -C "$src" checkout -q FETCH_HEAD
  fi
  (cd "$src" && CARGO_TARGET_DIR="$work/tear-target" cargo "+$RUST_VERSION" rustc --release --locked -p tear-pbt-ffi --crate-type staticlib)
  mkdir -p "$TEAR_VENDOR/$sys"
  cp "$work/tear-target/release/$lib" "$TEAR_VENDOR/$sys/"
}

for p in "${parts[@]}"; do
  echo "== $p"
  case "$p" in
    bridge) bridge ;;
    sodium) sodium ;;
    curl) curl_dll ;;
    loopback) tools/loopback/build.sh "$LOOPBACK_DIR" ;;
    tear) tear ;;
    *) echo "unknown part $p" >&2; exit 2 ;;
  esac
done
