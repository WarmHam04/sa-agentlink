import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from session.relay import refresh, restore_manifest
from session.test_relay import fixture


class Incremental(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name).resolve()
        self.cfg, _, self.repo = fixture(self.home)
        self.base = self.home / "checkpoint"

    def save(self):
        return refresh(self.cfg, self.home)["project"]

    def test_partial_update_delete_and_previous(self):
        first = self.save()
        self.assertEqual(self.save()["written_bytes"], 0)
        (self.repo / "extra.py").write_text("new")
        self.assertEqual(self.save()["written_bytes"], 3)
        (self.repo / "extra.py").unlink()
        now = self.save()
        self.assertEqual(now["deleted"], ["extra.py"])
        self.assertEqual(now["manifest"], first["manifest"])
        prior = json.loads((self.base / "previous.json").read_text())["project"]
        restore_manifest(self.base, prior, self.home / "restored")
        self.assertEqual((self.home / "restored/extra.py").read_text(), "new")

    def test_interruption_does_not_publish(self):
        first = self.save()
        (self.repo / "extra.py").write_text("new")
        with patch("session.relay.write", side_effect=OSError("full")), self.assertRaises(OSError):
            self.save()
        self.assertEqual(json.loads((self.base/"index.json").read_text())["project"], first)

    def test_corrupt_object_fails_closed(self):
        info = self.save()
        (self.base / "objects" / info["manifest"]["flags.py"]).write_bytes(b"damage")
        with self.assertRaises(ValueError):
            restore_manifest(self.base, info, self.home/"new")
        self.assertFalse((self.home / "new").exists())
