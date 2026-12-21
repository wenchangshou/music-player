#!/usr/bin/env python3
"""
Polite, resumable, lossless batch repair runner for 115 CloudDrive2 FLAC files
affected by the `lofty 0.22.4` metadata write bug.

- Maps all completed FLAC downloads from local `download_jobs_v1` using both
  prod `source_tracks` (/tmp/prod_source_tracks_map.json) and local `source_tracks`
  (zero blind FUSE directory probing).
- Prioritizes Qobuz downloads first (highest hit rate), with Toundra at the front.
- Uses steady pacing to stay below 115 Open API burst limits.
- Probes track 1 of each album (~1.1 KB via seek); if corrupted, repairs every track
  in that album with full `ffmpeg -v error` verification before overwriting.
- Checkpoints every file to `/hdd-data/tidal-downloads/work/lofty_repair_report.json`.
"""
import json
import os
import sqlite3
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from repair_lofty_flac import inspect_flac_head, repair_one

LOCAL_DB = "/hdd-data/tidal-downloads/work/web-player-data/web_player.sqlite3"
PROD_MAP = "/tmp/prod_source_tracks_map.json"
CHECKPOINT = "/hdd-data/tidal-downloads/work/lofty_repair_report.json"

PROD_SRC_MOUNT = {
    "src_373bf72751": "/home/wcs/115/CloudDrive/music/Standard",
    "src_d4cc21a45d": "/home/wcs/115/CloudDrive/music/Classical",
    "src_115_music_dl": "/home/wcs/115/CloudDrive/音乐下载",
    "src_587871e617": "/home/wcs/115/CloudDrive/来自：Shanling M7/Classical",
    "src_cfe0e0d70a": "/home/wcs/115/CloudDrive/来自：Shanling M7/music",
}


def build_album_queue():
    prod_map = {}
    if os.path.isfile(PROD_MAP):
        with open(PROD_MAP, "r", encoding="utf-8") as f:
            prod_map = json.load(f)

    con = sqlite3.connect(f"file:{LOCAL_DB}?mode=ro", uri=True)
    local_src_mount = {}
    for sid, kind, cfg in con.execute("SELECT id, kind, config_json FROM sources").fetchall():
        c = json.loads(cfg or "{}")
        if kind == "local":
            local_src_mount[sid] = c.get("path", "").rstrip("/")
        else:
            sub = c.get("subpath", "").strip("/")
            if sub.startswith("115open/"):
                sub = sub[len("115open/"):]
            elif sub.startswith("115/"):
                sub = sub[len("115/"):]
            local_src_mount[sid] = "/home/wcs/115/CloudDrive/" + sub

    local_map = {}
    for sid, rp in con.execute("SELECT source_id, rel_path FROM source_tracks WHERE lower(rel_path) LIKE '%.flac'").fetchall():
        base = local_src_mount.get(sid, "")
        if base.startswith("/home/wcs/115/CloudDrive/"):
            local_map.setdefault(rp, []).append(base + "/" + rp.lstrip("/"))

    jobs = json.loads(con.execute("SELECT value FROM kv_store WHERE key='download_jobs_v1'").fetchone()[0] or "[]")
    con.close()

    albums = {}
    for j in jobs:
        if j.get("state") != "complete":
            continue
        sp = (j.get("savedPath") or "").strip().lstrip("/")
        if not sp.lower().endswith(".flac"):
            continue
        plat = j.get("source", "?")
        fulls = []
        for sid in prod_map.get(sp, []):
            base = PROD_SRC_MOUNT.get(sid)
            if base:
                fulls.append(base + "/" + sp)
        if not fulls:
            fulls = local_map.get(sp, [])
        for full in fulls:
            alb_dir = os.path.dirname(full)
            key = (alb_dir, plat)
            albums.setdefault(key, set()).add(full)

    # Order: Toundra first, then Qobuz, then NetEase, then TIDAL
    def sort_key(item):
        (alb_dir, plat), _ = item
        p_rank = 0 if "toundra" in alb_dir.lower() else (1 if plat == "Qobuz" else (2 if plat == "网易云" else 3))
        return (p_rank, alb_dir)

    ordered = [(alb_dir, plat, sorted(paths)) for (alb_dir, plat), paths in sorted(albums.items(), key=sort_key)]
    return ordered


