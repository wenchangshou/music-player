#!/usr/bin/env python3
"""
Detect and losslessly repair FLAC files corrupted by the `lofty 0.22.4` write bug.

Bug signature (lofty-0.22.4/src/flac/write.rs lines 79 & 112):
  When a FLAC lacks a trailing PADDING block, lofty sets `last_block_info.1 = end - start`
  instead of `start`, then writes `last_hdr & 0x7F` to `file_bytes[end - start]` (often
  overwriting byte 0 of the first FLAC audio frame `0xFF` -> `btype`), leaves `is_last=1`
  on the previous last block (e.g. SEEKTABLE 0x83), and splices a 1024-byte PADDING block
  (`81 00 04 00` + 1024 zero bytes) right before the audio frames.

Safety guarantees:
  1. Only touches files matching the exact lofty 0.22.4 signature.
  2. Applies minimal 1-byte or 2-byte restoration to a local /tmp copy first.
  3. Verifies the ENTIRE audio stream with `ffmpeg -v error -i <fixed> -f null -`
     (must exit 0 with empty stderr) BEFORE overwriting the target file.
  4. Writes checkpoint JSON so interrupted runs resume cleanly.
"""
import argparse
import base64
import datetime
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request

_CD2_DAV = None


def _get_cd2_dav():
    global _CD2_DAV
    if _CD2_DAV is not None:
        return _CD2_DAV
    try:
        con = sqlite3.connect("file:/hdd-data/tidal-downloads/work/web-player-data/web_player.sqlite3?mode=ro", uri=True)
        cfg = json.loads(con.execute("SELECT config_json FROM sources WHERE id='src_9269475862'").fetchone()[0])
        con.close()
        base = cfg["url"].rstrip("/")
        auth = "Basic " + base64.b64encode((cfg["username"] + ":" + cfg["password"]).encode()).decode()
        _CD2_DAV = (base, auth)
    except Exception:
        _CD2_DAV = ("", "")
    return _CD2_DAV


def inspect_flac_head(path: str):
    """Seek-based FLAC header probe: skips cover/picture payloads via seek(), reading only ~1.1 KB total."""
    with open(path, "rb") as f:
        magic = f.read(4)
        if magic != b"fLaC":
            return {"status": "not_flac"}
        pos = 4
        last_pos = None
        last_hdr = None
        for _ in range(128):
            hdr = f.read(4)
            if len(hdr) < 4:
                return {"status": "truncated_meta"}
            h = hdr[0]
            is_last = bool(h & 0x80)
            btype = h & 0x7F
            if btype == 127:
                return {"status": "invalid_block_type"}
            blen = (hdr[1] << 16) | (hdr[2] << 8) | hdr[3]
            if is_last:
                last_pos = pos
                last_hdr = h
                pos += 4 + blen
                f.seek(pos)
                break
            pos += 4 + blen
            f.seek(pos)

        if last_pos is None:
            return {"status": "truncated_meta"}
        tail = f.read(1032)

    if len(tail) < 2:
        return {"status": "truncated_audio"}

    # Exact lofty 0.22.4 signature: after is_last=1 block, a 1024-byte PADDING block (`81 00 04 00`)
    if (
        len(tail) >= 1030
        and tail[0:4] == b"\x81\x00\x04\x00"
        and tail[4:1028] == b"\x00" * 1024
    ):
        audio_pos = pos + 1028
        sync = tail[1028:1030]
        btype = last_hdr & 0x7F
        if sync[0] == btype and (sync[1] & 0xFC) == 0xF8:
            return {
                "status": "corrupt_2byte",
                "last_pos": last_pos,
                "last_hdr": last_hdr,
                "audio_pos": audio_pos,
                "sync_hex": sync.hex(),
            }
        if sync[0] == 0xFF and (sync[1] & 0xFC) == 0xF8:
            return {
                "status": "corrupt_1byte",
                "last_pos": last_pos,
                "last_hdr": last_hdr,
                "audio_pos": audio_pos,
                "sync_hex": sync.hex(),
            }
        return {
            "status": "anomaly_padding",
            "last_pos": last_pos,
            "last_hdr": last_hdr,
            "audio_pos": audio_pos,
            "sync_hex": sync.hex(),
        }

    # Check normal audio sync
    if tail[0] == 0xFF and (tail[1] & 0xFC) == 0xF8:
        return {"status": "ok"}

    return {
        "status": "anomaly_sync",
        "last_pos": last_pos,
        "last_hdr": last_hdr,
        "audio_pos": pos,
        "sync_hex": tail[:8].hex(),
    }


