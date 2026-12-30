#!/usr/bin/env python3
"""Build a signed QNAP application release locally. No network access is required."""
import argparse
import base64
import binascii
import fcntl
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import tarfile
import tempfile


MAX_ARCHIVE = 128 * 1024 * 1024
MAX_UNPACKED = 256 * 1024 * 1024
MAX_MANIFEST = 32 * 1024
REQUIRED = {"server", "assets/index.html", "assets/app.js", "assets/room.webp", "admin/dist/index.html"}
EXTENSIONS = {
    ".html", ".js", ".mjs", ".css", ".svg", ".jpg", ".jpeg", ".png", ".webp",
    ".ico", ".woff", ".woff2", ".ttf", ".gif", ".avif",
}
PRIVATE = re.compile(
    r"(?:^|[./_-])(?:\.?env|config|credentials?|secrets?|passwords?|passwd|cookies?|"
    r"sessions?|private|id_rsa|id_ed25519|keystore|backup|tokens?|api[_-]?keys?)(?:[./_-]|$)", re.I
)
ED25519_SPKI = bytes.fromhex("302a300506032b6570032100")


def require(ok, message):
    if not ok:
        raise ValueError(message)


def check_path(path):
    require(".." not in path.parts, f"Parent traversal is forbidden: {path}")
    for parent in reversed([path, *path.parents]):
        require(not parent.is_symlink(), f"Symbolic link is forbidden: {parent}")


def regular(path):
    check_path(path)
    s = path.lstat()
    require(stat.S_ISREG(s.st_mode) and s.st_nlink == 1, f"Expected a single regular file: {path}")
    return s


def openssl(*args, data=None):
    return subprocess.run(
        ["openssl", *args], check=True, input=data, capture_output=True,
        stdin=subprocess.DEVNULL if data is None else None,
    ).stdout


def write_new(path, data, mode):
    fd = os.open(path, os.O_CREAT | os.O_WRONLY | os.O_EXCL, mode)
    try:
        with os.fdopen(fd, "wb") as out:
            os.fchmod(out.fileno(), mode)
            out.write(data)
            out.flush()
            os.fsync(out.fileno())
    except BaseException:
        path.unlink(missing_ok=True)
        raise


def init_key(args):
    private, public = args.private_key, args.public_key
    require(private.absolute() != public.absolute(), "Choose separate private and public key paths")
    for path in (private, public):
        check_path(path)
        require(not path.exists(), f"Refusing to overwrite {path}")
        path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    pem = openssl("genpkey", "-algorithm", "ED25519")
    der = openssl("pkey", "-pubout", "-outform", "DER", data=pem)
    require(der.startswith(ED25519_SPKI) and len(der) == len(ED25519_SPKI) + 32, "Invalid Ed25519 public key")
    write_new(private, pem, 0o600)
    try:
        write_new(public, der[len(ED25519_SPKI):], 0o644)
    except BaseException:
        private.unlink()
        raise
    print(f"Created Ed25519 signing key and public key at {public}")


def version(value):
    require(isinstance(value, str) and re.fullmatch(r"(?:0|[1-9][0-9]{0,4})(?:\.(?:0|[1-9][0-9]{0,4})){2}", value),
            "Expected a canonical X.Y.Z version")
    numbers = tuple(map(int, value.split(".")))
    require(max(numbers) <= 65535, "Version component exceeds 65535")
    return numbers


