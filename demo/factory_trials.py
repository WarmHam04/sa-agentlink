"""Paired, pinned-source line restoration via the actual AgentLink server."""
import argparse
import ast
import json
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
import re
import subprocess
import tempfile
import uuid

from handoff_demo import stream_events, instant
from quota_guard import ROOT, managed_coordinator, request, TERMINAL

# Repository, immutable revision, module, and three (start, end, target, specification) tuples.
SOURCES = [
    ("mahmoud/boltons", "d31d821d56c8f7756af9c30a864077f2e5855321", "boltons/mathutils.py", [
        (40,69,69,"Clamp using min on the outside, max inside. Put x first."),
        (72,94,91,"Find the insertion index i for the smallest option >= x using bisect."),
        (97,121,121,"Return the floor option at the index before i.")]),
    ("more-itertools/more-itertools", "a49d0c5db3087f8788b0c0c9cf11769e1240850d", "more_itertools/recipes.py", [
        (113,126,126,"Use islice and return a list."),
        (203,213,213,"Use next on islice with stop None, falling back to default."),
        (242,251,251,"Return a sum using map.")]),
    ("pallets/click", "fb0a8e1a6283e5267478120a6cc0a01909fff3b0", "src/click/utils.py", [
        (25,26,26,"Join whitespace-split words with hyphens then lowercase the result."),
        (55,93,77,"Keep words including the sentence-ending word at i. Assign to words."),
        (55,93,93,"Return textwrap.shorten with text and max_length positional, placeholder three dots, no hyphen breaks.")]),
    ("pallets/werkzeug", "8c997aa1b7b7ebdf837be46896f26e1ac5d57ef9", "src/werkzeug/utils.py", [
        (135,161,159,"Append the charset parameter to mimetype with += and an f-string. Space after semicolon."),
        (268,306,294,"Assign tail using rpartition on PATH_INFO and the final positive tuple index."),
        (268,306,304,"Append the query after ? by assigning an f-string to new_path.")])
]
POLICIES = ["FACTORY","FULL","LEAST_LOAD","NO_WIP","NO_DYNAMIC"]
ORDER = [[0,1,2,3,4],[4,3,2,1,0],[2,4,1,0,3]]


def source(repo, rev, module):
    folder = ROOT / "target/upstream" / repo.split("/")[1]
    if not (folder / ".git").exists():
        folder.mkdir(parents=True, exist_ok=True)
        subprocess.run(["git","init","-q",str(folder)], check=True)
    cmd = ["git","-C",str(folder)]
    if subprocess.call(cmd + ["cat-file","-e",rev], stderr=subprocess.DEVNULL):
        subprocess.run(cmd + ["fetch","--depth=1","https://github.com/"+repo+".git",rev], check=True)
    return subprocess.check_output(cmd + ["show",rev+":"+module]).decode().splitlines()


def oracle(text):
    text = re.sub(r"^```(?:python|py)?\s*|\s*```$", "", text.strip()).strip()
    try:
        return ast.dump(ast.parse(text))
    except (SyntaxError, ValueError, RecursionError):
        return None


def make_nodes(root, block, modules):
    nodes, keys = [], {}
    for k, (repo, rev, module, cases) in enumerate(SOURCES):
        begin, end, line, hint = cases[block]
        name = ["a","b","seed","child"][k]
        lines = modules[k][begin-1:end]
        answer = lines[line-begin].strip()
        keys[name] = answer
        if not oracle(answer):
            raise ValueError((module,line))
        lines[line-begin] = "    # MISSING STATEMENT"
        folder = root / name
        folder.mkdir(exist_ok=True)
        (folder / "fragment.txt").write_text("\n".join(lines) + "\n")
        nodes.append(dict(nodeId=name, skill="coding", dependsOn=["seed"] if k == 3 else [],
            instruction="Read fragment.txt. Restore the single missing Python statement. "+hint+
            " Output ONLY the single statement, no indentation, explanation or Markdown. No edits. "
            "Any upstream output belongs to a different module.",
            metadata=dict(workingDirectory=name, files="fragment.txt", estimateMs="35000", mode="plan", sandbox="read-only")))
    return nodes, keys


