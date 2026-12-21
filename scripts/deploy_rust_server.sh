#!/usr/bin/env bash
# Build the Rust backend, sync frontend static assets, and deploy to the target host.
# Runs Rust unit + integration regression tests first, backs up the previous binary,
# verifies live endpoints + /metrics + Caddy health, and rolls back automatically on failure.
# Usage: WEB_PLAYER_ORIGIN=https://stream.5ifly.art scripts/deploy_rust_server.sh ubuntu@5ifly.art [--no-assets]
set -euo pipefail
HOST="${1:?Provide an SSH target}"
SYNC_ASSETS=1
if [[ "${2:-}" == "--no-assets" ]]; then
  SYNC_ASSETS=0
fi
ORIGIN="${WEB_PLAYER_ORIGIN:-https://stream.5ifly.art}"
ORIGIN="${ORIGIN%/}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST=/opt/listening-room-web
STAMP="$(date +%Y%m%d-%H%M%S)"

echo "== 1. 单元与集成回归测试并构建 =="
(cd "$ROOT/server" && cargo test --release --lib -q && cargo test --release --test regression -- --test-threads=4 -q && cargo build --release -q)

if [[ "$SYNC_ASSETS" == "1" ]]; then
  echo "== 2. 重建、测试并同步前端静态资源 =="
  REMOTE_DIR="$ROOT/android/app/src/main/assets/remote"
  ROOM_WEBP="$ROOT/android/app/src/main/res/drawable-nodpi/listening_room.webp"
  ADMIN_DIST="$ROOT/backend/admin_ui/dist"
  (cd "$REMOTE_DIR" && node build.js && npm test --silent)
  if [[ -d "$ROOT/admin-web" ]]; then
    if command -v pnpm >/dev/null 2>&1; then
      (cd "$ROOT/admin-web" && pnpm build && node --experimental-strip-types --test test/download-progress.test.mjs)
    else
      (cd "$ROOT/admin-web" && npm run build && node --experimental-strip-types --test test/download-progress.test.mjs)
    fi
  fi
  ssh "$HOST" "mkdir -p $DEST/assets $DEST/backend/admin_ui/dist && rm -rf $DEST/assets.bak-$STAMP $DEST/backend/admin_ui/dist.bak-$STAMP && cp -a $DEST/assets $DEST/assets.bak-$STAMP && cp -a $DEST/backend/admin_ui/dist $DEST/backend/admin_ui/dist.bak-$STAMP && ls -1dt $DEST/assets.bak-* 2>/dev/null | tail -n +4 | xargs -r rm -rf && ls -1dt $DEST/backend/admin_ui/dist.bak-* 2>/dev/null | tail -n +4 | xargs -r rm -rf"
  rsync -az --delete \
    --include='index.html' --include='app.js' --include='room.webp' --exclude='*' \
    "$REMOTE_DIR/" "$HOST:$DEST/assets/"
  if [[ -f "$ROOM_WEBP" ]]; then
    scp -q "$ROOM_WEBP" "$HOST:$DEST/assets/room.webp"
  fi
  rsync -az "$REMOTE_DIR/../classical/portraits/" "$HOST:$DEST/assets/portraits/"
  if [[ -d "$ADMIN_DIST" ]]; then
    rsync -az --delete "$ADMIN_DIST/" "$HOST:$DEST/backend/admin_ui/dist/"
  fi
fi

echo "== 3. 上传二进制与 systemd 单元 =="
ssh "$HOST" "sudo mkdir -p $DEST/bin && if [ -f $DEST/bin/listening-room ]; then sudo cp -a $DEST/bin/listening-room $DEST/bin/listening-room.bak-$STAMP; fi && ls -1t $DEST/bin/listening-room.bak-* 2>/dev/null | tail -n +4 | xargs -r sudo rm -f"
scp -q "$ROOT/server/target/release/listening-room" "$HOST:/tmp/listening-room-$STAMP"
ssh "$HOST" "/tmp/listening-room-$STAMP --help >/dev/null" || { echo "!! 二进制文件无法在目标机运行"; exit 1; }
scp -q "$ROOT/server/listening-room.service" "$HOST:/tmp/listening-room-$STAMP.service"
ssh "$HOST" "sudo install -m 0755 /tmp/listening-room-$STAMP $DEST/bin/listening-room && sudo install -m 0644 /tmp/listening-room-$STAMP.service /etc/systemd/system/listening-room.service && rm -f /tmp/listening-room-$STAMP*"

rollback() {
  echo "!! 验证失败，执行回滚"
  ssh "$HOST" "if [ -d $DEST/assets.bak-$STAMP ]; then rm -rf $DEST/assets && mv $DEST/assets.bak-$STAMP $DEST/assets; fi; if [ -d $DEST/backend/admin_ui/dist.bak-$STAMP ]; then rm -rf $DEST/backend/admin_ui/dist && mv $DEST/backend/admin_ui/dist.bak-$STAMP $DEST/backend/admin_ui/dist; fi; if [ -f $DEST/bin/listening-room.bak-$STAMP ]; then sudo install -m 0755 $DEST/bin/listening-room.bak-$STAMP $DEST/bin/listening-room && sudo systemctl restart listening-room; else sudo systemctl stop listening-room; sudo systemctl disable listening-room; sudo systemctl enable --now listening-room-web; fi; sudo journalctl -u listening-room -n 30 --no-pager"
  exit 1
}

echo "== 4. 重启服务并检查反向代理 =="
ssh "$HOST" "sudo systemctl daemon-reload && sudo systemctl stop listening-room-web 2>/dev/null || true; sudo systemctl disable listening-room-web 2>/dev/null || true; sudo systemctl enable listening-room && sudo systemctl restart listening-room && for i in \$(seq 1 60); do curl -fsS -m 2 http://127.0.0.1:8880/health >/dev/null 2>&1 && break; sleep 0.5; done && sudo systemctl is-active --quiet listening-room && sudo systemctl is-active --quiet caddy" || rollback

echo "== 5. 线上回归验证 ($ORIGIN) =="
boot=$(curl -fsS -m 15 "$ORIGIN/account/bootstrap") || rollback
[[ "$boot" == *'"isAdmin"'* ]] || rollback
[[ "$(curl -s -m 15 -o /dev/null -w '%{http_code}' "$ORIGIN/admin/api/overview")" == 401 ]] || rollback
[[ "$(curl -s -m 15 -o /dev/null -w '%{http_code}' "$ORIGIN/metrics")" == 401 ]] || rollback
[[ "$(curl -s -m 15 -o /dev/null -w '%{http_code}' "$ORIGIN/artwork/m/probe_nonexistent_tok000.jpg")" == 404 ]] || rollback
[[ "$(curl -fsS -m 15 "$ORIGIN/health")" == '{"ok":true}' ]] || rollback
[[ "$(curl -s -m 15 -o /dev/null -w '%{http_code}' "$ORIGIN/")" == 200 ]] || rollback
metrics=$(ssh "$HOST" "curl -fsS -m 10 http://127.0.0.1:8880/metrics") || rollback
[[ "$metrics" == *'"rssBytes"'* ]] || rollback
echo "✅ Rust 后端已上线：$ORIGIN （旧二进制备份后缀 bak-$STAMP）"
echo "   实时指标：$(echo "$metrics" | tr -d '\n' | cut -c1-240)"
