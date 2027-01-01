"""Run a coding task on Codex CLI with automatic 5h-quota Logical PCB failover to Antigravity CLI."""
import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import time
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[1]
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))
TERMINAL = {"COMPLETED", "FAILED", "CANCELED", "REJECTED"}


def request(url, payload=None):
    body = json.dumps(payload).encode("utf-8") if payload is not None else None
    headers = {"Content-Type": "application/json"} if body is not None else {}
    req = urllib.request.Request(url, data=body, headers=headers)
    with HTTP.open(req, timeout=15) as response:
        return json.load(response)


@contextmanager
def managed_coordinator(workspace: Path, cooldown: str, slots=0, bin_dir=None, policy="FULL", timeout="PT10M"):
    jars = list((ROOT / "target").glob("agentlink-*.jar"))
    if len(jars) != 1:
        raise RuntimeError("Build executable jar first with: sh demo/launch.sh (or mvn verify)")
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    base = f"http://127.0.0.1:{port}"
    env = os.environ.copy()
    extra = [str(Path.home() / ".local" / "bin"),
             "/Applications/ChatGPT.app/Contents/Resources/codex-cli/CodexCLI.app/Contents/MacOS"]
    env["PATH"] = os.pathsep.join([env.get("PATH", "")] + [p for p in extra if Path(p).exists()])
    if bin_dir:
        env["PATH"] = str(bin_dir) + os.pathsep + env["PATH"]
    cmd = [
        "java", "-jar", str(jars[0]),
        "--server.address=127.0.0.1",
        f"--agentlink.scheduler.slots={slots}",
        f"--agentlink.runtimes.timeout={timeout}",
        f"--agentlink.scheduler.policy={policy}",
        "--server.shutdown=immediate",
        f"--server.port={port}",
        "--agentlink.persistence.mode=memory",
        "--agentlink.security.mode=permit-all",
        f"--agentlink.runtimes.workspace-root={workspace}",
        f"--agentlink.runtimes.quota-cooldown={cooldown}",
        "--agentlink.runtimes.bootstrap-cli=true",
        "--agentlink.runtimes.demo-agents=false",
    ]
    proc = subprocess.Popen(cmd, cwd=workspace, env=env, stdout=subprocess.DEVNULL)
    try:
        for _ in range(150):
            if proc.poll() is not None:
                raise RuntimeError("Coordinator exited prematurely")
            try:
                request(base + "/api/v1/agents")
                break
            except OSError:
                time.sleep(0.2)
        else:
            raise TimeoutError("Coordinator did not start")
        yield base
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()


def execute_task(base: str, instruction: str, write_enabled: bool):
    api = base + "/api/v1"
    cid = "guard-" + uuid.uuid4().hex[:10]
    spec = {
        "contextId": cid,
        "goal": instruction,
        "nodes": [{
            "nodeId": "work",
            "skill": "coding",
            "instruction": instruction,
            "dependsOn": [],
            "metadata": {
                "agentId": "codex-cli",
                "fallbackAgents": "agy-cli",
                "workingDirectory": ".",
                "sandbox": "workspace-write" if write_enabled else "read-only",
                "mode": "accept-edits" if write_enabled else "plan",
            },
        }],
    }
    created = request(f"{api}/workflows", spec)
    task_id = created["tasks"][0]["taskId"]
    req = urllib.request.Request(f"{api}/contexts/{cid}/events", headers={"Last-Event-ID": "0"})
    with HTTP.open(req, timeout=620) as resp:
        for raw in resp:
            line = raw.decode("utf-8").strip()
            if line.startswith("data:"):
                ev = json.loads(line[5:])
                print(f"[#{ev['offset']}] {ev['state']}: {ev['message']}", file=sys.stderr, flush=True)
                if ev["taskId"] == task_id and ev["state"] in TERMINAL:
                    break
    final_task = request(f"{api}/workflows/{cid}")["tasks"][0]
    if final_task["state"] != "COMPLETED":
        raise RuntimeError(f"Task {final_task['state']}: {final_task.get('error')}")
    meta = final_task["artifact"].get("metadata", {})
    print(f"\n=== Completed on {final_task['agentId']} "
          f"(handoffFrom={meta.get('handoffFrom', 'none')}) ===", file=sys.stderr)
    print(final_task["artifact"]["content"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", default=".", help="target Git repository / directory")
    parser.add_argument("--prompt", required=True, help="coding instruction to execute")
    parser.add_argument("--write", action="store_true",
                        help="enable Codex workspace-write and Antigravity accept-edits")
    parser.add_argument("--server", default="",
                        help="reuse a long-running SA-AgentLink URL (e.g. http://127.0.0.1:8096) to preserve 5h cooldown across runs")
    parser.add_argument("--cooldown", default="PT5H", help="quota cooldown duration (default PT5H)")
    args = parser.parse_args()
    workspace = Path(args.workspace).resolve()
    if not workspace.is_dir():
        parser.error(f"workspace does not exist: {workspace}")
    if args.server:
        execute_task(args.server.rstrip("/"), args.prompt, args.write)
    else:
        with managed_coordinator(workspace, args.cooldown) as base:
            execute_task(base, args.prompt, args.write)


if __name__ == "__main__":
    main()
