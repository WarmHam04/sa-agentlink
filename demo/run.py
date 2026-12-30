"""Boot an isolated local coordinator and check a real or offline DAG end to end."""
import argparse
from contextlib import contextmanager
from datetime import datetime
import json
import os
from pathlib import Path
import re
import shutil
import socket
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
    body = json.dumps(payload).encode() if payload is not None else None
    req = urllib.request.Request(url, data=body, headers={"Content-Type": "application/json"})
    with HTTP.open(req, timeout=8) as response:
        return json.load(response)


@contextmanager
def coordinator(live):
    jars = list((ROOT / "target").glob("agentlink-*.jar"))
    require(len(jars) == 1, "Build a single executable jar with mvn clean verify")
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    base = f"http://127.0.0.1:{port}"
    with tempfile.TemporaryDirectory(prefix="agentlink-") as work:
        command = ["java", "-jar", str(jars[0]), "--server.address=127.0.0.1", "--server.shutdown=immediate",
                   f"--server.port={port}", "--agentlink.persistence.mode=memory",
                   "--agentlink.security.mode=permit-all", "--agentlink.runtimes.timeout=PT3M",
                   f"--agentlink.runtimes.workspace-root={work}",
                   "--agentlink.runtimes.bootstrap-cli=" + str(live).lower(),
                   "--agentlink.runtimes.demo-agents=" + str(not live).lower()]
        proc = subprocess.Popen(command, cwd=work, stdout=subprocess.DEVNULL)
        try:
            for _ in range(150):
                require(proc.poll() is None, "Coordinator exited before startup")
                try:
                    request(base + "/api/v1/agents")
                    break
                except OSError:
                    time.sleep(.2)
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


def stream(url, last=0):
    req = urllib.request.Request(url, headers={"Last-Event-ID": str(last)})
    with HTTP.open(req, timeout=205) as response:
        offset = None
        for raw in response:
            line = raw.decode().strip()
            if line.startswith("id:"):
                offset = int(line[3:])
            elif line.startswith("data:"):
                event = json.loads(line[5:])
                require(offset == event["offset"] and offset > last, "Invalid SSE cursor")
                last = offset
                yield event
    raise RuntimeError("Unexpected end of stream")


def capture(url, ids):
    events, done = [], set()
    # Deliberately drop the connection after the first status. The new connection
    # must replay the remaining events through the final artifact.
    first = stream(url)
    events.append(next(first))
    first.close()
    resumed = stream(url, events[-1]["offset"])
    try:
        for e in resumed:
            events.append(e)
            if e["state"] in TERMINAL:
                done.add(e["taskId"])
                print(e["nodeId"], e["state"], flush=True)
            if done == ids:
                break
    finally:
        resumed.close()
    submitted = [e["taskId"] for e in events if e["state"] == "SUBMITTED"]
    require(set(submitted) == ids and len(submitted) == len(ids), "Incomplete replay")
    return events


def parse(content):
    text = re.sub(r"^\s*```(?:json)?\s*|\s*```\s*$", "", content).strip()
    return json.loads(text)


def validate_plan(plan):
    # Treat model output only as dependency edges. Never execute model-supplied
    # commands, prompts, paths or runtime IDs.
    require(isinstance(plan, dict) and set(plan) == {"policy", "measure", "decision"},
            "Unexpected planner nodes")
    require(plan["policy"] == [] and plan["measure"] == [] and
            plan["decision"] in (["policy", "measure"], ["measure", "policy"]),
            "Unsafe or incomplete dependency graph")
    return plan


def plan_release(api, goal):
    prompt = (f"Goal: {goal} No tools. Plan a minimal task DAG. Available steps: "
              "policy retrieves the active production requirement, measure computes the "
              "test pass rate from batches, decision compares results and decides release. "
              "Run independent steps concurrently. Return only one JSON object mapping "
              "each of the three step names to the array of its direct prerequisites. "
              "Use [] for roots. No other keys or text.")
    spec = {"goal": goal, "nodes": [{"nodeId": "planner", "skill": "code-review",
            "instruction": prompt, "dependsOn": [], "metadata": {"agentId": "codex-cli"}}]}
    workflow = request(api + "/workflows", spec)
    url = api + "/workflows/" + workflow["contextId"]
    deadline = time.monotonic() + 195
    while time.monotonic() < deadline:
        task = request(url)["tasks"][0]
        if task["state"] in TERMINAL:
            require(task["state"] == "COMPLETED", "Planner failed")
            return validate_plan(parse(task["artifact"]["content"]))
        time.sleep(.75)
    raise TimeoutError("Planning timed out")


def instant(event):
    # Python 3.9 accepts only three or six fractional digits.
    value = re.sub(r"(\.\d{6})\d+Z$", r"\1Z", event["timestamp"])
    return datetime.fromisoformat(value.replace("Z", "+00:00"))


