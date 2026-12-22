"""Tests use temporary data only; never scan a configured music source."""

import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

if __package__:
    from . import classical_file_manifest as manifest
else:
    import classical_file_manifest as manifest


class ClassicalManifestTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name) / "source"
        self.root.mkdir()

    def write(self, path, data):
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        return target

    def test_inventory_retains_cue_sidecars_and_checks_references(self):
        self.write("album/track.flac", b"audio-one")
        self.write("album/cover.jpg", b"cover")
        self.write("album/rip.log", b"rip log")
        self.write("album/track.lrc", b"lyrics")
        self.write("album/album.cue", b'''FILE "track.flac" WAVE\n  TRACK 01 AUDIO\nFILE "missing.flac" WAVE\nFILE "../outside.flac" WAVE\n''')

        report = manifest.scan_root(self.root)
        self.assertFalse(report["complete"])
        self.assertEqual(len(report["errors"]), 2)
        files = {item["path"]: item for item in report["files"]}
        self.assertEqual(files["album/track.flac"]["kind"], "audio")
        self.assertEqual(files["album/track.flac"]["size"], len(b"audio-one"))
        self.assertEqual(files["album/track.flac"]["mtime_ns"], (self.root / "album/track.flac").stat().st_mtime_ns)
        for item in ("album/cover.jpg", "album/rip.log", "album/track.lrc"):
            self.assertEqual(files[item]["kind"], "sidecar")
        cue = files["album/album.cue"]
        self.assertEqual(cue["kind"], "cue")
        refs = {item["raw"]: item for item in cue["cue_references"]}
        self.assertEqual(refs["track.flac"]["status"], "present")
        self.assertEqual(refs["track.flac"]["normalized"], "album/track.flac")
        self.assertEqual(refs["missing.flac"]["status"], "missing")
        self.assertEqual(refs["../outside.flac"]["status"], "unsafe")

    def test_sha256_is_opt_in(self):
        self.write("album/track.flac", b"audio-one")
        default = manifest.scan_root(self.root)
        hashed = manifest.scan_root(self.root, hash_files=True)
        self.assertNotIn("sha256", default["files"][0])
        self.assertEqual(hashed["files"][0]["sha256"], hashlib.sha256(b"audio-one").hexdigest())

    def test_symlinks_are_reported_without_following_them(self):
        outside = Path(self.temporary.name) / "outside"
        outside.mkdir()
        (outside / "secret.flac").write_bytes(b"outside")
        (self.root / "linked.flac").symlink_to(outside / "secret.flac")
        (self.root / "linked-dir").symlink_to(outside, target_is_directory=True)
        self.write("safe.flac", b"safe")

        report = manifest.scan_root(self.root, hash_files=True)
        self.assertEqual([x["path"] for x in report["files"]], ["safe.flac"])
        self.assertEqual({e["path"] for e in report["errors"]}, {"linked.flac", "linked-dir"})

    def test_symlink_in_root_path_is_rejected(self):
        alias = Path(self.temporary.name) / "alias"
        alias.symlink_to(self.root, target_is_directory=True)
        report = manifest.scan_root(alias)
        self.assertEqual(report["files"], [])
        self.assertTrue(report["errors"])

    def test_cross_device_entry_is_skipped_without_opening(self):
        self.write("mount.flac", b"outside")
        self.write("safe.flac", b"safe")
        real_stat = os.stat
        real_open = os.open

        def fake_stat(path, *args, **kwargs):
            result = real_stat(path, *args, **kwargs)
            if path == "mount.flac":
                values = list(result)
                values[2] = result.st_dev + 1
                return os.stat_result(values)
            return result

        def guarded_open(path, *args, **kwargs):
            if path == "mount.flac":
                self.fail("cross-device entry was opened")
            return real_open(path, *args, **kwargs)

        with patch.object(manifest.os, "stat", side_effect=fake_stat), patch.object(manifest.os, "open", side_effect=guarded_open):
            report = manifest.scan_root(self.root)
        self.assertFalse(report["complete"])
        self.assertIn("cross-device mount refused", report["errors"][0]["error"])
        self.assertEqual([item["path"] for item in report["files"]], ["safe.flac"])

    def test_malformed_cue_is_not_reported_complete(self):
        self.write("album/broken.cue", b'FILE "unterminated\n')
        report = manifest.scan_root(self.root)
        self.assertFalse(report["complete"])
        self.assertTrue(any("malformed CUE" in error["error"] for error in report["errors"]))

    def test_cli_rejects_unapproved_root_before_scanning(self):
        process = subprocess.run(
            [sys.executable, manifest.__file__, "--root", os.fspath(self.root)],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, check=False,
        )
        self.assertNotEqual(process.returncode, 0)
        self.assertEqual(process.stdout, "")
        self.assertIn("invalid choice", process.stderr)

    def test_hardlinks_count_once_with_all_paths_preserved(self):
        original = self.write("album/a.flac", b"one audio object")
        os.link(original, self.root / "album/b.flac")
        report = manifest.scan_root(self.root, hash_files=True)
        self.assertEqual(report["errors"], [])
        self.assertEqual(len(report["files"]), 1)
        file = report["files"][0]
        self.assertEqual({file["path"], *file["aliases"]}, {"album/a.flac", "album/b.flac"})
        self.assertEqual(file["sha256"], hashlib.sha256(b"one audio object").hexdigest())

    def test_unreadable_entry_records_error_and_scans_other_files(self):
        self.write("bad.flac", b"blocked")
        self.write("good.flac", b"works")
        real_open = os.open

        def denied(path, flags, *args, **kwargs):
            if os.fspath(path) == "bad.flac":
                raise PermissionError("simulated read failure")
            return real_open(path, flags, *args, **kwargs)

        with patch.object(manifest.os, "open", side_effect=denied):
            report = manifest.scan_root(self.root, hash_files=True)
        self.assertIn("good.flac", {item["path"] for item in report["files"]})
        self.assertIn("bad.flac", {item["path"] for item in report["errors"]})


if __name__ == "__main__":
    unittest.main()
