#!/usr/bin/env bash
# Deploy the standalone lossless web streaming server (backend + Vue 3 admin_ui/dist + web remote assets)
# to a remote server running listening-room-web.service, with backup and automatic rollback.
# Usage: WEB_PLAYER_ORIGIN=https://stream.5ifly.art scripts/deploy_web_player.sh ubuntu@5ifly.art
set -euo pipefail

HOST="${1:?Provide an SSH target, e.g. ubuntu@5ifly.art}"
ORIGIN="${WEB_PLAYER_ORIGIN:-https://stream.5ifly.art}"
ORIGIN="${ORIGIN%/}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
STAMP="$(date +%Y%m%d-%H%M%S)"
DEST="${WEB_PLAYER_DEST:-/opt/listening-room-web}"
BACKEND_DEST="$DEST/backend"
ASSETS_DEST="$DEST/assets"
STAGE="/tmp/listening-room-web-stage-$STAMP"

echo "== 1. 本地构建 Vue 3 管理后台与 Web Remote =="
(cd "$ROOT/admin-web" && ./node_modules/.bin/vue-tsc --noEmit && ./node_modules/.bin/vite build)
(cd "$ROOT/android/app/src/main/assets/remote" && node build.js)

if grep -rnE 'apiKey[[:space:]]*:[[:space:]]*"[^"]+"|sk-[A-Za-z0-9]{16,}' \
    "$ROOT/android/app/src/main/assets/remote/src/"*.js \
    "$ROOT/android/app/src/main/assets/remote/index.html" \
    "$ROOT/admin-web/src/"; then
  echo "!! 前端静态文件中疑似存在硬编码 API 密钥，已中止部署"
  exit 1
fi

echo "== 2. 检查远程目录 =="
ssh "$HOST" "test -d '$BACKEND_DEST' && test -d '$ASSETS_DEST' && test -f '$BACKEND_DEST/web_player_server.py'" || {
  echo "!! 远程目录 $DEST 结构不完整，已中止"
  exit 1
}

echo "== 3. 备份线上文件 =="
ssh "$HOST" "set -e
mkdir -p '$STAGE/backend/admin_ui/dist/assets' '$STAGE/assets'
cp -a '$BACKEND_DEST/web_player_server.py' '$BACKEND_DEST/web_player_server.py.bak-$STAMP'
cp -a '$BACKEND_DEST/library_mirror.py' '$BACKEND_DEST/library_mirror.py.bak-$STAMP'
cp -a '$ASSETS_DEST/index.html' '$ASSETS_DEST/index.html.bak-$STAMP'
cp -a '$ASSETS_DEST/app.js' '$ASSETS_DEST/app.js.bak-$STAMP'
if [ -d '$BACKEND_DEST/admin_ui' ]; then
  cp -a '$BACKEND_DEST/admin_ui' '$BACKEND_DEST/admin_ui.bak-$STAMP'
fi"

rollback() {
  echo "!! 部署或验证失败，正在回滚到 $STAMP 备份..."
  ssh "$HOST" "set +e
rm -rf '$STAGE'
mv -f '$BACKEND_DEST/web_player_server.py.bak-$STAMP' '$BACKEND_DEST/web_player_server.py'
mv -f '$BACKEND_DEST/library_mirror.py.bak-$STAMP' '$BACKEND_DEST/library_mirror.py'
mv -f '$ASSETS_DEST/index.html.bak-$STAMP' '$ASSETS_DEST/index.html'
mv -f '$ASSETS_DEST/app.js.bak-$STAMP' '$ASSETS_DEST/app.js'
if [ -d '$BACKEND_DEST/admin_ui.bak-$STAMP' ]; then
  rm -rf '$BACKEND_DEST/admin_ui'
  mv '$BACKEND_DEST/admin_ui.bak-$STAMP' '$BACKEND_DEST/admin_ui'
else
  rm -rf '$BACKEND_DEST/admin_ui'
fi
sudo systemctl restart listening-room-web
sudo journalctl -u listening-room-web -n 30 --no-pager"
  exit 1
}

