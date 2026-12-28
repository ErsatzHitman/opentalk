#!/bin/bash
# Checks an unpacked Linux build: which libraries it needs, how new a glibc, and which CPU.
#   tools/linux/check.sh DIR
set -euo pipefail
dir=$1; bad=0
fail() { echo "FAILED: $*" >&2; bad=1; }
glibc_max=${OPENTALK_GLIBC_MAX:-2.34} # Ubuntu 22.04, Debian 12, RHEL 9
# Only what every desktop has, or install.sh names. Anything else must be opened at run time or built in.
allowed='libc.so.6 libm.so.6 libgcc_s.so.1 ld-linux-x86-64.so.2 ld-linux-aarch64.so.1 libpthread.so.0 libdl.so.2 librt.so.1
  librunebridge.so libcurl.so.4 libcrypto.so.3 libpulse.so.0 libasound.so.2 libdbus-1.so.3
  libxcb.so.1 libxcb-xinput.so.0 libxcb-xtest.so.0 libxcb-xfixes.so.0'
for f in "$dir/opentalk" "$dir/lib/librunebridge.so" "$dir/ot-net.so"; do
  # patchelf 0.15 (RHEL 9) leaves such files; they start here and may not elsewhere
  [ -z "$(readelf -W -d --version-info "$f" 2>&1 >/dev/null)" ] || fail "$(basename "$f") is damaged: $(readelf -W -d --version-info "$f" 2>&1 >/dev/null | head -n 1)"
  for lib in $(readelf -d "$f" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p'); do
    grep -qw -- "$lib" <<< "$allowed" || fail "$(basename "$f") needs $lib"
  done
  # "wk" lines are optional symbols, but the loader wants the version all the same, so they count
  versions=$(readelf -W --version-info "$f" | grep -o 'GLIBC_[A-Z0-9][A-Za-z0-9_.]*' | sort -u)
  newest=$(grep -o '2\.[0-9.]*' <<< "$versions" | sort -V | tail -n 1)
  echo "$(basename "$f"): glibc $newest, $(stat -c %s "$f") bytes"
  [ "$(printf '%s\n' "$newest" "$glibc_max" | sort -V | tail -n 1)" = "$glibc_max" ] || fail "$(basename "$f") needs glibc $newest, the limit is $glibc_max"
  # Debian's libcurl has versions that Fedora's lacks; OpenSSL 3.0 is the oldest 3
  if other=$(readelf -W --version-info "$f" | grep -oE 'CURL_[A-Z0-9_]+|OPENSSL_3\.[1-9][0-9.]*'); then fail "$(basename "$f") needs $(sort -u <<< "$other" | tr '\n' ' '): it was linked against another system's library"; fi
  if grep -q DT_RELR <<< "$versions"; then fail "$(basename "$f") needs GLIBC_ABI_DT_RELR (glibc 2.36): build with BLOOD_NO_RELR=1"; fi
done
readelf -d "$dir/opentalk" | grep 'RUNPATH.*\[\$ORIGIN/lib\]' >/dev/null || fail "opentalk does not look for its library in lib/"
nm -D --defined-only "$dir/ot-net.so" | grep ' T bind$' >/dev/null || fail "ot-net.so does not replace bind()"
if [ "$(uname -m)" = x86_64 ] && [ "$(objdump -d --no-show-raw-insn "$dir/opentalk" | grep -c '%ymm')" != 0 ]; then
  fail "opentalk uses AVX: build with BLOOD_CPU=x86-64"
fi
exit $bad
