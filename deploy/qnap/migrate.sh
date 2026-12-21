#!/usr/bin/env bash
# Run on the trusted workstation with SSH access, not inside the QNAP container.
set -euo pipefail
umask 077
dest=${1:?Usage: bash migrate.sh NEW_DIRECTORY}
host=${SSH_TARGET:-ubuntu@5ifly.art}
mkdir -m 700 "$dest"
cd "$dest"
mkdir data config
remote=(ssh -o BatchMode=yes -o StrictHostKeyChecking=yes "$host")
"${remote[@]}" 'cd /opt/listening-room-web/data && python3 -' <<'PY' | tar -xzf - --no-same-owner -C data
import sqlite3, tempfile, pathlib, tarfile, sys
with tempfile.TemporaryDirectory() as tmp:
    with tarfile.open(fileobj=sys.stdout.buffer,mode="w|gz",compresslevel=2) as out:
        for name in ("web_player.sqlite3","web_accounts.sqlite3","library_mirror.sqlite3","relay_mirror.db"):
            src=sqlite3.connect(f"file:{name}?mode=ro",uri=True)
            path=pathlib.Path(tmp)/name
            dst=sqlite3.connect(path)
            src.backup(dst,pages=1024)
            dst.close()
            src.close()
            out.add(path,arcname=name)
            path.unlink()
        folder=pathlib.Path("mirror_artwork")
        if folder.is_dir() and not folder.is_symlink():
            out.add(folder,filter=lambda f:f if f.isdir() or f.isfile() else None)
PY
"${remote[@]}" 'sudo -n cat /etc/tidal-relay/config.json' >config/config.json
python3 - <<'PY'
import json,sqlite3,pathlib
json.load(open("config/config.json"))
for p in pathlib.Path('data').glob('*.*'):
    if p.suffix in ('.db','.sqlite3'):
        db=sqlite3.connect(p)
        if db.execute('pragma quick_check').fetchall()!=[('ok',)]:
            raise RuntimeError(p)
        db.close()
db=sqlite3.connect('data/web_player.sqlite3')
with db, open('check.sh','w') as script:
    import shlex
    print('set -eu\nbad=0\ntotal=0\ncheck() { total=$((total+1)); if [ ! -f "$1" ] || [ ! -r "$1" ]; then echo "缺失或不可读 $1"; bad=$((bad+1)); fi; }',file=script)
    for sid,kind,raw in db.execute("select id,kind,config_json from sources").fetchall():
        path=pathlib.PurePosixPath(json.loads(raw).get("subpath",""))
        if kind!='webdav' or path.parts[:2]!=('/','115') or '..' in path.parts:
            raise ValueError(sid)
        root=pathlib.PurePosixPath('/music',*path.parts[2:])
        rows=db.execute("select rel_path from source_tracks where source_id=?",(sid,)).fetchall()
        for rel, in rows:
            if rel.startswith('/') or '..' in pathlib.PurePosixPath(rel).parts:
                raise ValueError(sid)
            print('check',shlex.quote(str(root/rel)),file=script)
        print(sid,len(rows),root)
        db.execute("update sources set kind='local',rate_limited=0,config_json=?,last_error='' where id=?",(json.dumps({'path':str(root)}),sid))
    print('echo "检查 $total 条，缺失或不可读 $bad 条"\ntest "$bad" -eq 0',file=script)
db.close()
PY
cat >compose.yaml <<'YAML'
version: "3.8"
services:
  listening-room:
    image: listening-room:qnap-amd64
    restart: unless-stopped
    ports:
      - "8880:8880"
    volumes:
      - /share/Container/listening-room/data:/data
      - /share/Container/listening-room/config:/config:ro
      - /share/Container/listening-room/check.sh:/check.sh:ro
      - /share/Music:/music:ro
    environment:
      TIDAL_RELAY_CONFIG: /config/config.json
YAML
echo '迁移副本已完成。修改 compose.yaml 的主机路径后再部署。'
