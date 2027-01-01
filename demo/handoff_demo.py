"""Verify Codex 5h quota trap -> Logical PCB workspace handoff to Antigravity -> Python StateGraph HTTP A2A audit."""
import argparse
from contextlib import contextmanager
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import shutil
import socket
import stat
import subprocess
import tempfile
import threading
import time
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[1]
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))
TERMINAL = {"COMPLETED", "FAILED", "CANCELED", "REJECTED"}


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def request(url, payload=None):
    body = json.dumps(payload).encode("utf-8") if payload is not None else None
    headers = {"Content-Type": "application/json"} if body is not None else {}
    req = urllib.request.Request(url, data=body, headers=headers)
    with HTTP.open(req, timeout=15) as response:
        return json.load(response)


def instant(event):
    value = re.sub(r"(\.\d{6})\d+Z$", r"\1Z", event["timestamp"])
    return datetime.fromisoformat(value.replace("Z", "+00:00"))


def init_shared_git_repo(repo_dir: Path):
    repo_dir.mkdir(parents=True, exist_ok=True)
    initial_code = (
        "STEP1_CLAMP_TOKENS = False\n"
        "STEP2_REFILL_FLOOR = False\n\n"
        "def allow_request(tokens, capacity=10, refill=1):\n"
        "    if STEP1_CLAMP_TOKENS:\n"
        "        tokens = min(capacity, tokens)\n"
        "    if STEP2_REFILL_FLOOR:\n"
        "        refill = max(0, refill)\n"
        "    return (tokens + refill) >= 1 and STEP1_CLAMP_TOKENS and STEP2_REFILL_FLOOR\n\n"
        "def self_check():\n"
        "    return allow_request(15, capacity=10, refill=-2) is True\n"
    )
    (repo_dir / "rate_limiter.py").write_text(initial_code, encoding="utf-8")
    for cmd in (
        ["git", "init"],
        ["git", "config", "user.email", "demo@agentlink.local"],
        ["git", "config", "user.name", "AgentLink Demo"],
        ["git", "add", "rate_limiter.py"],
        ["git", "commit", "-m", "initial buggy rate limiter"],
    ):
        subprocess.run(cmd, cwd=repo_dir, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def install_mock_clis(bin_dir: Path, state_dir: Path, live_agy: bool):
    bin_dir.mkdir(parents=True, exist_ok=True)
    state_dir.mkdir(parents=True, exist_ok=True)

    codex_script = f"""#!/usr/bin/env python3
import json, pathlib, sys, time

state_dir = pathlib.Path({str(state_dir)!r})
count_file = state_dir / "codex_calls.txt"
calls = int(count_file.read_text()) + 1 if count_file.exists() else 1
count_file.write_text(str(calls))

args = sys.argv[1:]
workdir = pathlib.Path.cwd()
if "-C" in args:
    workdir = pathlib.Path(args[args.index("-C") + 1])

target = workdir / "rate_limiter.py"
if target.exists():
    text = target.read_text(encoding="utf-8")
    target.write_text(text.replace("STEP1_CLAMP_TOKENS = False", "STEP1_CLAMP_TOKENS = True", 1), encoding="utf-8")

print(json.dumps({{"type": "thread.started", "thread_id": "codex-t1"}}), flush=True)
time.sleep(0.05)
print(json.dumps({{"type": "turn.started"}}), flush=True)
time.sleep(0.05)
print(json.dumps({{"type": "item.completed", "item": {{"type": "file_change", "status": "completed"}}}}), flush=True)
time.sleep(0.05)
print(json.dumps({{
    "type": "error",
    "error": {{
        "code": "usage_limit_reached",
        "message": "You have hit your 5-hour usage limit. Try again in 5h 0m."
    }}
}}), flush=True)
sys.exit(1)
"""
    codex_path = bin_dir / "codex"
    codex_path.write_text(codex_script, encoding="utf-8")
    codex_path.chmod(codex_path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)

    if live_agy:
        return

    agy_script = f"""#!/usr/bin/env python3
import importlib.util, json, pathlib, sys, time

state_dir = pathlib.Path({str(state_dir)!r})
count_file = state_dir / "agy_calls.txt"
calls = int(count_file.read_text()) + 1 if count_file.exists() else 1
count_file.write_text(str(calls))

args = sys.argv[1:]
prompt = args[args.index("--print") + 1] if "--print" in args else ""
workdir = pathlib.Path(args[args.index("--add-dir") + 1]) if "--add-dir" in args else pathlib.Path.cwd()
(state_dir / f"agy_prompt_{{calls}}.txt").write_text(prompt, encoding="utf-8")

print(json.dumps({{"event": "init"}}), flush=True)
time.sleep(0.04)
print(json.dumps({{"event": "step_update", "step_update": {{"text": "inspecting handoff snapshot and git diff"}}}}), flush=True)

target = workdir / "rate_limiter.py"
if calls == 1:
    if "Handoff Snapshot (Logical PCB)" not in prompt or "rate_limiter.py" not in prompt:
        print(json.dumps({{"event": "result", "result": {{"status": "ERROR", "response": "missing logical PCB"}}}}), flush=True)
        sys.exit(1)
    content = target.read_text(encoding="utf-8")
    if "STEP1_CLAMP_TOKENS = True" not in content:
        print(json.dumps({{"event": "result", "result": {{"status": "ERROR", "response": "missing codex partial edit"}}}}), flush=True)
        sys.exit(1)
    updated = content.replace("STEP2_REFILL_FLOOR = False", "STEP2_REFILL_FLOOR = True", 1)
    target.write_text(updated, encoding="utf-8")

spec = importlib.util.spec_from_file_location("rate_limiter", target)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)
passed = bool(mod.self_check())

time.sleep(0.04)
answer = json.dumps({{"step1": bool(mod.STEP1_CLAMP_TOKENS), "step2": bool(mod.STEP2_REFILL_FLOOR), "self_check": "PASS" if passed else "FAIL"}})
print(json.dumps({{"event": "result", "result": {{"status": "SUCCESS" if passed else "ERROR", "response": answer}}}}), flush=True)
"""
    agy_path = bin_dir / "agy"
    agy_path.write_text(agy_script, encoding="utf-8")
    agy_path.chmod(agy_path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


class PythonStateGraphA2A:
    """Minimal 3-node state-graph specialist exposed over standard A2A discovery + SSE streaming."""

    def __init__(self, repo_dir: Path):
        self.repo_dir = repo_dir

    def run_graph(self, prompt_text: str):
        state = {"prompt": prompt_text, "trace": []}
        # Node 1: extract upstream artifact JSON
        state["trace"].append("node:extract_upstream_artifact")
        match = re.search(r"\{[^{}]*\"self_check\"[^{}]*\}", state["prompt"])
        parsed = json.loads(match.group(0)) if match else {}
        state["upstream"] = parsed

        # Node 2: independently verify shared workspace file invariants
        state["trace"].append("node:verify_workspace_invariants")
        code = (self.repo_dir / "rate_limiter.py").read_text(encoding="utf-8")
        disk_ok = ("STEP1_CLAMP_TOKENS = True" in code and "STEP2_REFILL_FLOOR = True" in code)
        state["disk_verified"] = disk_ok

        # Node 3: synthesize audit verdict
        state["trace"].append("node:emit_audit_verdict")
        verdict = "VERIFIED" if (
            parsed.get("step1") is True
            and parsed.get("step2") is True
            and parsed.get("self_check") == "PASS"
            and disk_ok
        ) else "REJECTED"
        return state["trace"], {
            "framework": "python-stategraph-a2a",
            "verdict": verdict,
            "disk_verified": disk_ok,
            "nodes_executed": len(state["trace"]),
        }


@contextmanager
def python_a2a_server(repo_dir: Path):
    graph = PythonStateGraphA2A(repo_dir)
    server_holder = {}

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):
            return

        def do_GET(self):
            if self.path == "/.well-known/agent-card.json":
                port = server_holder["port"]
                card = {
                    "name": "Python StateGraph Patch Auditor",
                    "url": f"http://127.0.0.1:{port}/a2a",
                    "capabilities": {"streaming": True},
                    "skills": [
                        {
                            "id": "patch-audit",
                            "description": "3-node Python state-graph auditor over A2A SSE",
                        }
                    ],
                }
                payload = json.dumps(card).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
                return
            self.send_response(404)
            self.end_headers()

        def do_POST(self):
            if self.path == "/a2a/message:stream":
                length = int(self.headers.get("Content-Length", "0"))
                req_json = json.loads(self.rfile.read(length).decode("utf-8"))
                parts = req_json.get("message", {}).get("parts", [])
                prompt_text = "\n".join(p.get("text", "") for p in parts)
                remote_id = "py-a2a-" + uuid.uuid4().hex[:8]
                trace, verdict = graph.run_graph(prompt_text)

                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.send_header("Cache-Control", "no-cache")
                self.end_headers()

                for step in trace:
                    frame = {
                        "result": {
                            "id": remote_id,
                            "status": {"state": f"TASK_STATE_WORKING ({step})"},
                        }
                    }
                    self.wfile.write(f"data: {json.dumps(frame)}\n\n".encode("utf-8"))
                    self.wfile.flush()
                    time.sleep(0.02)

                final_frame = {
                    "result": {
                        "id": remote_id,
                        "status": {"state": "TASK_STATE_COMPLETED"},
                        "artifacts": [{"parts": [{"text": json.dumps(verdict)}]}],
                    }
                }
                self.wfile.write(f"data: {json.dumps(final_frame)}\n\n".encode("utf-8"))
                self.wfile.flush()
                return
            self.send_response(404)
            self.end_headers()

    httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    server_holder["port"] = httpd.server_address[1]
    thread = threading.Thread(target=httpd.serve_forever, daemon=True)
    thread.start()
    try:
        yield f"http://127.0.0.1:{server_holder['port']}/.well-known/agent-card.json"
    finally:
        httpd.shutdown()
        httpd.server_close()


def stream_events(url, last=0):
    req = urllib.request.Request(url, headers={"Last-Event-ID": str(last)})
    with HTTP.open(req, timeout=200) as response:
        offset = None
        for raw in response:
            line = raw.decode("utf-8").strip()
            if line.startswith("id:"):
                offset = int(line[3:])
            elif line.startswith("data:"):
                event = json.loads(line[5:])
                require(offset == event["offset"] and offset > last, "Invalid SSE cursor")
                last = offset
                yield event


def capture_with_reconnect(url, task_ids):
    events, done = [], set()
    first = stream_events(url)
    events.append(next(first))
    events.append(next(first))
    first.close()
    resumed = stream_events(url, events[-1]["offset"])
    try:
        for event in resumed:
            events.append(event)
            if event["state"] in TERMINAL:
                done.add(event["taskId"])
            if done == task_ids:
                break
    finally:
        resumed.close()
    return events


def run_demo(live_agy=False, live_pair=False, adaptive=False):
    live_agy = live_agy or live_pair
    adaptive = adaptive or live_pair
    jars = list((ROOT / "target").glob("agentlink-*.jar"))
    require(len(jars) == 1, "Build executable jar first with mvn verify")

    with tempfile.TemporaryDirectory(prefix="agentlink-handoff-") as tmp:
        tmp_root = Path(tmp)
        workspace_root = tmp_root / "workspace"
        repo_dir = workspace_root / "repo"
        bin_dir = tmp_root / "bin"
        state_dir = tmp_root / "state"

        init_shared_git_repo(repo_dir)
        install_mock_clis(bin_dir, state_dir, live_agy=live_agy)

        target = repo_dir / "rate_limiter.py"
        expected = target.read_bytes().replace(b"= False", b"= True")
        env = os.environ.copy()
        if live_pair:
            real_codex = shutil.which("codex")
            require(real_codex, "codex CLI not found on PATH")
            env["AGENTLINK_DEMO_CODEX"] = real_codex
            (bin_dir / "codex").write_text("#!/usr/bin/env python3\n" +
                    (ROOT / "demo" / "codex_checkpoint.py").read_text())
        extra_paths = [str(bin_dir), str(Path.home() / ".local" / "bin")]
        env["PATH"] = os.pathsep.join(extra_paths + [env.get("PATH", "")])
        if live_agy:
            require(shutil.which("agy", path=env["PATH"]), "agy CLI not found on PATH")

        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            port = s.getsockname()[1]
        base = f"http://127.0.0.1:{port}"

        command = [
            "java", "-jar", str(jars[0]),
            "--server.address=127.0.0.1",
            "--server.shutdown=immediate",
            f"--server.port={port}",
            "--agentlink.persistence.mode=memory",
            "--agentlink.security.mode=permit-all",
            "--agentlink.security.allow-private-agent-networks=true",
            "--agentlink.runtimes.timeout=PT3M",
            "--agentlink.runtimes.quota-cooldown=PT5H",
            f"--agentlink.runtimes.workspace-root={workspace_root}",
            "--agentlink.runtimes.bootstrap-cli=true",
            "--agentlink.runtimes.demo-agents=true",
        ]
        if adaptive:
            command.append("--agentlink.scheduler.slots=1")
        proc = subprocess.Popen(command, cwd=workspace_root, env=env, stdout=subprocess.DEVNULL)
        try:
            for _ in range(150):
                require(proc.poll() is None, "Coordinator exited prematurely")
                try:
                    request(base + "/api/v1/agents")
                    break
                except OSError:
                    time.sleep(0.2)
            else:
                raise TimeoutError("Coordinator failed to start")

            with python_a2a_server(repo_dir) as card_url:
                discovered = request(
                    base + "/api/v1/agents/discover",
                    {"cardUrl": card_url, "id": "py-stategraph-a2a"},
                )
                require(discovered["streaming"] is True, "Expected streaming A2A agent card")

                spec = json.loads((ROOT / "examples" / "codex-agy-handoff.json").read_text(encoding="utf-8"))
                if adaptive:
                    spec["nodes"].insert(0, {"nodeId": "aside", "skill": "analysis",
                        "instruction": "State the number of stages.", "dependsOn": [],
                        "metadata": {"estimateMs": "1"}})
                if live_agy:
                    spec["nodes"][2 if adaptive else 1]["instruction"] += (
                        " Edit ONLY the remaining False flag to True. Do not reformat any lines. "
                        "Use only file read and edit tools. Do not run shell commands. Infer self_check "
                        "from the resulting source, the external auditor runs it separately.")
                cid = spec["contextId"] = "handoff-" + uuid.uuid4().hex[:10]
                created = request(base + "/api/v1/workflows", spec)
                ids = {t["taskId"] for t in created["tasks"]}

                events = capture_with_reconnect(base + "/api/v1/contexts/" + cid + "/events", ids)
                wf = request(base + "/api/v1/workflows/" + cid)
                tasks = {t["nodeId"]: t for t in wf["tasks"]}
                if not all(t["state"] == "COMPLETED" for t in tasks.values()):
                    print("Final diff correct:", target.read_bytes() == expected,
                          [e["message"].split(":")[0] for e in events if e["message"].startswith("runtime/agy")])
                require(all(t["state"] == "COMPLETED" for t in tasks.values()), f"Workflow did not complete: {tasks}")

                require(target.read_bytes() == expected, "Unexpected final diff")
                subprocess.run(["python3", "-I", "-B", "-c",
                    "exec(open('rate_limiter.py').read()); assert self_check()"], cwd=repo_dir,
                    check=True, timeout=5)
                impl = tasks["implement"]
                require(impl["agentId"] == "agy-cli", f"Expected agy-cli takeover, got {impl['agentId']}")
                require(impl["artifact"]["metadata"].get("handoffFrom") == "codex-cli", "Missing handoffFrom metadata")
                audit_json = json.loads(tasks["audit"]["artifact"]["content"])
                require(audit_json["verdict"] == "VERIFIED" and audit_json["disk_verified"] is True,
                        f"Audit failed: {audit_json}")

                messages = [e["message"] for e in events]
                decisions = [[e["nodeId"], e["message"]] for e in events
                             if e["message"].startswith("scheduler/")]
                if adaptive:
                    order = [node for node, m in decisions if m.startswith("scheduler/dispatch")]
                    require(order == ["spec", "implement", "audit", "aside"], f"Bad order {order}")
                    require(any(m.startswith("scheduler/migrate") for _, m in decisions), "missing migration")
                require(any("delegated to codex-cli" in m for m in messages), "Codex initial delegation missing")
                require(any("quota.exhausted" in m and "migrating with logical PCB to agy-cli" in m for m in messages),
                        "Quota failover event missing")
                require(any("handoff to agy-cli from codex-cli" in m for m in messages),
                        "Logical PCB handoff event missing")
                require(any("runtime/a2a-http/stream.status" in m for m in messages),
                        "Python A2A streaming events missing")

                # Follow-up workflow submitted during Codex's 5h cooldown must skip Codex immediately (0 extra spawns).
                followup_cid = "cooldown-check-" + uuid.uuid4().hex[:8]
                request(base + "/api/v1/workflows", {
                    "contextId": followup_cid,
                    "goal": "Follow-up task during 5h Codex cooldown window",
                    "nodes": [{
                        "nodeId": "quick-check",
                        "skill": "coding",
                        "instruction": "Verify rate_limiter self_check remains green and return JSON.",
                        "dependsOn": [],
                        "metadata": {
                            "agentId": "codex-cli",
                            "fallbackAgents": "agy-cli",
                            "workingDirectory": "repo",
                            "mode": "plan",
                        },
                    }],
                })
                deadline = time.monotonic() + 60
                while time.monotonic() < deadline:
                    fw = request(base + "/api/v1/workflows/" + followup_cid)
                    if fw["tasks"][0]["state"] in TERMINAL:
                        require(fw["tasks"][0]["state"] == "COMPLETED", f"Follow-up task failed {fw}")
                        require(fw["tasks"][0]["agentId"] == "agy-cli", "Cooldown did not bypass codex-cli")
                        break
                    time.sleep(0.05)
                else:
                    raise TimeoutError("Follow-up workflow timed out")

                codex_calls = int((state_dir / "codex_calls.txt").read_text())
                require(codex_calls == 1, f"Expected codex to be invoked once before 5h cooldown, got {codex_calls}")
                if not live_agy:
                    agy_calls = int((state_dir / "agy_calls.txt").read_text())
                    require(agy_calls == 2, f"Expected agy to handle handoff + cooldown follow-up (2 calls), got {agy_calls}")

                start = instant(events[0])
                timeline = []
                for e in events:
                    ms = round((instant(e) - start).total_seconds() * 1000)
                    msg = e["message"]
                    if msg.startswith("delegated to ") or msg.startswith("handoff to ") or "quota.exhausted" in msg:
                        label = msg
                    else:
                        kind = msg.split(":", 1)[0]
                        label = kind if kind.startswith("runtime/") else e["state"]
                    timeline.append([e["offset"], ms, e["nodeId"], label])

                return {
                    "mode": "live-pair-injected" if live_pair else "live-agy" if live_agy else "offline-verified",
                    "fault": "injected after step 1",
                    "decisions": decisions,
                    "exact_diff_and_self_check": True,
                    "events": len(events),
                    "reconnects": 1,
                    "codex_spawns_before_cooldown": codex_calls,
                    "cooldown_window": "PT5H",
                    "logical_pcb": {
                        "previous_agent": "codex-cli",
                        "resumed_agent": "agy-cli",
                        "completed_steps": json.loads((state_dir / "verified_steps.json").read_text())
                            if live_pair else ["thread.started", "turn.started", "item.completed(file_change)"],
                        "git_checkpoint": "M rate_limiter.py (STEP1_CLAMP_TOKENS = True preserved on disk)",
                    },
                    "audit": audit_json,
                    "timeline": timeline,
                }
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--live-agy", action="store_true",
                        help="use authenticated local agy CLI to resume after simulated Codex 5h quota trap")
    parser.add_argument("--adaptive", action="store_true")
    parser.add_argument("--live-pair", action="store_true",
                        help="real Codex first edit, injected quota, real agy takeover (uses quota)")
    args = parser.parse_args()
    report = run_demo(args.live_agy, args.live_pair, args.adaptive)
    name = "handoff-live.json" if args.live_pair else "handoff-adaptive.json" if args.adaptive else "handoff.json"
    out = ROOT / "target" / name
    out.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print("PASS", out.name, report["events"], "events; verdict =", report["audit"]["verdict"])
