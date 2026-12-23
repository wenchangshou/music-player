#!/usr/bin/env python3
"""
Safe MCP client for previewing, batch-importing (146 works), spot-checking,
and rolling back Classical Guide work introductions via `classical_guide_manage`.

Credentials are NEVER printed or stored; pass MCP_TOKEN via environment variable:
  MCP_TOKEN='<token>' python3 tools/import_classical_guide_mcp.py --url http://<host>:8880/mcp --preview
  MCP_TOKEN='<admin_token>' python3 tools/import_classical_guide_mcp.py --url http://<host>:8880/mcp --apply
"""

import argparse
import json
import os
import sys
import urllib.error
import urllib.request
from pathlib import Path

DEFAULT_GUIDE_PATH = (
    Path(__file__).resolve().parent.parent
    / "android/app/src/main/assets/classical/guide.json"
)


def load_guide_items(guide_path: Path):
    data = json.loads(guide_path.read_text(encoding="utf-8"))
    items = []
    for c in data.get("composers", []):
        ck = str(c.get("key", "")).strip()
        for w in c.get("works", []):
            code = str(w.get("code", "")).strip()
            intro = str(w.get("introduction", "")).strip()
            if ck and code and intro:
                items.append(
                    {
                        "composerKey": ck,
                        "code": code,
                        "introduction": intro,
                    }
                )
    return items


def mcp_call(url: str, token: str, tool: str, arguments: dict, timeout: float = 30.0):
    payload = {
        "jsonrpc": "2.0",
        "id": 1,
        "method": "tools/call",
        "params": {"name": tool, "arguments": arguments},
    }
    raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=raw,
        method="POST",
        headers={
            "Content-Type": "application/json",
            "Accept": "application/json",
            "Authorization": f"Bearer {token}",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"HTTP {e.code}: {detail}") from e
    if "error" in body:
        err = body["error"]
        raise RuntimeError(f"MCP error {err.get('code')}: {err.get('message')}")
    res = body.get("result", {})
    sc = res.get("structuredContent")
    if sc is None:
        text = "".join(c.get("text", "") for c in res.get("content", []))
        sc = json.loads(text) if text else {}
    if res.get("isError"):
        raise RuntimeError(f"Tool error: {json.dumps(sc, ensure_ascii=False)}")
    return sc


def main():
    ap = argparse.ArgumentParser(
        description="Preview / batch-import / verify 146 Classical Guide introductions via MCP."
    )
    ap.add_argument("--url", required=True, help="Listening Room MCP endpoint, e.g. http://192.168.11.19:8880/mcp")
    ap.add_argument("--guide", default=str(DEFAULT_GUIDE_PATH), help="Path to guide.json")
    ap.add_argument("--operator", default="guide-import-cli", help="Audit operator label")
    mode = ap.add_mutually_exclusive_group()
    mode.add_argument("--preview", action="store_true", help="Read-only preview (default)")
    mode.add_argument("--apply", action="store_true", help="Preview then atomically apply all introductions with optimistic lock")
    mode.add_argument("--rollback", metavar="BATCH_ID", nargs="?", const="", help="Rollback a batchId (or latest if omitted)")
    ap.add_argument("--force", action="store_true", help="Force rollback on conflict (only with --rollback)")
    args = ap.parse_args()

    token = os.environ.get("MCP_TOKEN", "").strip()
    if not token:
        print("Error: set MCP_TOKEN environment variable before running (never pass token on CLI).", file=sys.stderr)
        return 2

    if args.rollback is not None:
        rb_args = {"action": "rollback", "confirm": True, "operator": args.operator}
        if args.rollback:
            rb_args["batch_id"] = args.rollback
        if args.force:
            rb_args["force"] = True
        prev_args = dict(rb_args, preview=True)
        prev_args.pop("confirm", None)
        prev = mcp_call(args.url, token, "classical_guide_manage", prev_args)
        print(f"[rollback preview] batchId={prev.get('batchId')} restored={prev.get('restored')} conflicts={prev.get('conflicts')}")
        if prev.get("conflicts", 0) > 0 and not args.force:
            print("Aborted: conflicts detected. Re-run with --force only if you intend to overwrite newer edits.", file=sys.stderr)
            return 1
        res = mcp_call(args.url, token, "classical_guide_manage", rb_args)
        print(json.dumps(res, ensure_ascii=False, indent=2))
        return 0

    items = load_guide_items(Path(args.guide))
    print(f"Loaded {len(items)} introductions from {args.guide}")
    if not items:
        print("No introductions found.", file=sys.stderr)
        return 1

    prev = mcp_call(args.url, token, "classical_guide_manage", {"action": "preview", "items": items})
    counts = prev.get("counts", {})
    guide_rev = prev.get("guideRevision")
    print(
        f"[preview] guideRevision={guide_rev} canApply={prev.get('canApply')} "
        f"added={counts.get('added')} updated={counts.get('updated')} unchanged={counts.get('unchanged')} "
        f"duplicate={counts.get('duplicate')} unmatched={counts.get('unmatched')} "
        f"conflict={counts.get('conflict')} invalid={counts.get('invalid')}"
    )
    for k in ("duplicates", "unmatched", "conflicts", "invalid"):
        if prev.get(k):
            print(f"  {k}: {json.dumps(prev[k][:10], ensure_ascii=False)}")

    if not args.apply:
        return 0

    if not prev.get("canApply"):
        if counts.get("unchanged") == len(items):
            print("All introductions are already up to date on the server.")
            return 0
        print("Cannot apply: resolve preview errors above first.", file=sys.stderr)
        return 1

    applied = mcp_call(
        args.url,
        token,
        "classical_guide_manage",
        {
            "action": "apply",
            "items": items,
            "expected_revision": guide_rev,
            "operator": args.operator,
            "confirm": True,
        },
    )
    print(
        f"[applied] batchId={applied.get('batchId')} "
        f"guideRevision={applied.get('guideRevision')} "
        f"added={applied.get('added')} updated={applied.get('updated')} unchanged={applied.get('unchanged')}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
