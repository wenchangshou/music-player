#!/usr/bin/env bash
# Build the Rust backend and swap it in for the Python web_player_server on the target host.
# Uses the same data directory (database schemas are unchanged), backs up the previous binary
# and rolls back to the Python service (listening-room-web) if the health checks fail.
# Usage: WEB_PLAYER_ORIGIN=https://stream.5ifly.art scripts/deploy_rust_server.sh ubuntu@5ifly.art
set -euo pipefail
HOST="${1:?Provide an SSH target}"
ORIGIN="${WEB_PLAYER_ORIGIN:-https://stream.5ifly.art}"
ORIGIN="${ORIGIN%/}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST=/opt/listening-room-web
STAMP="$(date +%Y%m%d-%H%M%S)"

echo "== 1. 测试并构建 =="
(cd "$ROOT/server" && cargo test --release -q && cargo build --release -q)

echo "== 2. 上传二进制与 systemd 单元 =="
ssh "$HOST" "sudo mkdir -p $DEST/bin && if [ -f $DEST/bin/listening-room ]; then sudo cp -a $DEST/bin/listening-room $DEST/bin/listening-room.bak-$STAMP; fi"
scp -q "$ROOT/server/target/release/listening-room" "$HOST:/tmp/listening-room-$STAMP"
scp -q "$ROOT/server/listening-room.service" "$HOST:/tmp/listening-room-$STAMP.service"
ssh "$HOST" "sudo install -m 0755 /tmp/listening-room-$STAMP $DEST/bin/listening-room && sudo install -m 0644 /tmp/listening-room-$STAMP.service /etc/systemd/system/listening-room.service && rm -f /tmp/listening-room-$STAMP*"

rollback() {
  echo "!! 验证失败，回滚到 Python 服务"
  ssh "$HOST" "sudo systemctl stop listening-room; sudo systemctl disable listening-room; sudo systemctl enable --now listening-room-web; sudo systemctl start tidal-netease 2>/dev/null; sudo journalctl -u listening-room -n 30 --no-pager"
  exit 1
}

echo "== 3. 切换服务 =="
ssh "$HOST" "sudo systemctl daemon-reload && sudo systemctl stop listening-room-web && sudo systemctl disable listening-room-web && sudo systemctl enable --now listening-room && sleep 2 && sudo systemctl is-active listening-room" || rollback

echo "== 4. 验证 ($ORIGIN) =="
boot=$(curl -fsS -m 15 "$ORIGIN/account/bootstrap") || rollback
[[ "$boot" == *'"isAdmin"'* ]] || rollback
[[ "$(curl -s -m 15 -o /dev/null -w '%{http_code}' "$ORIGIN/admin/api/overview")" == 401 ]] || rollback
[[ "$(curl -fsS -m 15 "$ORIGIN/health")" == '{"ok":true}' ]] || rollback
[[ "$(curl -s -m 15 -o /dev/null -w '%{http_code}' "$ORIGIN/")" == 200 ]] || rollback
echo "== 5. 停用 Node 网易云边车（已并入 Rust） =="
ssh "$HOST" "if systemctl list-unit-files tidal-netease.service >/dev/null 2>&1; then sudo systemctl disable --now tidal-netease; fi" || true
echo "✅ Rust 后端已上线：$ORIGIN （旧二进制备份后缀 bak-$STAMP）"
