import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock

from session.relay import git, latest, poll, run_agy, selected, refresh


def append(log, kind, turn="turn1", **values):
    row = {"type": "event_msg", "payload": dict(type=kind, turn_id=turn, **values)}
    with log.open("a") as stream:
        stream.write(json.dumps(row) + "\n")


def message(log, role, text):
    append(log, "item_completed", item={"type": role, "content": [{"type": "text", "text": text}]})


def fixture(root):
    repo = root / "project"
    repo.mkdir()
    git(repo, "init", "-q")
    (repo / "flags.py").write_text("FIRST = False\nSECOND = False\n")
    git(repo, "add", "flags.py")
    git(repo, "-c", "user.name=Test", "-c", "user.email=t@example.invalid",
        "-c", "commit.gpgsign=false", "commit", "-qm", "fixture")
    log = root / "events.jsonl"
    log.write_text(json.dumps({"type": "session_meta", "payload": {"id": "thread"}}) + "\n")
    config = {"thread": "thread", "log": str(log), "inode": log.stat().st_ino, "start": log.stat().st_size,
              "agy": "agy", "repositories": {"project": {"path": str(repo), "aliases": []}}, "default": "project"}
    append(log, "task_started")
    message(log, "UserMessage", "In project/flags.py set FIRST and SECOND to True. Change nothing else.")
    return config, log, repo


def exhaust(log):
    append(log, "task_complete", error={"codex_error_info": "usage_limit_exceeded"})


class RelayTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.state = self.root / "state"
        self.config, self.log, self.repo = fixture(self.root)
        self.invoke = Mock(return_value="done")

    def check(self):
        return poll(self.config, self.state, self.invoke)

    def test_success_abort_and_error_mentions_do_not_trigger(self):
        message(self.log, "AgentMessage", "quota_exhausted usage_limit_exceeded")
        self.assertEqual(self.check(), "idle")
        for err in [None, {"message": "429"}, {"codex_error_info": "server_error"}]:
            append(self.log, "task_complete", error=err)
            self.assertEqual(self.check(), "idle")
        append(self.log, "turn_aborted", error={"codex_error_info": "usage_limit_exceeded"})
        self.assertEqual(self.check(), "idle")
        self.invoke.assert_not_called()

    def test_missed_or_superseded_turn(self):
        exhaust(self.log)
        self.config["start"] = self.log.stat().st_size
        self.assertEqual(self.check(), "idle")
        self.config["start"] = 0
        append(self.log, "task_started", turn="new")
        self.assertEqual(self.check(), "idle")

    def test_reject_wrong_session(self):
        self.config["thread"] = "other"
        with self.assertRaises(ValueError):
            self.check()

    def test_one_delivery_and_redaction(self):
        message(self.log, "AgentMessage", "step 1 token=not-for-export")
        for role in ("Reasoning", "CommandExecution", "McpToolCall"):
            message(self.log, role, "internal")
        (self.repo / "extra.py").write_text("test")
        (self.repo / "README.md").write_text("header password=not-for-export")
        (self.repo / ".env").write_text("private")
        (self.repo / "key.txt").write_text("password=private")
        (self.repo / "outside.py").symlink_to(self.log)
        exhaust(self.log)
        self.assertEqual(self.check(), "ready")
        self.assertEqual(self.check(), "duplicate")
        self.invoke.assert_called_once()
        _, work, data = self.invoke.call_args.args
        self.assertEqual(sorted(p.name for p in (work / "project").iterdir()), ["README.md", "extra.py", "flags.py"])
        self.assertNotIn("not-for-export", (work / "project/README.md").read_text())
        self.assertNotIn("internal", str(data))
        self.assertNotIn("not-for-export", str(data))
        self.assertIn("step 1", str(data))

    def test_failure_is_not_retried(self):
        exhaust(self.log)
        self.invoke.side_effect = RuntimeError("provider error")
        with self.assertRaises(RuntimeError):
            self.check()
        self.assertEqual(self.check(), "duplicate")
        self.assertEqual(json.loads(next(self.state.glob("*/status.json")).read_text())["state"], "failed")

    def test_new_turn_during_work(self):
        def resume(_, work, context):
            (work / "project/flags.py").write_text("done\n")
            append(self.log, "task_started", turn="next")
            return "finished"
        self.invoke.side_effect = resume
        exhaust(self.log)
        self.assertEqual(self.check(), "review")
        self.assertIn("False", (self.repo / "flags.py").read_text())

    def test_cached_worktree_while_original_unavailable(self):
        (self.repo / "flags.py").write_text("partial edit")
        refresh(self.config, self.root)
        self.repo.rename(self.root / "offline")
        exhaust(self.log)
        self.assertEqual(self.check(), "ready")
        _, work, ctx = self.invoke.call_args.args
        self.assertEqual(ctx["repositories"]["project"]["source"], "checkpoint")
        self.assertEqual((work / "project/flags.py").read_text(), "partial edit")

    def test_unrelated_request(self):
        self.config["require_match"] = True
        self.config["repositories"]["unrelated"] = self.config["repositories"].pop("project")
        exhaust(self.log)
        self.assertEqual(self.check(), "unmatched")
        self.invoke.assert_not_called()

    def test_partial_line_and_alias(self):
        self.config["repositories"]["next"] = {"aliases": ["another"]}
        message(self.log, "AgentMessage", "also another")
        self.assertEqual(selected(self.config, latest(self.log, "thread")), ["project", "next"])
        with self.log.open("a") as stream:
            stream.write('{"type":"event_msg"')
        self.assertEqual(self.check(), "idle")

    def test_run_agy_writes_redacted_diagnostics_and_falls_back_to_deltas(self):
        fake = self.root / "fake_agy.py"
        fake.write_text(
            "#!/usr/bin/env python3\nimport json, sys\n"
            "assert '--disable-slash-commands' in sys.argv\n"
            "sys.stderr.write('warn token=secret123\\n')\n"
            "print(json.dumps({'event':'step_update','step_update':{'step_type':'agent_response','text_delta':'已完成接管'}}))\n"
            "print(json.dumps({'event':'result','result':{'status':'SUCCESS','response':''}}))\n"
        )
        fake.chmod(0o755)
        run_dir = self.root / "run1"
        work = run_dir / "workspace"
        work.mkdir(parents=True)
        out = run_agy(str(fake), work, {"current_request": ["fix"]})
        self.assertEqual(out, "已完成接管")
        diag = json.loads((run_dir / "diagnostics.json").read_text())
        self.assertEqual(diag["result_status"], "SUCCESS")
        self.assertEqual(diag["step_updates"], 1)
        self.assertNotIn("secret123", diag["stderr_tail"])