def load_cp():
    if os.path.isfile(CHECKPOINT):
        try:
            with open(CHECKPOINT, "r", encoding="utf-8") as f:
                return json.load(f)
        except Exception:
            pass
    return {}


def save_cp(cp):
    tmp = CHECKPOINT + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(cp, f, ensure_ascii=False, indent=2)
    os.replace(tmp, CHECKPOINT)


def main():
    albums = build_album_queue()
    total_tracks = sum(len(t) for _, _, t in albums)
    cp = load_cp()
    print(f"[START] {time.strftime('%Y-%m-%d %H:%M:%S')} queued {len(albums)} albums ({total_tracks} tracks), checkpointed={len(cp)}", flush=True)

    stats = {"albums_done": 0, "albums_bad": 0, "albums_ok": 0, "repaired": 0, "ok": 0, "failed": 0, "skipped_cp": 0}
    t0 = time.time()

    for a_idx, (alb_dir, plat, tracks) in enumerate(albums, 1):
        # Skip album if all tracks already done in checkpoint
        remaining = [p for p in tracks if cp.get(p) not in ("ok", "repaired:corrupt_2byte", "repaired:corrupt_1byte")]
        if not remaining:
            stats["skipped_cp"] += len(tracks)
            stats["albums_done"] += 1
            continue

        # Probe first remaining track
        sample = remaining[0]
        try:
            info = inspect_flac_head(sample)
        except Exception as e:
            stats["failed"] += 1
            print(f"[ALB {a_idx}/{len(albums)}] PROBE_ERR ({plat}) {alb_dir}: {e}", flush=True)
            time.sleep(2.0)
            continue

        st = info["status"]
        if st == "ok":
            # Sample is clean -> mark entire album ok (same download batch)
            for p in remaining:
                cp[p] = "ok"
            stats["ok"] += len(remaining)
            stats["albums_ok"] += 1
            stats["albums_done"] += 1
            if a_idx % 10 == 0:
                save_cp(cp)
                print(f"[PROGRESS {a_idx}/{len(albums)} {time.time()-t0:.0f}s] {stats}", flush=True)
            time.sleep(0.5)
            continue

        if st not in ("corrupt_2byte", "corrupt_1byte"):
            cp[sample] = f"ANOMALY:{st}:{info.get('sync_hex', '')}"
            stats["failed"] += 1
            print(f"[ALB {a_idx}/{len(albums)}] ANOMALY ({plat}) {sample}: {info}", flush=True)
            save_cp(cp)
            time.sleep(0.5)
            continue

        # Album is affected! Repair every remaining track in this album.
        stats["albums_bad"] += 1
        alb_rep = 0
        alb_ok = 0
        alb_fail = 0
        print(f"[ALB {a_idx}/{len(albums)}] REPAIRING ({plat}, {len(remaining)} tracks) {alb_dir}", flush=True)
        for p in remaining:
            try:
                ti = info if p == sample else inspect_flac_head(p)
                if ti["status"] == "ok":
                    cp[p] = "ok"
                    stats["ok"] += 1
                    alb_ok += 1
                elif ti["status"] in ("corrupt_2byte", "corrupt_1byte"):
                    ok, msg = repair_one(p, ti, dry_run=False)
                    if ok:
                        cp[p] = msg
                        stats["repaired"] += 1
                        alb_rep += 1
                        print(f"    FIXED ({alb_rep}/{len(remaining)}) {os.path.basename(p)}", flush=True)
                    else:
                        cp[p] = f"FAIL:{msg}"
                        stats["failed"] += 1
                        alb_fail += 1
                        print(f"    FAIL {os.path.basename(p)}: {msg}", flush=True)
                else:
                    cp[p] = f"ANOMALY:{ti['status']}"
                    stats["failed"] += 1
                    alb_fail += 1
            except Exception as e:
                stats["failed"] += 1
                alb_fail += 1
                print(f"    ERR {os.path.basename(p)}: {e}", flush=True)
            time.sleep(0.5)

        stats["albums_done"] += 1
        save_cp(cp)
        print(
            f"[ALB {a_idx}/{len(albums)} DONE {time.time()-t0:.0f}s] repaired={alb_rep} ok={alb_ok} fail={alb_fail} | total={stats}",
            flush=True,
        )

    save_cp(cp)
    print(f"[FINISHED] {time.strftime('%Y-%m-%d %H:%M:%S')} elapsed={time.time()-t0:.1f}s stats={stats}", flush=True)


if __name__ == "__main__":
    main()
