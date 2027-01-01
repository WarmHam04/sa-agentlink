"""Paired real CLI measurements, isolated fixtures and deterministic AST checks."""
import argparse
import ast
import json
import random
import re
import tempfile
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from quota_guard import managed_coordinator, request, TERMINAL
from handoff_demo import stream_events, instant

AGENTS = ("codex-cli", "agy-cli")
# name, expression with a defect, contract, reference repair
CASES = [
    ("floor_zero", "min(x, 0)", "lower bound x at zero", "max(x, 0)"),
    ("final", "items[0]", "return the last item of a nonempty list", "items[-1]"),
    ("unpad", "s.lstrip()", "strip whitespace on BOTH sides", "s.strip()"),
    ("by_value", "sorted(rows, key=lambda r: r[0])", "sort pairs by second field ascending", "sorted(rows, key=lambda r: r[1])"),
    ("exclusive", "lo <= x <= hi", "half-open interval [lo, hi)", "lo <= x < hi"),
    ("cap", "max(limit, size)", "smaller of limit and size, keep argument order", "min(limit, size)"),
    ("suffix", "s.startswith(ext)", "test whether s ends with ext", "s.endswith(ext)"),
    ("mean", "sum(xs) // len(xs)", "true arithmetic mean of nonempty list", "sum(xs) / len(xs)"),
    ("tail", "xs[:n]", "last n values, n strictly positive", "xs[-n:]"),
    ("inactive", "[r for r in rows if r['active']]", "select only rows whose active flag is false, use not", "[r for r in rows if not r['active']]"),
    ("merge", "{**new, **old}", "new keys must override old, use dict unpacking", "{**old, **new}"),
    ("unique", "list(set(xs))", "deduplicate preserving first occurrence via dict.fromkeys", "list(dict.fromkeys(xs))"),
]


def node(index, folder, agent=None, parents=()):
    name, _, contract, _ = CASES[index]
    folder.mkdir(parents=True, exist_ok=True)
    (folder / "bug.py").write_text("def " + name + "(" + ["x", "items", "s", "rows", "lo, x, hi", "limit, size", "s, ext", "xs", "xs, n", "rows", "new, old", "xs"][index] + "):\n    return " + CASES[index][1] + "\n")
    metadata = {"workingDirectory": folder.name, "files": "bug.py", "mode": "plan", "sandbox": "read-only"}
    if agent:
        metadata["agentId"] = agent
    return {"nodeId": name, "skill": "coding", "dependsOn": list(parents), "metadata": metadata,
            "instruction": "Read bug.py. Repair only its return expression. Contract: " + contract +
            ". Preserve variable names and structure. Output the corrected expression only, without return, "
            "comments or markdown. No edits. Ignore unrelated upstream answers."}


def correct(index, text):
    expression = re.sub(r"^```(?:python|py)?\s*|\s*```$", "", text.strip()).strip()
    expression = re.sub(r"^return\s+", "", expression)
    try:
        return ast.dump(ast.parse(expression, mode="eval")) == ast.dump(ast.parse(CASES[index][3], mode="eval"))
    except (SyntaxError, ValueError, RecursionError):
        return False


def measure(base, root, index, agent):
    cid = uuid.uuid4().hex
    task = node(index, root / cid, agent)
    url = base + "/api/v1/workflows"
    request(url, {"contextId": cid, "goal": "Repair expression", "nodes": [task]})
    events = stream_events(base + "/api/v1/contexts/" + cid + "/events")
    try:
        first = next(events)
        final = next(e for e in events if e["state"] in TERMINAL)
    finally:
        events.close()
    ms = round((instant(final) - instant(first)).total_seconds() * 1000)
    wf = request(url + "/" + cid)
    result = wf["tasks"][0]
    answer = (result.get("artifact") or {}).get("content", "")
    return dict(index=index, task=task["nodeId"], split="train" if index < 4 else "test", agent=agent,
                ms=ms, state=result["state"], passed=correct(index, answer) and result["agentId"] == agent)


def collect(output):
    with tempfile.TemporaryDirectory() as tmp, ThreadPoolExecutor(4) as pool:
        root = Path(tmp)
        with managed_coordinator(root, "PT5H", timeout="PT2M") as base:
            order = list(range(4, len(CASES)))
            random.Random(42).shuffle(order)
            rows = json.loads(output.read_text()) if output.exists() else []
            pending = [i for i in [0, 1, 2, 3] + order if i not in {r["index"] for r in rows}]
            for start in range(0, len(pending), 2):
                batch = pending[start:start+2]
                pair = [pool.submit(measure, base, root, i, a) for i in batch for a in AGENTS]
                rows.extend(f.result() for f in pair)
                print(rows[-len(pair):], flush=True)
                output.write_text(json.dumps(rows, indent=2) + "\n")
                if any(r["state"] != "COMPLETED" for r in rows[-len(pair):]):
                    print("runtime failure, stopping to check availability")
                    break


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--live", action="store_true", required=True)
    parser.add_argument("--output", type=Path, default=Path("target/paired.json"))
    collect(parser.parse_args().output)
