#!/usr/bin/env bash
set -euo pipefail
script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
if [[ $(id -u) -eq 0 ]]; then
    SUDO=()
else
    SUDO=(sudo -n)
fi
repo_root="$(cd "$script_dir/.." && pwd -P)"
rootfs_dir="${1:-../debian}"
arch="${2:-arm64}"
rootfs_dir="$(cd "$rootfs_dir" && pwd -P)"
case "$arch" in
    arm64) flavor=arm64; rootfs_name=arm64; elf_class=2; e_machine=183 ;;
    armhf) flavor=armv7; rootfs_name=armhf; elf_class=1; e_machine=40 ;;
    amd64) flavor=x64; rootfs_name=amd64; elf_class=2; e_machine=62 ;;
    *)
        echo "Unknown Debian architecture: $arch (expected arm64, armhf, or amd64)" >&2
        exit 1
        ;;
esac
output="$repo_root/app/src/$flavor/assets/debian-$rootfs_name.tar.zst"
temp_dir="$(mktemp -d)"
trap 'rm -rf "$temp_dir"' EXIT
if [[ ! -f "$rootfs_dir/etc/debian_version" ]] || ! grep -q '^ID=debian$' "$rootfs_dir/etc/os-release"; then
    echo "Expected a Debian root filesystem at: $rootfs_dir" >&2
    exit 1
fi
if [[ ! -d "$rootfs_dir/tmp" || -L "$rootfs_dir/tmp" ]]; then
    echo "Expected /tmp to be a directory in: $rootfs_dir" >&2
    exit 1
fi
# Debian 13 images can carry both the legacy sources.list and debian.sources,
# which makes apt fetch every index twice.
if [[ -f "$rootfs_dir/etc/apt/sources.list" && -f "$rootfs_dir/etc/apt/sources.list.d/debian.sources" ]]; then
    rm -f "$rootfs_dir/etc/apt/sources.list" 2>/dev/null || sudo rm -f "$rootfs_dir/etc/apt/sources.list"
fi
mkdir -p "$temp_dir/etc" "$temp_dir/tmp" "$(dirname "$output")"
chmod 1777 "$temp_dir/tmp"
python3 - "$rootfs_dir" "$elf_class" "$e_machine" "$arch" <<'PY'
import os
import sys
root = sys.argv[1]
elf_class = int(sys.argv[2])
e_machine = int(sys.argv[3])
arch = sys.argv[4]
commands = (
    "usr/bin/passwd",
    "usr/sbin/useradd",
    "usr/sbin/groupadd",
    "usr/sbin/userdel",
    "usr/sbin/usermod",
    "usr/bin/chown",
    "usr/bin/dpkg",
    "usr/bin/apt",
    "usr/bin/apt-get",
    "usr/bin/ping",
    "usr/sbin/ip",
    "usr/bin/ss",
    "usr/sbin/ifconfig",
    "usr/sbin/route",
    "usr/bin/netstat",
    "usr/sbin/arp",
    "usr/bin/curl",
    "usr/bin/wget",
)
for relative in commands:
    path = os.path.join(root, relative)
    if not os.path.isfile(path) or not os.access(path, os.X_OK) or os.path.getsize(path) < 4096:
        raise SystemExit(f"Required Debian command is missing, truncated, or not executable: {relative}")
    with open(path, "rb") as command:
        header = command.read(20)
    if (len(header) < 20 or header[:4] != b"\x7fELF" or header[4] != elf_class or
            header[5] != 1 or int.from_bytes(header[18:20], "little") != e_machine):
        raise SystemExit(f"Required Debian command is not a {arch} ELF executable: {relative}")
PY
"${SUDO[@]}" tar -c -C "$rootfs_dir" \
    --numeric-owner \
    --xattrs \
    --exclude='./tmp' \
    --exclude='./var/cache/apt/archives/*' \
    --exclude='./var/lib/apt/lists/*' \
    --exclude='./var/log/*' \
    --exclude='./root/.bash_history' \
    --exclude='./root/.zsh_history' \
    --exclude='./root/.python_history' \
    --exclude='./root/.ssh/*' \
    --exclude='./root/.netrc' \
    --exclude='./root/.git-credentials' \
    --exclude='./home/*/.ssh/*' \
    --exclude='./home/*/.bash_history' \
    --exclude='./home/*/.zsh_history' \
    --exclude='./home/*/.python_history' \
    --exclude='./home/*/.netrc' \
    --exclude='./home/*/.git-credentials' \
    --exclude='./etc/apt/auth.conf' \
    --exclude='./etc/apt/auth.conf.d/*' \
    --exclude='./etc/ssh/ssh_host_*' \
    --exclude='./etc/shadow' \
    --exclude='./etc/gshadow' \
    --exclude='./etc/shadow-' \
    --exclude='./etc/gshadow-' \
    --exclude='./etc/passwd-' \
    . -f "$temp_dir/debian.tar"
"${SUDO[@]}" chmod a+rw "$temp_dir/debian.tar"
tar -r -f "$temp_dir/debian.tar" -C "$temp_dir" tmp
"${SUDO[@]}" cat "$rootfs_dir/etc/shadow" | awk -F: 'BEGIN { OFS = ":" } { $2 = "*"; print }' > "$temp_dir/etc/shadow"
chmod 0640 "$temp_dir/etc/shadow"
if [[ -f "$rootfs_dir/etc/gshadow" ]]; then
    "${SUDO[@]}" cat "$rootfs_dir/etc/gshadow" | awk -F: 'BEGIN { OFS = ":" } { $2 = "!"; print }' > "$temp_dir/etc/gshadow"
    chmod 0640 "$temp_dir/etc/gshadow"
fi
tar -r -f "$temp_dir/debian.tar" -C "$temp_dir" etc/shadow
if [[ -f "$temp_dir/etc/gshadow" ]]; then
    tar -r -f "$temp_dir/debian.tar" -C "$temp_dir" etc/gshadow
fi
python3 "$script_dir/sanitize-rootfs-tar.py" "$temp_dir/debian.tar" "$temp_dir/debian-clean.tar" "$rootfs_dir"
zstd -19 -T0 -q -f "$temp_dir/debian-clean.tar" -o "$output"
zstd -t "$output"
ls -lh "$output"
