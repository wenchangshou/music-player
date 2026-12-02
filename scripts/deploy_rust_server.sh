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

echo "== 1. 单元与集成回归测试并构建 =="
(cd "$ROOT/server" && cargo test --release -q && cargo build --release -q)

echo "== 2. 上传二进制与 systemd 单元 =="
ssh "$HOST" "sudo mkdir -p $DEST/bin && if [ -f $DEST/bin/listening-room ]; then sudo cp -a $DEST/bin/listening-room $DEST/bin/listening-room.bak-$STAMP; fi"
scp -q "$ROOT/server/target/release/listening-room" "$HOST:/tmp/listening-room-$STAMP"
ssh "$HOST" "/tmp/listening-room-$STAMP --help >/dev/null" || { echo "!! 二进制文件无法在目标机运行"; exit 1; }
scp -q "$ROOT/server/listening-room.service" "$HOST:/tmp/listening-room-$STAMP.service"
ssh "$HOST" "sudo install -m 0755 /tmp/listening-room-$STAMP $DEST/bin/listening-room && sudo install -m 0644 /tmp/listening-room-$STAMP.service /etc/systemd/system/listening-room.service && rm -f /tmp/listening-room-$STAMP*"

rollback() {
  echo "!! 验证失败，执行回滚"
  ssh "$HOST" "if [ -f $DEST/bin/listening-room.bak-$STAMP ]; then sudo install -m 0755 $DEST/bin/listening-room.bak-$STAMP $DEST/bin/listening-room && sudo systemctl restart listening-room; else sudo systemctl stop listening-room; sudo systemctl disable listening-room; sudo systemctl enable --now listening-room-web; fi; sudo journalctl -u listening-room -n 30 --no-pager"
  exit 1
}

echo "== 3. 重启服务并检查反向代理 =="
ssh "$HOST" "sudo systemctl daemon-reload && sudo systemctl stop listening-room-web 2>/dev/null || true; sudo systemctl disable listening-room-web 2>/dev/null || true; sudo systemctl enable listening-room && sudo systemctl restart listening-room && sleep 2 && sudo systemctl is-active --quiet listening-room && sudo systemctl is-active --quiet caddy" || rollback

echo "== 4. 线上回归验证 ($ORIGIN) =="
boot=$(curl -fsS -m 15 "$ORIGIN/account/bootstrap") || rollback
[[ "$boot" == *'"isAdmin"'* ]] || rollback
[[ "$(curl -s -m 15 -o /dev/null -w '%{http_code}' "$ORIGIN/admin/api/overview")" == 401 ]] || rollback
[[ "$(curl -s -m 15 -o /dev/null -w '%{http_code}' "$ORIGIN/metrics")" == 401 ]] || rollback
[[ "$(curl -fsS -m 15 "$ORIGIN/health")" == '{"ok":true}' ]] || rollback
[[ "$(curl -s -m 15 -o /dev/null -w '%{http_code}' "$ORIGIN/")" == 200 ]] || rollback
metrics=$(ssh "$HOST" "curl -fsS -m 10 http://127.0.0.1:8880/metrics") || rollback
[[ "$metrics" == *'"rssBytes"'* ]] || rollback
echo "✅ Rust 后端已上线：$ORIGIN （旧二进制备份后缀 bak-$STAMP）"
echo "   实时指标：$(echo "$metrics" | tr -d '\n' | cut -c1-240)"
