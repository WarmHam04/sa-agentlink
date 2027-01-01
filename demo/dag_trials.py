"""Counterbalanced end-to-end CLI trials. Use --live explicitly."""
import argparse
import json
import statistics
import tempfile
import uuid
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor

from handoff_demo import stream_events, instant
from paired import AGENTS, CASES, correct, node
from quota_guard import managed_coordinator, request, TERMINAL

POLICIES = ["FULL", "LEAST_LOAD", "NO_HISTORY", "NO_AFFINITY", "NO_RANK", "LEGACY"]
# Each block uses the same tasks for all arms. Reverse order on the second block.
BLOCKS = [(4, 5, 6, 7), (8, 9, 10, 11)]


def fit(rows):
    result = {}
    for agent in AGENTS:
        train = [r for r in rows if r["agent"] == agent and r["split"] == "train" and r["index"] < 4
                 and r["state"] == "COMPLETED"]
        if sorted(r["index"] for r in train) != list(range(4)):
            raise ValueError("Need four complete calibration tasks per CLI")
        result["calibratedMs." + agent] = str(int(statistics.median(r["ms"] for r in train)))
    return result


def graph(root, block, calibration):
    nodes = []
    for k, i in enumerate(BLOCKS[block]):
        folder = root / ("shared" if k >= 2 else "other" + str(k))
        path = folder / "bug.py"
        prior = path.read_text() if path.exists() else ""
        task = node(i, folder, AGENTS[block] if k == 2 else None)
        if prior:
            path.write_text(prior + "\n" + path.read_text())
        task["instruction"] = "Target function " + CASES[i][0] + ". " + task["instruction"]
        task["nodeId"] = ["a", "b", "seed", "child"][k]
        task["dependsOn"] = ["seed"] if k == 3 else []
        task["metadata"].update(calibration)
        nodes.append(task)
    return nodes


def trial(block, policy, calibration):
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        nodes = graph(root, block, calibration)
        with managed_coordinator(root, "PT5H", slots=2, policy=policy, timeout="PT2M") as base:
            api = base + "/api/v1"
            cid = uuid.uuid4().hex
            request(api + "/workflows", {"contextId": cid, "goal": "Fix four expressions", "nodes": nodes})
            events = stream_events(api + "/contexts/" + cid + "/events")
            seen, decisions = set(), []
            try:
                first = next(events)
                for e in events:
                    elapsed = round((instant(e) - instant(first)).total_seconds() * 1000)
                    if e["message"].startswith("scheduler/"):
                        decisions.append([elapsed, e["nodeId"], e["message"]])
                    if e["state"] in TERMINAL:
                        seen.add(e["nodeId"])
                    if len(seen) == len(nodes):
                        break
            finally:
                events.close()
            if len(seen) != len(nodes):
                raise RuntimeError("incomplete stream")
            tasks = request(api + "/workflows/" + cid)["tasks"]
            results = {}
            for task in tasks:
                name = task["nodeId"]
                i = BLOCKS[block][["a", "b", "seed", "child"].index(name)]
                answer = (task.get("artifact") or {}).get("content", "")
                results[name] = dict(index=i, agent=task["agentId"], state=task["state"],
                                     passed=task["state"] == "COMPLETED" and correct(i, answer))
            return dict(block=block, policy=policy, ms=elapsed, tasks=results, decisions=decisions)


def run(output, calibration):
    rows = json.loads(output.read_text()) if output.exists() else []
    with ThreadPoolExecutor(2) as pool:
        for block, order in enumerate([POLICIES, POLICIES[::-1]]):
            for start in range(0, len(order), 2):
                pending = [p for p in order[start:start+2]
                           if not any(r["policy"] == p and r["block"] == block for r in rows)]
                jobs = [pool.submit(trial, block, p, calibration) for p in pending]
                for job in jobs:
                    row = job.result()
                    print(row["block"], row["policy"], row["ms"], row["tasks"], flush=True)
                    rows.append(row)
                    output.write_text(json.dumps(rows, indent=2) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--live", action="store_true", required=True)
    parser.add_argument("--paired", type=Path, default=Path("target/paired.json"))
    parser.add_argument("--output", type=Path, default=Path("target/dags.json"))
    args = parser.parse_args()
    run(args.output, fit(json.loads(args.paired.read_text())))