echo "== 4. 上传新版本文件 =="
BACKEND_MODS=(
  web_player_server.py
  library_mirror.py
  network_sources.py
  download_manager.py
  audio_probe.py
  peq_service.py
  library_health.py
  archive_manager.py
  lyrics_ai.py
  relay_hub.py
  central_bridge.py
  streaming_services.py
  album_labels.py
)
for f in "${BACKEND_MODS[@]}"; do
  [ -f "$ROOT/backend/$f" ] && scp -q "$ROOT/backend/$f" "$HOST:$STAGE/backend/" || rollback
done
scp -q -r "$ROOT/backend/admin_ui/dist/"* "$HOST:$STAGE/backend/admin_ui/dist/" || rollback
scp -q "$ROOT/android/app/src/main/assets/remote/index.html" "$ROOT/android/app/src/main/assets/remote/app.js" "$HOST:$STAGE/assets/" || rollback

ssh "$HOST" "set -e
for f in '$STAGE/backend/'*.py; do
  install -m 0644 \"\$f\" '$BACKEND_DEST/'\"\$(basename \"\$f\")\"
done
rm -rf '$BACKEND_DEST/admin_ui/dist'
mkdir -p '$BACKEND_DEST/admin_ui/dist/assets'
install -m 0644 '$STAGE/backend/admin_ui/dist/index.html' '$BACKEND_DEST/admin_ui/dist/index.html'
install -m 0644 '$STAGE/backend/admin_ui/dist/assets/'* '$BACKEND_DEST/admin_ui/dist/assets/'
install -m 0644 '$STAGE/assets/index.html' '$STAGE/assets/app.js' '$ASSETS_DEST/'
rm -rf '$STAGE'" || rollback

echo "== 5. 重启 listening-room-web.service =="
ssh "$HOST" "sudo systemctl restart listening-room-web && sleep 2 && sudo systemctl is-active listening-room-web" || rollback

echo "== 6. 线上健康与路由验证 ($ORIGIN) =="
boot=$(curl -fsS -m 15 "$ORIGIN/account/bootstrap")
echo "bootstrap:  $boot"
[[ "$boot" == *'"isAdmin"'* && "$boot" == *'"role"'* ]] || { echo "!! bootstrap 缺少 role/isAdmin 字段"; rollback; }

front_code=$(curl -s -m 15 -o /dev/null -w "%{http_code}" "$ORIGIN/")
admin_html=$(curl -fsS -m 15 "$ORIGIN/admin")
api_code=$(curl -s -m 15 -o /dev/null -w "%{http_code}" "$ORIGIN/admin/api/overview")
js_asset=$(printf '%s' "$admin_html" | grep -oE '/admin/assets/[^"]+\.js' | head -n 1)
css_asset=$(printf '%s' "$admin_html" | grep -oE '/admin/assets/[^"]+\.css' | head -n 1)
js_code=$(curl -s -m 15 -o /dev/null -w "%{http_code}" "$ORIGIN$js_asset")
css_code=$(curl -s -m 15 -o /dev/null -w "%{http_code}" "$ORIGIN$css_asset")
echo "/ -> HTTP $front_code | /admin -> 200 | $js_asset -> $js_code | $css_asset -> $css_code | /admin/api/overview (unauth) -> $api_code"
[[ "$front_code" == "200" && -n "$js_asset" && "$js_code" == "200" && -n "$css_asset" && "$css_code" == "200" && "$api_code" == "401" ]] || rollback

curl -fsS -m 15 "$ORIGIN/app.js" | cmp -s "$ROOT/android/app/src/main/assets/remote/app.js" - || { echo "!! 线上 app.js 与本地发布版本不一致"; rollback; }

echo "== 7. 检查管理员角色与用户表 =="
ssh "$HOST" "sqlite3 '$DEST/data/web_accounts.sqlite3' 'SELECT username, role, disabled FROM users;'"

echo "✅ Vue 3 管理后台部署成功：$ORIGIN/admin （备份后缀：bak-$STAMP）"