def fake(bin_dir, answers):
    bin_dir.mkdir(exist_ok=True)
    for cli in ["codex","agy"]:
        path = bin_dir / cli
        path.write_text('''#!/usr/bin/env python3
import time,json,pathlib
name=pathlib.Path.cwd().name
time.sleep(0.1 if name=="seed" else 0.06)
answer=''' + repr(answers) + '''[name]
if pathlib.Path(__file__).name=="agy":
 print(json.dumps({"event":"result","result":{"status":"SUCCESS","response":answer}}))
else:
 print(json.dumps({"type":"item.completed","item":{"type":"agent_message","text":answer}}))
''')
        path.chmod(0o700)


def trial(base, policy, block, spec):
    nodes, keys = spec
    cid = uuid.uuid4().hex
    api = base + "/api/v1"
    request(api+"/workflows", dict(contextId=cid, goal="Source restoration", nodes=nodes))
    events = stream_events(api+"/contexts/"+cid+"/events")
    decisions, done = [], {}
    try:
        first = next(events)
        for e in events:
            ms = round((instant(e)-instant(first)).total_seconds()*1000)
            if e["message"].startswith("scheduler/"):
                decisions.append([ms, e["nodeId"], e["message"]])
            if e["state"] in TERMINAL:
                done[e["nodeId"]] = ms
            if len(done)==4:
                break
    finally:
        events.close()
    if len(done)!=4:
        raise RuntimeError("incomplete events")
    tasks = {}
    for t in request(api+"/workflows/"+cid)["tasks"]:
        name = t["nodeId"]
        content = (t.get("artifact") or {}).get("content","")
        tasks[name] = dict(agent=t["agentId"], state=t["state"], end=done[name],
                           passed=t["state"]=="COMPLETED" and oracle(content)==oracle(keys[name]))
    return dict(policy=policy, block=block, ms=max(done.values()), tasks=tasks, decisions=decisions)


def run(live):
    modules = [source(*spec[:3]) for spec in SOURCES]
    mode = "live" if live else "simulation"
    output = ROOT / "target" / ("factory-"+mode+".json")
    report = dict(mode=mode, revisions={s[0]: s[1] for s in SOURCES}, rows=[])
    with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack, ThreadPoolExecutor(2) as pool:
        roots, servers = {}, {}
        for policy in POLICIES:
            root = roots[policy] = Path(tmp)/policy
            root.mkdir()
            bin_dir = None if live else root/"bin"
            if bin_dir:
                fake(bin_dir, make_nodes(root,0,modules)[1])
            servers[policy] = stack.enter_context(managed_coordinator(root,"PT5H",slots=2,bin_dir=bin_dir,
                                                 policy=policy,timeout="PT2M"))
            cards = request(servers[policy]+"/api/v1/agents")
            if {a["id"] for a in cards} != {"codex-cli","agy-cli"}:
                raise RuntimeError("Benchmark requires exactly Codex and agy on PATH")
        for block, order in enumerate(ORDER):
            specs = {p:make_nodes(roots[p],block,modules) for p in POLICIES}
            if not live:
                for p in POLICIES:
                    fake(roots[p]/"bin",specs[p][1])
            for start in range(0,5,2):
                futures = [pool.submit(trial,servers[p],p,block,specs[p])
                           for p in (POLICIES[i] for i in order[start:start+2])]
                for f in futures:
                    row = f.result()
                    print(mode,block,row["policy"],row["ms"],sum(t["passed"] for t in row["tasks"].values()),
                          [t["agent"] for t in row["tasks"].values()], flush=True)
                    report["rows"].append(row)
                    output.write_text(json.dumps(report, indent=2)+"\n")
                    if not live and not all(t["passed"] for t in row["tasks"].values()):
                        raise RuntimeError("mock failed")
    return report


if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--live",action="store_true",help="Consumes quota: 60 scheduled nodes")
    run(parser.parse_args().live)