def package_files(root, arch):
    check_path(root)
    found = set()

    def fail(error):
        raise error

    for directory, dirs, files, fd in os.fwalk(root, follow_symlinks=False, onerror=fail):
        dirs.sort()
        for name in dirs + sorted(files):
            entry = Path(directory, name).relative_to(root)
            rel = entry.as_posix()
            require(re.fullmatch(r"[A-Za-z0-9_@+][A-Za-z0-9_.@+-]*", name)
                    and not PRIVATE.search(name), f"Unsafe or sensitive path: {rel}")
            meta = os.stat(name, dir_fd=fd, follow_symlinks=False)
            if stat.S_ISDIR(meta.st_mode):
                require(rel in ("admin", "admin/dist", "assets") or rel.startswith(("assets/", "admin/dist/")),
                        f"Unexpected directory: {rel}")
                continue
            require(stat.S_ISREG(meta.st_mode) and meta.st_nlink == 1, f"Link or special file: {rel}")
            if rel == "server":
                require(meta.st_mode & 0o111, "server must be executable")
            else:
                require(rel.startswith(("assets/", "admin/dist/")) and entry.suffix.lower() in EXTENSIONS,
                        f"Unexpected application file: {rel}")
            if rel in REQUIRED:
                require(meta.st_size > 0, f"Empty application file: {rel}")
            found.add(rel)
            with os.fdopen(os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=fd), "rb") as f:
                current = os.fstat(f.fileno())
                require(os.path.samestat(meta, current) and current.st_nlink == 1, f"File changed: {rel}")
                if rel == "server":
                    header = f.read(20)
                    if header.startswith(b"\x7fELF"):
                        require(header[4:6] == b"\x02\x01" and
                                int.from_bytes(header[18:20], "little") == {"amd64": 62, "arm64": 183}[arch],
                                f"Wrong ELF architecture for {arch}")
                    f.seek(0)
                yield rel, f, current.st_size
    require(REQUIRED <= found, "Missing application files: " + ", ".join(sorted(REQUIRED - found)))


def archive(root, output, arch):
    # Fix metadata and order so repackaging the same build produces the same digest.
    with output.open("xb") as raw, gzip.GzipFile(filename="", fileobj=raw, mode="wb", mtime=0, compresslevel=6) as gz:
        with tarfile.open(fileobj=gz, mode="w|", format=tarfile.USTAR_FORMAT) as tar:
            for name, source, size in package_files(root, arch):
                require(tar.offset + 512 + size <= MAX_UNPACKED, "Unpacked application exceeds 256 MiB")
                info = tarfile.TarInfo(name)
                info.size = size
                info.mode = 0o755 if name == "server" else 0o644
                tar.addfile(info, source)
                require(raw.tell() <= MAX_ARCHIVE, "Compressed application exceeds 128 MiB")
        require(gz.tell() <= MAX_UNPACKED, "Unpacked application exceeds 256 MiB")
    require(output.stat().st_size <= MAX_ARCHIVE, "Compressed application exceeds 128 MiB")
    h = hashlib.sha256()
    with output.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
        os.fsync(f.fileno())
    return h.hexdigest()


