#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
DATA_DIR="${WEB_PLAYER_DATA_DIR:-/hdd-data/tidal-downloads/work/web-player-data}"
ENV_FILE="$DATA_DIR/webplayer.env"

mkdir -p "$DATA_DIR"
if [[ -f "$ENV_FILE" ]]; then
  set -a
  # shellcheck disable=SC1090
  source "$ENV_FILE"
  set +a
fi

exec /hdd-data/tidal-downloads/work/venv/bin/python \
  "$REPO_DIR/backend/web_player_server.py" \
  --host "${WEB_PLAYER_HOST:-0.0.0.0}" \
  --port "${WEB_PLAYER_PORT:-8880}" \
  --data-dir "$DATA_DIR"
