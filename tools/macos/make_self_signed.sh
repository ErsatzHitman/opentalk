#!/bin/bash
# Makes a self-signed code-signing certificate, valid for 20 years, as a password-protected .p12.
# Signing every release with the same one lets users keep their microphone and Accessibility
# permissions across updates. It costs nothing, but Gatekeeper still warns as for an ad-hoc build.
#
#   tools/macos/make_self_signed.sh opentalk-signing.p12 <password>
#
# Then add two repository secrets: MACOS_SELF_SIGNED_P12 (`base64 -i opentalk-signing.p12`) and
# MACOS_SELF_SIGNED_PASSWORD. Keep the file somewhere safe and never make a new one: a different
# certificate is a different app to macOS, and every user has to grant the permissions again.
set -euo pipefail
[ $# = 2 ] || { echo "usage: $0 out.p12 password" >&2; exit 2; }
[ ! -e "$1" ] || { echo "$1 exists; not overwriting a signing key" >&2; exit 1; }
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
umask 077
openssl="${OPENSSL:-/usr/bin/openssl}"
cat > "$tmp/cert.cnf" <<CNF
[req]
distinguished_name = name
x509_extensions = ext
prompt = no
[name]
CN = OpenTalk Self-Signed
[ext]
basicConstraints = critical, CA:false
keyUsage = critical, digitalSignature
extendedKeyUsage = critical, codeSigning
CNF
"$openssl" req -x509 -newkey rsa:2048 -nodes -sha256 -days 7300 -config "$tmp/cert.cnf" -keyout "$tmp/key.pem" -out "$tmp/cert.pem" 2>/dev/null
# The older ciphers are named because `security import` cannot read what OpenSSL 3 (Linux) would choose.
PASSWORD="$2" "$openssl" pkcs12 -export -keypbe PBE-SHA1-3DES -certpbe PBE-SHA1-3DES -macalg sha1 -name "OpenTalk Self-Signed" -inkey "$tmp/key.pem" -in "$tmp/cert.pem" -passout env:PASSWORD -out "$1"
echo "wrote $1"