def encoded(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def sign(key, payload, temp):
    # Ed25519 one-shot signing in OpenSSL requires a seekable input.
    message = temp / "payload"
    message.write_bytes(payload)
    signature = openssl("pkeyutl", "-sign", "-rawin", "-inkey", key, "-in", message)
    require(len(signature) == 64, "Expected an Ed25519 signature")
    return signature


def check_previous(latest, key, temp, new):
    check_path(latest)
    if not latest.exists():
        return
    require(regular(latest).st_size <= MAX_MANIFEST, "Invalid previous manifest size")
    envelope = json.loads(latest.read_bytes())
    require(isinstance(envelope, dict) and set(envelope) == {"payload", "signature"}, "Invalid previous manifest")
    payload = base64.b64decode(envelope["payload"], validate=True)
    signature = base64.b64decode(envelope["signature"], validate=True)
    # Do not accidentally rotate the signing key or replace a damaged manifest.
    (temp / "previous").write_bytes(payload)
    (temp / "signature").write_bytes(signature)
    openssl("pkeyutl", "-verify", "-rawin", "-inkey", key, "-in", temp / "previous", "-sigfile", temp / "signature")
    previous = json.loads(payload)
    require(isinstance(previous, dict) and previous.get("schema") == 1 and previous.get("arch") == new["arch"],
            "Invalid previous payload")
    before, after = version(previous.get("version")), version(new["version"])
    require(after > before or previous == new, "Version must increase when a release changes")


def build(args):
    version(args.version)
    require(1 <= args.min_runtime <= 65535, "minRuntime must be between 1 and 65535")
    require(len(args.notes.encode("utf-8")) <= 4000, "Release notes exceed 4000 bytes")
    require(regular(args.private_key).st_mode & 0o077 == 0, "Private key must be readable only by its owner")
    check_path(args.root)
    require(args.root.is_dir(), "Expected an application directory")
    dest = args.output / "qnap" / args.arch
    check_path(dest)
    require(not dest.absolute().is_relative_to(args.root.absolute()), "Output must be outside the application directory")
    require(not args.private_key.absolute().is_relative_to(args.root.absolute()), "Keep the private key outside the application directory")
    require(not args.private_key.absolute().is_relative_to(args.output.absolute()), "Keep the private key outside the release directory")
    pub = openssl("pkey", "-in", args.private_key, "-pubout", "-outform", "DER")
    require(pub.startswith(ED25519_SPKI) and len(pub) == len(ED25519_SPKI) + 32, "Expected an Ed25519 key")
    dest.mkdir(parents=True, exist_ok=True)
    fd = os.open(dest, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX)
        with tempfile.TemporaryDirectory(prefix=".qnap-", dir=dest) as directory:
            temp = Path(directory)
            artifact = temp / "app.tar.gz"
            digest = archive(args.root, artifact, args.arch)
            info = {
                "schema": 1, "arch": args.arch, "version": args.version, "minRuntime": args.min_runtime,
                "size": artifact.stat().st_size, "sha256": digest, "notes": args.notes,
            }
            latest = dest / "latest.json"
            check_previous(latest, args.private_key, temp, info)
            data = encoded(info)
            manifest = encoded({
                "payload": base64.b64encode(data).decode("ascii"),
                "signature": base64.b64encode(sign(args.private_key, data, temp)).decode("ascii"),
            })
            require(len(manifest) <= MAX_MANIFEST, "Signed manifest exceeds 32 KiB")
            write_new(temp / "latest", manifest, 0o644)
            out = dest / (digest + ".tar.gz")
            check_path(out)
            if out.exists():
                regular(out)
            artifact.chmod(0o644)
            os.replace(artifact, out)
            os.fsync(fd)
            os.replace(temp / "latest", latest)
            os.fsync(fd)
    finally:
        os.close(fd)
    print(f"Prepared {args.arch} {args.version} at {out}")


def main(argv=None):
    cli = argparse.ArgumentParser(description=__doc__)
    commands = cli.add_subparsers(dest="command", required=True)
    init = commands.add_parser("init-key", help="Create a private PEM and a 32-byte raw public key")
    init.add_argument("--private-key", required=True, type=Path)
    init.add_argument("--public-key", required=True, type=Path)
    assemble = commands.add_parser("build", help="Write an update package and signed manifest")
    assemble.add_argument("--root", type=Path, required=True)
    assemble.add_argument("--arch", choices=["amd64", "arm64"], required=True)
    assemble.add_argument("--version", required=True)
    assemble.add_argument("--private-key", type=Path, required=True)
    assemble.add_argument("--output", type=Path, required=True)
    assemble.add_argument("--min-runtime", type=int, default=1)
    assemble.add_argument("--notes", default="")
    args = cli.parse_args(argv)
    try:
        (init_key if args.command == "init-key" else build)(args)
    except subprocess.CalledProcessError:
        cli.error("OpenSSL operation failed. Verify the signing key and any existing manifest.")
    except (ValueError, TypeError, OSError, binascii.Error, tarfile.TarError) as error:
        cli.error(str(error))


if __name__ == "__main__":
    main()
