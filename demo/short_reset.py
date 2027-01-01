"""Offline by default. --live uses real agy on retry and for a dynamically placed child."""
import argparse
import json
from pathlib import Path
import shutil
import tempfile
import uuid

from handoff_demo import ROOT, capture_with_reconnect, request, require, instant
from quota_guard import managed_coordinator


def run(live):
    with tempfile.TemporaryDirectory(prefix="agentlink-reset-") as tmp:
        folder = Path(tmp)
        repo = folder / "repo"
        repo.mkdir()
        token = uuid.uuid4().hex[:10]
        (repo / "marker.txt").write_text(token)
        agy = shutil.which("agy")
        if live:
            require(agy and shutil.which("codex"), "Put both CLI executables on PATH")
        else:
            codex = folder / "codex"
            codex.write_text("#!/bin/sh\nexit 1\n")
            codex.chmod(0o700)
        wrapper = folder / "agy"
        wrapper.write_text(f'''#!/usr/bin/env python3
import os, sys, json
from pathlib import Path
flag = Path(__file__).parent / "injected"
if not flag.exists():
    flag.touch()
    print(json.dumps({{"event":"result","result":{{"status":"ERROR","error":"rate limited, retry in 1s"}}}}))
    sys.exit(1)
if {live!r}:
    os.execv({agy!r}, ["agy", *sys.argv[1:]])
print(json.dumps({{"event":"result","result":{{"status":"SUCCESS","response":Path("marker.txt").read_text()}}}}))
''')
        wrapper.chmod(0o700)
        cid = "short-" + uuid.uuid4().hex[:8]
        nodes = [
            {"nodeId": "read", "skill": "coding", "instruction": "Read marker.txt and return only its content.",
             "metadata": {"agentId": "agy-cli", "fallbackAgents": "codex-cli", "workingDirectory": "."},
             "dependsOn": []},
            {"nodeId": "repeat", "skill": "coding", "instruction": "Return only the upstream marker value.",
             "metadata": {"workingDirectory": "."}, "dependsOn": ["read"]},
        ]
        with managed_coordinator(repo, "PT5H", 1, folder) as base:
            api = base + "/api/v1"
            created = request(api + "/workflows", {"contextId": cid, "goal": "Read and repeat", "nodes": nodes})
            events = capture_with_reconnect(api + "/contexts/" + cid + "/events",
                                            {t["taskId"] for t in created["tasks"]})
            tasks = request(api + "/workflows/" + cid)["tasks"]
            decisions = [e["message"] for e in events if e["message"].startswith("scheduler/")]
            require(any(m.startswith("scheduler/wait ") for m in decisions), str(decisions))
            require(any("agy-cli affinityPct=100" in m for m in decisions), str(decisions))
            require(all(t["agentId"] == "agy-cli" and t["state"] == "COMPLETED"
                        and token in t["artifact"]["content"] for t in tasks), "Marker check failed")
            return {"mode": "live-agy" if live else "offline", "fault": "injected before first call",
                    "decisions": decisions, "marker_verified": True,
                    "elapsed_ms": round((instant(events[-1]) - instant(events[0])).total_seconds() * 1000)}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--live", action="store_true")
    live = parser.parse_args().live
    report = run(live)
    path = ROOT / "target" / ("short-live.json" if live else "short.json")
    path.write_text(json.dumps(report, indent=2) + "\n")
    print("PASS", report)
