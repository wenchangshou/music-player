#!/usr/bin/env python3
"""Generate a read-only physical inventory for the three approved sources.

The command prints JSON to stdout. It never moves, modifies or deletes files.
It is deliberately separate from the database index and from download jobs.
Cross-device mounts are refused. A same-device bind mount cannot be identified
by device/inode alone and requires separate verification before use.
"""

import argparse
import hashlib
import json
import os
import re
import stat
import sys

APPROVED_ROOTS = (
    "/music/music/Classical",
    "/music/music/索尼精选/古典",
    "/music/music/Classical3",
)
AUDIO = {".flac", ".wav", ".ape", ".wv", ".aiff", ".aif", ".alac", ".m4a", ".mp3", ".ogg", ".opus", ".dsf", ".dff", ".wma"}
SIDECAR = {".jpg", ".jpeg", ".png", ".webp", ".gif", ".lrc", ".txt", ".log", ".nfo", ".pdf", ".m3u", ".m3u8", ".json", ".md"}
CUE_FILE = re.compile(r'^\s*FILE\s+(?:"([^"]+)"|(\S+))\s+\S+', re.IGNORECASE)
MAX_CUE_BYTES = 2 * 1024 * 1024


def _open_root(path):
    """Open every component without following symlinks, even in parents."""
    if not os.path.isabs(path) or ".." in path.split(os.sep):
        raise ValueError("root must be an absolute path without ..")
    flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC
    fd = os.open(os.sep, flags)
    try:
        for part in path.split(os.sep):
            if part in ("", "."):
                continue
            nxt = os.open(part, flags, dir_fd=fd)
            os.close(fd)
            fd = nxt
        return fd
    except Exception:
        os.close(fd)
        raise


def _kind(name):
    ext = os.path.splitext(name)[1].lower()
    if ext == ".cue":
        return "cue"
    if ext in AUDIO:
        return "audio"
    if ext in SIDECAR:
        return "sidecar"
    return "other"


def _signature(st):
    return (st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns)


def _reference(cue_path, raw):
    text = raw.replace("\\", "/")
    if text.startswith("/") or re.match(r"^[a-zA-Z]:", text):
        return {"raw": raw, "normalized": None, "status": "unsafe"}
    parent = cue_path.rsplit("/", 1)[0] if "/" in cue_path else ""
    pieces = [x for x in parent.split("/") if x]
    for part in text.split("/"):
        if part in ("", "."):
            continue
        if part == "..":
            return {"raw": raw, "normalized": None, "status": "unsafe"}
        else:
            pieces.append(part)
    return {"raw": raw, "normalized": "/".join(pieces), "status": "missing"}


