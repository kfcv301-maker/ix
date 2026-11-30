#!/usr/bin/env bash
set +x
set -Eeuo pipefail
umask 077

fail() { printf '[流量池] %s\n' "$*" >&2; exit 1; }
[[ $# -eq 3 && $EUID -eq 0 ]] || fail "请在服务器上以 root 执行完整的池安装命令"
origin="$1" pool="$2" token="$3"
origin_pattern='^https://([A-Za-z0-9.-]+|\[[a-fA-F0-9:]+\])(:[0-9]+)?$'
[[ "$origin" =~ $origin_pattern && "$pool" =~ ^[0-9a-f-]{36}$ && "$token" =~ ^[A-Za-z0-9_-]{43}$ ]] \
    || fail "流量池安装参数无效"
command -v curl >/dev/null || fail "服务器需要 curl"
command -v flock >/dev/null || fail "服务器需要 flock"
exec 9>/run/lunaris-pool-bootstrap.lock
flock -n 9 || fail "已有池安装任务正在运行"

state=/etc/lunaris-pool-enrollment
identity="$state/$pool.key"
config=/etc/flux-panel-agent/config.json
if [[ ! -f "$identity" ]]; then
    if [[ -e "$config" || -L "$config" ]] || systemctl cat flux-panel-agent.service >/dev/null 2>&1 \
           || systemctl is-active --quiet gost.service; then
        fail "服务器已有代理服务，不能覆盖"
    fi
    install -m 700 -d "$state"
    od -An -N32 -tx1 /dev/urandom | tr -d ' \n' > "$identity"
fi
[[ -f "$identity" && ! -L "$identity" ]] || fail "服务器的池身份文件无效"
host_key=$(cat "$identity")
[[ "$host_key" =~ ^[0-9a-f]{64}$ ]] || fail "服务器的池身份文件无效"

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
printf 'header = "Authorization: Bearer %s"\nheader = "X-Pool-Host-Key: %s"\n' "$token" "$host_key" > "$work/headers"
unset token host_key
if ! curl --silent --show-error --fail --proto '=https' --retry 3 --connect-timeout 15 --max-time 60 \
    --request POST --config "$work/headers" "$origin/api/v1/traffic-pool/bootstrap/claim/$pool" -o "$work/install"; then
    fail "接入失败，请检查池安装密钥、面板连通性以及该机的公网地址"
fi
rm -f "$work/headers"
grep -q '^set -eu$' "$work/install" || fail "面板返回了无效安装内容"
bash "$work/install"
printf '[流量池] 安装完成，等待上报和规则检查\n'
