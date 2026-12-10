#!/usr/bin/env bash
set -euo pipefail
for entry in arm64:arm64:linux/arm64 x64:amd64:linux/amd64 armv7:armhf:linux/arm/v7; do
    IFS=: read -r flavor rootfs_name platform <<<"$entry"
    archive="app/src/$flavor/assets/debian-$rootfs_name.tar.zst"
    rootfs="${RUNNER_TEMP:?RUNNER_TEMP must be set}/miauterm-rootfs-$rootfs_name"
    cleanup() {
        sudo rm -rf "$rootfs"
    }
    trap cleanup EXIT
    sudo rm -rf "$rootfs"
    sudo mkdir -p "$rootfs"
    zstd -t "$archive"
    zstd -dc "$archive" | sudo tar --xattrs --xattrs-include='*' -xf - -C "$rootfs"
    if [ -f "$rootfs/etc/apt/sources.list" ] && [ -f "$rootfs/etc/apt/sources.list.d/debian.sources" ]; then
        echo "Bundled Debian root filesystem lists its apt sources twice: $archive" >&2
        exit 1
    fi
    commands=(
        usr/bin/passwd usr/sbin/useradd usr/sbin/groupadd usr/sbin/userdel usr/sbin/usermod
        usr/bin/chown usr/bin/dpkg usr/bin/apt usr/bin/apt-get
        usr/bin/ping usr/sbin/ip usr/bin/ss usr/sbin/ifconfig usr/sbin/route
        usr/bin/netstat usr/sbin/arp usr/bin/curl usr/bin/wget
    )
    for command in "${commands[@]}"; do
        size="$(sudo stat -L -c '%s' "$rootfs/$command")"
        if [ "$size" -lt 4096 ]; then
            echo "Bundled Debian command is missing or truncated: /$command ($size bytes)" >&2
            exit 1
        fi
    done
    # PRoot cannot grant Linux file capabilities on Android. This check verifies
    # the Debian package payload and command startup; ping capability behavior is
    # a runtime limitation and must not be inferred from a privileged CI chroot.
    docker run --rm --platform "$platform" \
        --volume "$rootfs:/mnt/debian" \
        debian:trixie-slim@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0 \
        sh -ec '
          backup=""
          if [ -e /mnt/debian/etc/resolv.conf ] || [ -L /mnt/debian/etc/resolv.conf ]; then
            backup="$(mktemp /mnt/debian/etc/resolv.conf.XXXXXX)"
            rm -f "$backup"
            cp -a /mnt/debian/etc/resolv.conf "$backup"
          fi
          cp /etc/resolv.conf /mnt/debian/etc/resolv.conf
          chroot /mnt/debian /bin/sh -ec "
            apt update -qq
            curl -fsSI --max-time 15 https://deb.debian.org/debian/ >/dev/null
            ip -Version >/dev/null
            ss -V >/dev/null
            ifconfig --version >/dev/null
            route --version >/dev/null
            netstat --version >/dev/null
            arp --version >/dev/null
            useradd -m miauterm-home-check
            test -d /home/miauterm-home-check
          "
          rm -f /mnt/debian/etc/resolv.conf
          if [ -n "$backup" ]; then
            mv "$backup" /mnt/debian/etc/resolv.conf
          fi
        '
    sudo rm -rf "$rootfs"
done