def repair_one(path: str, info: dict, dry_run: bool = False):
    """Download/read full file, apply 1- or 2-byte patch, verify full ffmpeg decode, replace."""
    status = info["status"]
    if status not in ("corrupt_2byte", "corrupt_1byte"):
        return False, f"skip:{status}"

    if dry_run:
        return True, f"dry_run:{status}"

    with open(path, "rb") as f:
        data = bytearray(f.read())

    last_pos = info["last_pos"]
    audio_pos = info["audio_pos"]
    if len(data) <= audio_pos + 2:
        return False, "file_too_short"
    if data[last_pos] != info["last_hdr"]:
        return False, "header_changed"

    data[last_pos] &= 0x7F
    if status == "corrupt_2byte":
        data[audio_pos] = 0xFF

    fd, tmp_local = tempfile.mkstemp(prefix="lofty_fix_", suffix=".flac")
    try:
        with os.fdopen(fd, "wb") as tf:
            tf.write(data)
        pr = subprocess.run(
            ["ffmpeg", "-hide_banner", "-v", "error", "-i", tmp_local, "-f", "null", "-"],
            capture_output=True,
            text=True,
            timeout=180,
        )
        if pr.returncode != 0 or pr.stderr.strip():
            return False, f"ffmpeg_verify_failed(rc={pr.returncode}): {pr.stderr.strip()[:200]}"

        # For CloudDrive2 FUSE paths, upload cleanly via CloudDrive2 local WebDAV PUT
        # (avoids FUSE `.tmp` + `os.replace` racing with CloudDrive2's async upload queue).
        cd2_prefix = "/home/wcs/115/CloudDrive/"
        if path.startswith(cd2_prefix):
            dav_base, dav_auth = _get_cd2_dav()
            if dav_base:
                rel = "/115open/" + path[len(cd2_prefix):].lstrip("/")
                enc = "/".join(urllib.parse.quote(seg, safe="") for seg in rel.split("/") if seg)
                url = f"{dav_base}/{enc}"
                req = urllib.request.Request(
                    url,
                    data=bytes(data),
                    method="PUT",
                    headers={
                        "Authorization": dav_auth,
                        "Content-Type": "audio/flac",
                        "Content-Length": str(len(data)),
                    },
                )
                with urllib.request.urlopen(req, timeout=180) as resp:
                    if resp.status not in (200, 201, 204):
                        return False, f"cd2_put_http_{resp.status}"
                return True, f"repaired:{status}"

        # Local disk: atomic same-dir temp + os.replace
        target_dir = os.path.dirname(path)
        target_name = os.path.basename(path)
        tmp_dst = os.path.join(target_dir, f".{target_name}.loftyfix")
        try:
            shutil.copyfile(tmp_local, tmp_dst)
            if os.path.getsize(tmp_dst) != len(data):
                raise IOError("size mismatch after copy to tmp_dst")
            os.replace(tmp_dst, path)
        except OSError:
            try:
                if os.path.exists(tmp_dst):
                    os.remove(tmp_dst)
            except OSError:
                pass
            with open(path, "wb") as out_f:
                out_f.write(data)
            if os.path.getsize(path) != len(data):
                return False, "size_mismatch_after_inplace_write"
        return True, f"repaired:{status}"
    finally:
        try:
            os.remove(tmp_local)
        except OSError:
            pass


def collect_from_db(db_path: str, roots: list[str]):
    con = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    row = con.execute("SELECT value FROM kv_store WHERE key='download_jobs_v1'").fetchone()
    con.close()
    jobs = json.loads((row[0] if row else "[]") or "[]")
    found = []
    seen = set()
    for j in jobs:
        if j.get("state") != "complete":
            continue
        sp = (j.get("savedPath") or "").strip().lstrip("/")
        if not sp.lower().endswith(".flac"):
            continue
        for r in roots:
            cand = os.path.join(r, sp)
            if cand not in seen and os.path.isfile(cand):
                seen.add(cand)
                found.append(cand)
                break
    return found


