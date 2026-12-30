"""Offline tests for publish_qnap.py. All keys and inputs are temporary."""
import base64
import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import stat
import subprocess
import tarfile
import tempfile
import unittest
from unittest.mock import patch

if __package__:
    from . import publish_qnap as qnap
else:
    import publish_qnap as qnap


class QnapReleaseTests(unittest.TestCase):
    def run_cli(self, *args, fail=False):
        stream = io.StringIO()
        with contextlib.redirect_stdout(stream), contextlib.redirect_stderr(stream):
            if fail:
                with self.assertRaises(SystemExit) as error:
                    qnap.main(list(map(str, args)))
                self.assertEqual(error.exception.code, 2)
            else:
                qnap.main(list(map(str, args)))

    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix="qnap-release-")
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)
        self.root = self.tmp / "app"
        self.files = [*qnap.REQUIRED, "assets/portraits/demo.jpg", "admin/dist/assets/index-hash.js"]
        for name in self.files:
            path = self.root / name
            path.parent.mkdir(exist_ok=True, parents=True)
            path.write_text("Test file " + name)
        (self.root / "server").chmod(0o755)
        self.key = self.tmp / "keys/sign.pem"
        self.public = self.tmp / "keys/verify.pub"
        self.key_args = ["init-key", "--private-key", self.key, "--public-key", self.public]
        self.run_cli(*self.key_args)
        self.out = self.tmp / "published"
        self.channel = self.out / "qnap/amd64"
        self.latest = self.channel / "latest.json"

    def build(self, version="0.8.6", *, arch="amd64", notes="自动检测升级", fail=False, extra=()):
        self.run_cli("build", "--root", self.root, "--arch", arch, "--version", version,
                     "--private-key", self.key, "--output", self.out, "--notes", notes, *extra, fail=fail)

    def test_keys_are_owner_only_and_never_overwritten(self):
        self.assertEqual(stat.S_IMODE(self.key.stat().st_mode), 0o600)
        self.assertEqual(len(self.public.read_bytes()), 32)
        before = self.key.read_bytes()
        self.run_cli(*self.key_args, fail=True)
        self.assertEqual(before, self.key.read_bytes())
        self.key.unlink()
        self.run_cli(*self.key_args, fail=True)
        self.assertFalse(self.key.exists())

    def test_signed_payload_and_regular_files_only(self):
        self.build(extra=["--min-runtime", "2"])
        envelope = json.loads(self.latest.read_bytes())
        self.assertEqual(set(envelope), {"payload", "signature"})
        data = base64.b64decode(envelope["payload"], validate=True)
        sig = base64.b64decode(envelope["signature"], validate=True)
        self.assertEqual(len(sig), 64)
        (self.tmp / "payload").write_bytes(data)
        (self.tmp / "sig").write_bytes(sig)
        (self.tmp / "key.der").write_bytes(qnap.ED25519_SPKI + self.public.read_bytes())
        subprocess.run(["openssl", "pkeyutl", "-verify", "-pubin", "-keyform", "DER",
                        "-inkey", "key.der", "-rawin", "-in", "payload", "-sigfile", "sig"],
                       cwd=self.tmp, capture_output=True, check=True)
        package, = self.channel.glob("*.tar.gz")
        digest = hashlib.sha256(package.read_bytes()).hexdigest()
        self.assertEqual(package.name, digest + ".tar.gz")
        self.assertEqual(json.loads(data), dict(schema=1, arch="amd64", version="0.8.6", minRuntime=2,
                                               notes="自动检测升级", size=package.stat().st_size, sha256=digest))
        with tarfile.open(package) as tar:
            self.assertEqual(set(tar.getnames()), set(self.files))
            for item in tar:
                self.assertTrue(item.isfile())
                self.assertEqual(item.mode, 0o755 if item.name == "server" else 0o644)
                self.assertEqual(item.mtime, 0)
                self.assertEqual(tar.extractfile(item).read(), (self.root / item.name).read_bytes())

    def test_monotone_versions_idempotence_and_independent_architectures(self):
        self.build("0.9.3")
        first = self.latest.read_bytes()
        for name in self.files:
            os.utime(self.root / name, (5000, 5000))
        self.build("0.9.3")
        self.assertEqual(first, self.latest.read_bytes())
        self.build("0.9.3", notes="changed", fail=True)
        (self.root / "server").write_bytes(b"changed")
        self.build("0.9.3", fail=True)
        self.build("0.9.2", fail=True)
        self.build("0.8.0", arch="arm64")
        self.assertEqual(first, self.latest.read_bytes())
        self.assertTrue((self.out / "qnap/arm64/latest.json").is_file())
        self.build("0.10.0")
        self.assertNotEqual(first, self.latest.read_bytes())
        self.assertEqual(len(list(self.channel.glob("*.tar.gz"))), 2)

    def test_rejects_invalid_input(self):
        for v in ["1", "01.0.0", "1.2", "1.0.1b", "2.0.0\n", "0.65536.0", "0.-1.1"]:
            with self.subTest(v=v):
                self.build(v, fail=True)
        self.build(fail=True, notes="测" * 1334)
        self.build(fail=True, extra=["--min-runtime", "0"])
        self.build(fail=True, extra=["--root", self.root / ".." / "app"])
        self.build(fail=True, extra=["--output", self.root / "published"])
        (self.root / "server").write_bytes(b"\x7fELF\x02\x01" + bytes(12) + b"\x3e\x00")
        self.build(fail=True, arch="arm64")
        (self.root / "server").chmod(0o644)
        self.build(fail=True)
        (self.root / "server").chmod(0o755)
        (self.root / "assets/index.html").unlink()
        self.build(fail=True)
        self.assertFalse(self.latest.exists())

    def test_rejects_secrets_links_special_files_and_unlisted_contents(self):
        for name in ["users.sqlite3", "assets/secret.js", "assets/.env", "assets/config.json",
                     "admin/dist/auth.pem", "admin/dist/credentials.js", "assets/bad\\path.js"]:
            with self.subTest(name=name):
                path = self.root / name
                path.write_bytes(b"fixture")
                self.build(fail=True)
                path.unlink()
        link = self.root / "assets/unused.js"
        for target in (self.key, self.root / "admin", self.tmp / "missing"):
            link.symlink_to(target)
            self.build(fail=True)
            link.unlink()
        os.link(self.root / "assets/app.js", link)
        self.build(fail=True)
        link.unlink()
        os.mkfifo(link)
        self.build(fail=True)
        link.unlink()
        alias = self.tmp / "alias"
        alias.symlink_to(self.out)
        self.build(fail=True, extra=["--output", alias])
        self.assertFalse(self.latest.exists())

    def test_size_limits(self):
        for limit in ("MAX_ARCHIVE", "MAX_UNPACKED", "MAX_MANIFEST"):
            with self.subTest(limit=limit), patch.object(qnap, limit, 128):
                self.build(fail=True)
                self.assertFalse(self.latest.exists())

    def test_invalid_signature_does_not_replace_previous_manifest(self):
        self.build()
        env = json.loads(self.latest.read_bytes())
        env["signature"] = base64.b64encode(bytes(64)).decode()
        broken = qnap.encoded(env)
        self.latest.write_bytes(broken)
        self.build("0.8.7", fail=True)
        self.assertEqual(self.latest.read_bytes(), broken)

    def test_package_precedes_manifest_even_if_interrupted(self):
        self.build()
        current = self.latest.read_bytes()
        (self.root / "server").write_bytes(b"second")
        replace = os.replace

        def interrupt(src, dst):
            if dst == self.latest:
                self.assertEqual(len(list(self.channel.glob("*.tar.gz"))), 2)
                raise OSError("interrupted")
            replace(src, dst)

        with patch.object(os, "replace", side_effect=interrupt):
            self.build("0.8.7", fail=True)
        self.assertEqual(self.latest.read_bytes(), current)
        self.assertFalse(any(item.name.startswith(".") for item in self.channel.iterdir()))


if __name__ == "__main__":
    unittest.main()
