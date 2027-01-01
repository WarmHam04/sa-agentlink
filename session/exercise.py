"""Run a synthetic desktop thread with real CLIs only when --live is specified."""
import argparse
import json
import os
import plistlib
import sys
from pathlib import Path
import shutil
import subprocess
import tempfile
import time

from session.relay import git, poll, run_agy, refresh, write
from session.test_relay import fixture, message, exhaust


def require(ok, message_text):
    if not ok:
        raise RuntimeError(message_text)


def background(root, config, runs):
    """Isolated one-shot LaunchAgent using a cached checkout and fixture log only."""
    refresh(config, root.resolve())
    original = root / "project"
    original.rename(root / "offline")
    write(root / "config.json", config)
    shutil.copyfile(Path(__file__).with_name("relay.py"), root / "relay.py")
    domain = "gui/" + str(os.getuid())
    label = "io.agentlink.exercise." + str(os.getpid())
    plist = root / "job.plist"
    plist.write_bytes(plistlib.dumps({
        "Label": label, "ProgramArguments": [sys.executable, str(root / "relay.py"), "--home", str(root)],
        "EnvironmentVariables": {"PATH": str(Path(config["agy"]).parent) + ":/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"},
        "StandardErrorPath": str(root / "stderr"), "RunAtLoad": True,
    }))
    subprocess.run(["launchctl", "bootstrap", domain, str(plist)], check=True)
    try:
        for _ in range(200):
            if (root / "health.json").exists():
                outcome = json.loads((root / "health.json").read_text())["outcome"]
                status = json.loads(next(runs.glob("*/status.json")).read_text())
                require(status["sources"]["project"][0] == "checkpoint", "wrong data source")
                return outcome
            if (root / "stderr").exists() and (root / "stderr").stat().st_size:
                raise RuntimeError((root / "stderr").read_text()[-600:])
            time.sleep(1)
        raise TimeoutError("LaunchAgent test timed out")
    finally:
        subprocess.run(["launchctl", "bootout", domain + "/" + label], check=False)
        (root / "offline").rename(original)


def exercise(live, launchd=False):
    with tempfile.TemporaryDirectory(prefix="session-relay-") as tmp:
        root = Path(tmp).resolve()
        config, log, repo = fixture(root)
        source = repo / "flags.py"
        if launchd:
            (repo / "contract.md").write_text("Only change the two named flags.")
            refresh(config, root)
        start = time.monotonic()
        if live:
            config["agy"] = shutil.which("agy")
            require(config["agy"] and shutil.which("codex"), "both CLIs must be on PATH")
            proc = subprocess.run(["codex", "exec", "--ephemeral", "--json", "--sandbox", "workspace-write",
                                   "-C", str(repo), "--skip-git-repo-check", "--",
                                   "Edit flags.py using apply_patch. Only change FIRST = False to FIRST = True. "
                                   "Leave SECOND unchanged. Stop immediately after saving."],
                                  stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                  stdin=subprocess.DEVNULL, cwd=repo, timeout=180)
            require(not proc.returncode, "Codex failed before the checkpoint")
        else:
            source.write_text("FIRST = True\nSECOND = False\n")
        half = "FIRST = True\nSECOND = False\n"
        require(source.read_text() == half, "wrong initial diff")
        message(log, "AgentMessage", "Verified FIRST = True. Remaining: edit SECOND only in project/flags.py. "
                "Use the file editor and do not run commands.")
        exhaust(log)
        runs = root / "runs"

        def mock(_, work, ctx):
            require("SECOND" in ctx["progress"][0], "missing progress")
            (work / "project/flags.py").write_text(half.replace("False", "True"))
            return "done"

        invoke = run_agy if live else mock
        outcome = background(root, config, runs) if launchd else poll(config, runs, invoke)
        require(outcome == "ready", "relay failed")
        require(poll(config, runs, invoke) == "duplicate", "duplicate")
        run = next(runs.glob("*/status.json")).parent
        require(source.read_text() == half, "source overwritten")
        require((run / "workspace/project/flags.py").read_text() == half.replace("False", "True"), "bad result")
        git(repo, "apply", "-p2", "--check", str(run / "changes.patch"))
        git(repo, "apply", "-p2", str(run / "changes.patch"))
        require(source.read_text() == half.replace("False", "True"), "patch mismatch")
        stats = {}
        if launchd:
            snap = json.loads((root / "checkpoint/index.json").read_text())["project"]
            require(snap["updated"] == ["flags.py"] and snap["written_bytes"] < snap["source_bytes"],
                    "expected one changed file")
            stats = {key:snap[key] for key in ("updated","written_bytes","source_bytes")}
        return {**stats, "launchd_checkpoint": launchd, "mode": "real-codex-and-agy" if live else "offline",
                "desktop_events": "fixture with injected terminal usage_limit_exceeded after first edit",
                "partial_edit_preserved": True, "remaining_edit_verified": True,
                "source_isolated": True, "duplicate_suppressed": True, "patch_applied_in_fixture": True,
                "elapsed_seconds": round(time.monotonic() - start, 2)}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--live", action="store_true")
    parser.add_argument("--launchd", action="store_true")
    args = parser.parse_args()
    if args.launchd and not args.live:
        parser.error("--launchd requires --live")
    os.umask(0o077)
    print(json.dumps(exercise(args.live, args.launchd), indent=2))