def collect_by_walk(roots: list[str], since_ts: float):
    found = []
    for root in roots:
        if not os.path.isdir(root):
            continue
        for dp, _, fns in os.walk(root):
            for fn in sorted(fns):
                if not fn.lower().endswith(".flac"):
                    continue
                p = os.path.join(dp, fn)
                if since_ts > 0:
                    try:
                        if os.stat(p).st_mtime < since_ts:
                            continue
                    except OSError:
                        continue
                found.append(p)
    return found


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--path", action="append", default=[], help="Specific file or directory to scan/repair")
    ap.add_argument("--from-db", default="", help="Collect savedPath FLACs from web_player.sqlite3 download_jobs_v1")
    ap.add_argument("--root", action="append", default=[], help="CloudDrive root directories")
    ap.add_argument("--since", default="", help="Only scan files with mtime >= YYYY-MM-DD")
    ap.add_argument("--dry-run", action="store_true", help="Scan only, do not modify files")
    ap.add_argument("--delay", type=float, default=0.15, help="Polite sleep between files (seconds)")
    ap.add_argument("--checkpoint", default="", help="Path to JSON checkpoint file")
    args = ap.parse_args()

    since_ts = 0.0
    if args.since:
        since_ts = datetime.datetime.strptime(args.since, "%Y-%m-%d").timestamp()

    targets = []
    seen = set()
    for p in args.path:
        if os.path.isfile(p):
            if p not in seen:
                seen.add(p)
                targets.append(p)
        elif os.path.isdir(p):
            for f in collect_by_walk([p], since_ts):
                if f not in seen:
                    seen.add(f)
                    targets.append(f)

    if args.from_db and args.root:
        for f in collect_from_db(args.from_db, args.root):
            if f not in seen:
                seen.add(f)
                targets.append(f)
    elif args.root and not args.path:
        for f in collect_by_walk(args.root, since_ts):
            if f not in seen:
                seen.add(f)
                targets.append(f)

    done_map = {}
    if args.checkpoint and os.path.isfile(args.checkpoint):
        try:
            with open(args.checkpoint, "r", encoding="utf-8") as cf:
                done_map = json.load(cf)
        except Exception:
            done_map = {}

    print(f"Total candidate FLACs: {len(targets)} (already checkpointed: {len(done_map)})", flush=True)
    counts = {"ok": 0, "repaired": 0, "corrupt_dry": 0, "failed": 0, "anomaly": 0, "skipped_cp": 0}

    def save_cp():
        if not args.checkpoint:
            return
        tmp_cp = args.checkpoint + ".tmp"
        with open(tmp_cp, "w", encoding="utf-8") as cf:
            json.dump(done_map, cf, ensure_ascii=False, indent=2)
        os.replace(tmp_cp, args.checkpoint)

    t0 = time.time()
    for idx, p in enumerate(targets, 1):
        prev = done_map.get(p)
        if prev in ("ok", "repaired:corrupt_2byte", "repaired:corrupt_1byte"):
            counts["skipped_cp"] += 1
            continue
        try:
            info = inspect_flac_head(p)
            st = info["status"]
            if st == "ok":
                counts["ok"] += 1
                done_map[p] = "ok"
            elif st in ("corrupt_2byte", "corrupt_1byte"):
                ok, msg = repair_one(p, info, dry_run=args.dry_run)
                if ok:
                    if args.dry_run:
                        counts["corrupt_dry"] += 1
                    else:
                        counts["repaired"] += 1
                        done_map[p] = msg
                    print(f"[{idx}/{len(targets)}] {msg}: {p}", flush=True)
                else:
                    counts["failed"] += 1
                    done_map[p] = f"FAIL:{msg}"
                    print(f"[{idx}/{len(targets)}] FAIL {msg}: {p}", flush=True)
            else:
                counts["anomaly"] += 1
                done_map[p] = f"ANOMALY:{st}:{info.get('sync_hex', '')}"
                print(f"[{idx}/{len(targets)}] ANOMALY {info}: {p}", flush=True)
        except Exception as e:
            counts["failed"] += 1
            print(f"[{idx}/{len(targets)}] ERROR {e}: {p}", flush=True)

        if idx % 25 == 0:
            save_cp()
            elapsed = time.time() - t0
            print(
                f"--- Progress {idx}/{len(targets)} ({elapsed:.0f}s): {counts}",
                flush=True,
            )
        if args.delay > 0:
            time.sleep(args.delay)

    save_cp()
    print(f"DONE in {time.time() - t0:.1f}s: {counts}", flush=True)


if __name__ == "__main__":
    main()
