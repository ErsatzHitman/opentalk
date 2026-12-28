#!/bin/bash
# Installs what building OpenTalk needs on this Linux: compilers and the libraries its packages link (their `Link`
# sections). Run as root.
#
#   tools/linux/build_packages.sh            to build a release (AlmaLinux 9, in the container of build.yml)
#   tools/linux/build_packages.sh --tests    also what the tests need (Ubuntu)
#   tools/linux/build_packages.sh --bridge   only what the tests of the bridge need (Ubuntu)
set -euo pipefail
if command -v dnf >/dev/null; then
  dnf install -y -q epel-release # squashfs-tools with zstd, lld
  # --allowerasing: the container's curl-minimal makes way for the full one, whose headers there are
  dnf install -y -q --allowerasing --setopt=install_weak_deps=False git-core curl clang lld gcc make binutils \
    squashfs-tools zstd perl-interpreter python3 \
    pulseaudio-libs-devel alsa-lib-devel dbus-devel openssl-devel libcurl-devel libxcb-devel
else
  packages=(clang lld gcc make binutils squashfs-tools zstd
    libpulse-dev libasound2-dev libdbus-1-dev libssl-dev libcurl4-openssl-dev
    libxcb1-dev libxcb-xinput-dev libxcb-xtest0-dev libxcb-xfixes0-dev)
  # To open windows: an X server, a bus, Vulkan on the processor, and what Rune opens only at run time
  windows=(xvfb xauth dbus-x11 mesa-vulkan-drivers libvulkan1 libxkbcommon0 libxkbcommon-x11-0 libx11-6)
  case "${1:-}" in
    --tests) packages+=("${windows[@]}" pulseaudio pulseaudio-utils desktop-file-utils procps python3 openssl) ;;
    --bridge) packages=("${windows[@]}" xdotool) ;;
  esac
  apt-get update -qq
  DEBIAN_FRONTEND=noninteractive apt-get install -y -qq "${packages[@]}"
fi