def scan_root(root, hash_files=False):
    """Inventory one source; callable with temporary roots for isolated tests."""
    root = os.fspath(root)
    result = {"root": root, "directories": [], "files": [], "errors": [], "read_only": True}
    seen = {}
    seen_dirs = set()
    path_to_file = {}

    def error(path, message):
        result["errors"].append({"path": path, "error": str(message)})

    def walk(fd, rel):
        directory_stat = os.fstat(fd)
        directory_key = (directory_stat.st_dev, directory_stat.st_ino)
        if directory_key in seen_dirs:
            error(rel, "directory already visited; possible cycle or bind mount")
            return
        seen_dirs.add(directory_key)
        result["directories"].append(rel)
        try:
            names = sorted(os.listdir(fd))
        except OSError as exc:
            error(rel, exc)
            return
        for name in names:
            path = f"{rel}/{name}" if rel else name
            try:
                before = os.stat(name, dir_fd=fd, follow_symlinks=False)
                if stat.S_ISLNK(before.st_mode):
                    error(path, "symbolic link refused")
                    continue
                if before.st_dev != root_device:
                    error(path, "cross-device mount refused")
                    continue
                if stat.S_ISDIR(before.st_mode):
                    child = os.open(name, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC, dir_fd=fd)
                    try:
                        if (before.st_dev, before.st_ino) != (os.fstat(child).st_dev, os.fstat(child).st_ino):
                            error(path, "directory changed before opening")
                        else:
                            walk(child, path)
                    finally:
                        os.close(child)
                    continue
                if not stat.S_ISREG(before.st_mode):
                    error(path, "non-regular file skipped")
                    continue
                filefd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC | os.O_NONBLOCK, dir_fd=fd)
                try:
                    opened = os.fstat(filefd)
                    if not stat.S_ISREG(opened.st_mode) or _signature(before) != _signature(opened):
                        error(path, "file changed before opening")
                        continue
                    key = (opened.st_dev, opened.st_ino)
                    # A reported inode alone can be unreliable on network/FUSE
                    # mounts. Only coalesce when both entries report links;
                    # even then this is a review hint, never a deletion rule.
                    if opened.st_nlink > 1 and key in seen:
                        if (opened.st_size, opened.st_mtime_ns) != (seen[key]["size"], seen[key]["mtime_ns"]):
                            error(path, "inconsistent inode metadata; possible unreliable filesystem identity")
                            continue
                        seen[key]["aliases"].append(path)
                        path_to_file[path] = seen[key]
                        seen[key]["identity_basis"] = "same device/inode with link count > 1; verify on this filesystem"
                        if seen[key]["kind"] == "cue":
                            error(path, "CUE hard-link alias requires separate reference review")
                        continue
                    kind = _kind(name)
                    entry = {"path": path, "aliases": [], "kind": kind, "size": opened.st_size, "mtime_ns": opened.st_mtime_ns}
                    digest = hashlib.sha256() if hash_files else None
                    cue_data = bytearray() if kind == "cue" and opened.st_size <= MAX_CUE_BYTES else None
                    if kind == "cue" and cue_data is None:
                        error(path, "CUE exceeds 2 MiB; references not inspected")
                    if digest or cue_data is not None:
                        while True:
                            chunk = os.read(filefd, 1024 * 1024)
                            if not chunk:
                                break
                            if digest:
                                digest.update(chunk)
                            if cue_data is not None:
                                cue_data.extend(chunk)
                                if len(cue_data) > MAX_CUE_BYTES:
                                    error(path, "CUE grew beyond 2 MiB; references not inspected")
                                    cue_data = None
                                    if digest is None:
                                        break
                    if _signature(opened) != _signature(os.fstat(filefd)):
                        error(path, "file changed while reading; skipped")
                        continue
                    if digest:
                        entry["sha256"] = digest.hexdigest()
                    if cue_data is not None:
                        try:
                            try:
                                cue_text = cue_data.decode("utf-8-sig")
                            except UnicodeDecodeError:
                                cue_text = cue_data.decode("gb18030")
                            refs = []
                            for line in cue_text.splitlines():
                                match = CUE_FILE.match(line)
                                if match:
                                    refs.append(_reference(path, match.group(1) or match.group(2)))
                                elif re.match(r"^\s*FILE(?:\s|$)", line, re.IGNORECASE):
                                    error(path, "malformed CUE FILE reference")
                            entry["cue_references"] = refs
                            if not refs:
                                error(path, "CUE contains no recognized FILE reference")
                        except UnicodeDecodeError:
                            error(path, "CUE encoding unsupported; references not inspected")
                    if opened.st_nlink > 1:
                        seen[key] = entry
                    path_to_file[path] = entry
                    result["files"].append(entry)
                finally:
                    os.close(filefd)
            except OSError as exc:
                error(path, exc)
        if _signature(directory_stat) != _signature(os.fstat(fd)):
            error(rel, "directory changed during inventory")

    try:
        rootfd = _open_root(root)
    except (OSError, ValueError) as exc:
        error("", exc)
        result["complete"] = False
        return result
    try:
        root_device = os.fstat(rootfd).st_dev
        walk(rootfd, "")
    finally:
        os.close(rootfd)
    for entry in result["files"]:
        for ref in entry.get("cue_references", []):
            if ref["status"] != "unsafe" and ref["normalized"] in path_to_file:
                ref["status"] = "present"
            else:
                error(entry["path"], f"CUE reference {ref['status']}: {ref['raw']}")
    result["complete"] = not result["errors"]
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", required=True, choices=APPROVED_ROOTS)
    parser.add_argument("--sha256", action="store_true", help="read all regular file contents to calculate SHA-256")
    args = parser.parse_args()
    result = scan_root(args.root, args.sha256)
    json.dump(result, sys.stdout, ensure_ascii=False, indent=2)
    sys.stdout.write("\n")
    return 1 if result["errors"] else 0


if __name__ == "__main__":
    sys.exit(main())