def run(base, live, plan=False):
    api = base + "/api/v1"
    path = "codex-antigravity.json" if live else "workflow.json"
    spec = json.loads((ROOT / "examples" / path).read_text(encoding="utf8"))
    cid = spec["contextId"] = "demo-" + uuid.uuid4().hex
    cards = {a["id"]: a for a in request(api + "/agents")}
    if live:
        for node in spec["nodes"]:
            card = cards.get(node["metadata"]["agentId"])
            require(card and card["healthy"] and node["skill"] in
                    [s["name"] for s in card["skills"]], "Missing CLI or skill")
    if plan:
        edges = plan_release(api, spec["goal"])
        for node in spec["nodes"]:
            node["dependsOn"] = edges[node["nodeId"]]
        print("Codex plan validated", edges, flush=True)
    created = request(api + "/workflows", spec)
    ids = {t["taskId"] for t in created["tasks"]}
    repeated = request(api + "/workflows", spec)
    require({t["taskId"] for t in repeated["tasks"]} == ids, "Duplicate task execution")
    events = capture(api + "/contexts/" + cid + "/events", ids)
    tasks = {t["nodeId"]: t for t in request(api + "/workflows/" + cid)["tasks"]}
    for t in tasks.values():
        if t["state"] != "COMPLETED":
            print(t["nodeId"], t["error"])
    require(all(t["state"] == "COMPLETED" for t in tasks.values()), "Workflow failed")
    start = instant(events[0])

    def ms(event):
        return round((instant(event) - start).total_seconds() * 1000)

    summary = []
    for node in spec["nodes"]:
        name = node["nodeId"]
        task = tasks[name]
        item = request(base + "/a2a/tasks/" + task["taskId"])
        artifact = task["artifact"]
        require(item["id"] == artifact["taskId"] == task["taskId"] and
                item["artifacts"][0]["artifactId"] == artifact["id"], "Task mismatch")
        states = [e for e in events if e["taskId"] == task["taskId"]]
        working = next(e for e in states if e["state"] == "WORKING")
        require(states[-1]["artifactId"] == artifact["id"], "Missing completion event")
        for parent in node["dependsOn"]:
            require(any(e["nodeId"] == parent and e["state"] == "COMPLETED"
                        and e["offset"] < working["offset"] for e in events), "Broken DAG barrier")
        result = {"node": name, "agent": task["agentId"], "start_ms": ms(working),
                  "end_ms": ms(states[-1]), "depends_on": node["dependsOn"]}
        if live:
            expected = node["metadata"]["agentId"]
            require(task["agentId"] == expected and artifact["metadata"]["runtime"] ==
                    expected.split("-")[0], "Runtime mismatch")
            result["answer"] = parse(artifact["content"])
        summary.append(result)
    if live:
        require([x["answer"] for x in summary] == [
            {"rule": "R27", "minimum": 95}, {"passed": 93, "total": 100, "rate": 93},
            {"rule": "R27", "minimum": 95, "rate": 93, "decision": "HOLD"}
        ], "Unexpected response. No report exported.")
        require(max(x["start_ms"] for x in summary[:2]) < min(x["end_ms"] for x in summary[:2]),
                "No observed overlap")
    else:
        require(all(tasks[n]["artifact"]["content"] in tasks["write"]["artifact"]["content"]
                    for n in ("search", "analyze")), "Missing parent output")
    # Keep only transport facts. Exclude task IDs, paths and raw provider output.
    timeline = []
    for e in events:
        kind = e["message"].split(":", 1)[0]
        if not re.fullmatch(r"runtime/[a-z]+/[a-z_.]+", kind):
            kind = e["state"]
        timeline.append([e["offset"], ms(e), e["nodeId"], kind])
    return {"mode": "live" if live else "offline", "events": len(events),
            "planner": "codex-cli" if plan else "preset", "timeline": timeline,
            "reconnects": 1, "tasks": summary}


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--live", action="store_true", help="use authenticated Codex and agy CLIs")
    cli.add_argument("--plan", action="store_true", help="ask Codex for dependency edges")
    args = cli.parse_args()
    if args.plan and not args.live:
        cli.error("--plan requires --live")
    if args.live:
        os.environ["PATH"] += os.pathsep + str(Path.home() / ".local/bin")
        for tool in ("codex", "agy"):
            require(shutil.which(tool), f"{tool} not on PATH")
    with coordinator(args.live) as url:
        report = run(url, args.live, args.plan)
    out = ROOT / "target" / (report["mode"] + ".json")
    out.write_text(json.dumps(report, indent=2) + "\n")
    print("PASS", out.name, report["events"], "events")
