#!/usr/bin/env bash
# 只准备已获授权的专用构建环境，不修改已有项目、服务或 /etc/fstab。
set -euo pipefail
root=${1:?usage: prepare-host.sh /absolute/build-directory}
user=${2:?usage: prepare-host.sh /absolute/build-directory build-user}
[[ "$root" = /* && "$root" != / && "$user" =~ ^[a-z][a-z0-9_-]*$ ]]
[[ $(id -u) = 0 ]]
[[ $(uname -s) = Linux && $(uname -m) = x86_64 ]]
if getent passwd "$user" >/dev/null; then
    [[ $(getent passwd "$user" | cut -d: -f6) = "$root/home" ]]
else
    [[ ! -e "$root" ]]
    install -d -m 755 "$root"
    useradd --create-home --home-dir "$root/home" --shell /bin/bash "$user"
fi
install -d -m 755 -o "$user" -g "$user" "$root/work" "$root/tools" "$root/downloads" "$root/logs"
# 必须同时容纳 Swap、解压工具链和工作目录，资源不足时不继续安装。
available=$(df -Pk "$root" | awk 'NR==2 {print $4}')
[[ "$available" -ge 8388608 ]] || { echo 'Need at least 8 GiB free before preparation' >&2; exit 1; }
export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y --no-install-recommends git unzip ninja-build pkg-config patch python3-venv meson gcc g++ make ca-certificates xz-utils
swap="$root/swapfile"
if [[ ! -e "$swap" ]]; then
    umask 077
    fallocate -l 2G "$swap"
    chmod 600 "$swap"
    mkswap "$swap"
fi
[[ $(stat -c %U "$swap") = root && $(stat -c %a "$swap") = 600 ]]
if ! swapon --show=NAME --noheadings | grep -Fxq "$swap"; then
    swapon "$swap"
fi
printf '\nPreparation complete; swap is NOT persistent across reboot.\n'
id "$user"
df -h "$root"
free -m
