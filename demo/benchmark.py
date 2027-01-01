"""Reproducible local scheduling, SSE cursor replay, and cross-core failover benchmark for SA-AgentLink."""
from contextlib import contextmanager
import json
import os
from pathlib import Path
import socket
import stat
import statistics
import subprocess
import tempfile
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


def percentile(values, pct):
    ordered = sorted(values)
    idx = min(len(ordered) - 1, max(0, int(round((pct / 100.0) * (len(ordered) - 1)))))
    return round(ordered[idx], 2)


def install_fast_failover_clis(bin_dir: Path):
    bin_dir.mkdir(parents=True, exist_ok=True)
    codex = bin_dir / "codex"
    codex.write_text(
        "#!/usr/bin/env python3\nimport json, sys\n"
        "print(json.dumps({'type':'error','error':{'code':'usage_limit_reached','message':'5-hour limit reached'}}), flush=True)\n"
        "sys.exit(1)\n",
        encoding="utf-8",
    )
    codex.chmod(codex.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)

    agy = bin_dir / "agy"
    agy.write_text(
        "#!/usr/bin/env python3\nimport json\n"
        "print(json.dumps({'event':'result','result':{'status':'SUCCESS','response':'{\"ok\":true}'}}), flush=True)\n",
        encoding="utf-8",
    )
    agy.chmod(agy.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


@contextmanager
def boot_coordinator():
    jars = list((ROOT / "target").glob("agentlink-*.jar"))
    require(len(jars) == 1, "Build executable jar first with mvn verify")
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    base = f"http://127.0.0.1:{port}"
    with tempfile.TemporaryDirectory(prefix="agentlink-bench-") as tmp:
        tmp_path = Path(tmp)
        work = tmp_path / "work"
        work.mkdir()
        bin_dir = tmp_path / "bin"
        install_fast_failover_clis(bin_dir)
        env = os.environ.copy()
        env["PATH"] = str(bin_dir) + os.pathsep + env.get("PATH", "")

        cmd = [
            "java", "-jar", str(jars[0]),
            "--server.address=127.0.0.1",
            "--server.shutdown=immediate",
            f"--server.port={port}",
            "--agentlink.persistence.mode=memory",
            "--agentlink.security.mode=permit-all",
            f"--agentlink.runtimes.workspace-root={work}",
            "--agentlink.runtimes.bootstrap-cli=true",
            "--agentlink.runtimes.demo-agents=true",
            "--agentlink.execution.pool-size=16",
        ]
        proc = subprocess.Popen(cmd, cwd=work, env=env, stdout=subprocess.DEVNULL)
        try:
            for _ in range(150):
                require(proc.poll() is None, "Coordinator exited during startup")
                try:
                    request(base + "/api/v1/agents")
                    break
                except OSError:
                    time.sleep(0.2)
            else:
                raise TimeoutError("Coordinator startup timed out")
            yield base
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()


def await_workflow(api, cid):
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        wf = request(f"{api}/workflows/{cid}")
        if all(t["state"] in TERMINAL for t in wf["tasks"]):
            require(all(t["state"] == "COMPLETED" for t in wf["tasks"]), f"Task failed in {cid}")
            return wf
        time.sleep(0.005)
    raise TimeoutError(f"Workflow {cid} timed out")


def run_benchmark():
    with boot_coordinator() as base:
        api = base + "/api/v1"
        # Warm-up
        warm_id = "warm-" + uuid.uuid4().hex[:8]
        request(f"{api}/workflows", {
            "contextId": warm_id,
            "goal": "warmup",
            "nodes": [{"nodeId": "w", "skill": "analysis", "instruction": "warmup", "dependsOn": []}],
        })
        await_workflow(api, warm_id)

        # 1. 8-way fan-out + 1 barrier join (9 tasks/workflow x 20 workflows = 180 tasks)
        branches = [
            {"nodeId": f"b{i}", "skill": "analysis" if i % 2 == 0 else "knowledge-search",
             "instruction": f"branch {i}", "dependsOn": []}
            for i in range(8)
        ]
        join_node = {
            "nodeId": "aggregate",
            "skill": "report-generation",
            "instruction": "join 8 branches",
            "dependsOn": [f"b{i}" for i in range(8)],
        }
        workflow_count = 20
        latencies_ms = []
        t_batch_start = time.perf_counter()
        last_cid = None
        for i in range(workflow_count):
            cid = f"bench-{i}-" + uuid.uuid4().hex[:6]
            last_cid = cid
            t0 = time.perf_counter()
            request(f"{api}/workflows", {"contextId": cid, "goal": "fanout-8", "nodes": branches + [join_node]})
            await_workflow(api, cid)
            latencies_ms.append((time.perf_counter() - t0) * 1000.0)
        batch_sec = time.perf_counter() - t_batch_start
        total_tasks = workflow_count * 9

        # 2. SSE Last-Event-ID replay latency on completed 9-node DAG
        t_sse = time.perf_counter()
        req = urllib.request.Request(f"{api}/contexts/{last_cid}/events", headers={"Last-Event-ID": "0"})
        replayed = 0
        done = set()
        with HTTP.open(req, timeout=10) as resp:
            for raw in resp:
                line = raw.decode("utf-8").strip()
                if line.startswith("data:"):
                    ev = json.loads(line[5:])
                    replayed += 1
                    if ev["state"] in TERMINAL:
                        done.add(ev["taskId"])
                    if len(done) == 9:
                        break
        sse_replay_ms = round((time.perf_counter() - t_sse) * 1000.0, 2)

        # 3. Quota trap -> Logical PCB -> Antigravity failover latency + subsequent cooldown bypass latency
        failover_cid = "failover-" + uuid.uuid4().hex[:6]
        t_fo = time.perf_counter()
        request(f"{api}/workflows", {
            "contextId": failover_cid,
            "goal": "measure cross-core quota failover",
            "nodes": [{
                "nodeId": "code",
                "skill": "coding",
                "instruction": "implement",
                "dependsOn": [],
                "metadata": {"agentId": "codex-cli", "fallbackAgents": "agy-cli"},
            }],
        })
        await_workflow(api, failover_cid)
        failover_ms = round((time.perf_counter() - t_fo) * 1000.0, 2)

        bypass_cid = "bypass-" + uuid.uuid4().hex[:6]
        t_by = time.perf_counter()
        request(f"{api}/workflows", {
            "contextId": bypass_cid,
            "goal": "measure cooldown direct bypass",
            "nodes": [{
                "nodeId": "code",
                "skill": "coding",
                "instruction": "implement",
                "dependsOn": [],
                "metadata": {"agentId": "codex-cli", "fallbackAgents": "agy-cli"},
            }],
        })
        await_workflow(api, bypass_cid)
        cooldown_bypass_ms = round((time.perf_counter() - t_by) * 1000.0, 2)

        return {
            "fanout_workflows": workflow_count,
            "tasks_per_workflow": 9,
            "total_tasks": total_tasks,
            "workflow_latency_p50_ms": percentile(latencies_ms, 50),
            "workflow_latency_p95_ms": percentile(latencies_ms, 95),
            "workflow_latency_mean_ms": round(statistics.mean(latencies_ms), 2),
            "sequential_workflow_throughput_tasks_per_sec": round(total_tasks / batch_sec, 1),
            "sse_replay_events": replayed,
            "sse_replay_latency_ms": sse_replay_ms,
            "quota_trap_failover_e2e_ms": failover_ms,
            "cooldown_direct_bypass_e2e_ms": cooldown_bypass_ms,
        }


if __name__ == "__main__":
    result = run_benchmark()
    out = ROOT / "target" / "benchmark.json"
    out.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print("PASS benchmark:", json.dumps(result, indent=2))
