#!/usr/bin/env bash
# Runs a test, by default "a name server that is silent", where every question to the name server stays
# unanswered: in a network of its own, with one that only listens. Linux, as root.
#
#   app/net/testdata/slow_dns.sh [TEST]
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
export TEST=${1:-net.a name server that is silent} APP=${here%/net/testdata} CONF
CONF=$(mktemp -d)
trap 'rm -rf "$CONF"' EXIT
echo "nameserver 127.0.0.1" >"$CONF/resolv.conf"
echo "hosts: files dns" >"$CONF/nsswitch.conf"
unshare --mount --net bash -euc '
  # SIOCSIFFLAGS: brings up "lo" without the program ip
  python3 -I -c "import fcntl, socket, struct; fcntl.ioctl(socket.socket(socket.AF_INET, socket.SOCK_DGRAM), 0x8914, struct.pack(\"16sh14x\", b\"lo\", 1))"
  mount --bind "$CONF/resolv.conf" /etc/resolv.conf
  mount --bind "$CONF/nsswitch.conf" /etc/nsswitch.conf
  python3 -I -c "import socket, time; s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.bind((\"127.0.0.1\", 53)); print(1, flush=True); time.sleep(300)" >"$CONF/up" &
  trap "kill $!" EXIT
  until [ -s "$CONF/up" ]; do sleep 0.1; done
  cd "$APP" && blood test "$TEST"'
