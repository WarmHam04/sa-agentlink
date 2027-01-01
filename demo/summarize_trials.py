"""Recompute descriptive statistics without network calls or model credentials."""
import argparse
import json
import random
from pathlib import Path
from statistics import mean

from dag_trials import fit, POLICIES, BLOCKS
from paired import AGENTS


def gain(full, reference):
    return round(100 * (1 - sum(full) / sum(reference)), 2)


def paired_summary(rows):
    calibration = fit(rows)
    keyed = {(r["index"], r["agent"]): r for r in rows}
    if len(keyed) != len(rows) or set(keyed) != {(i, a) for i in range(12) for a in AGENTS}:
        raise ValueError("Unpaired CLI data")
    test = [[keyed[i, a] for a in AGENTS] for i in range(4, 12)]
    if any(r["state"] != "COMPLETED" or r["split"] != "test" for pair in test for r in pair):
        raise ValueError("Incomplete holdout")
    estimates = {a: int(calibration["calibratedMs." + a]) for a in AGENTS}
    codex, agy = [[r["ms"] for r in group] for group in zip(*test)]
    rng = random.Random(42)
    effects = []
    for _ in range(5000):
        sample = rng.choices(range(len(test)), k=len(test))
        effects.append(gain([agy[i] for i in sample], [codex[i] for i in sample]))
    effects.sort()
    return dict(calibration_ms=estimates, mean_ms={a: mean(r["ms"] for r in group)
                for a, group in zip(AGENTS, zip(*test))},
                passed={a: sum(r["passed"] for r in group) for a, group in zip(AGENTS, zip(*test))},
                mae_ms={a: mean(abs(r["ms"] - estimates[a]) for r in group)
                        for a, group in zip(AGENTS, zip(*test))},
                agy_vs_codex_pct=gain(agy, codex), paired_bootstrap_pct=[effects[125], effects[4874]])


def compare(rows, replay=False):
    key = "seed" if replay else "block"
    n = 100 if replay else len(BLOCKS)
    if len(rows) != n * len(POLICIES):
        raise ValueError("Incomplete policy matrix")
    groups = {}
    for policy in POLICIES:
        group = sorted([r for r in rows if r["policy"] == policy], key=lambda r: r[key])
        if [r[key] for r in group] != list(range(n)):
            raise ValueError("Missing or duplicate policy runs")
        groups[policy] = group
    full = [r["ms"] for r in groups["FULL"]]
    report = {}
    for policy, group in groups.items():
        times = [r["ms"] for r in group]
        result = dict(mean_ms=mean(times), full_gain_pct=gain(full, times),
                      full_wins=sum(a < b for a, b in zip(full, times)))
        if replay:
            result["passed"] = sum(r["passed"] for r in group)
            result["same_route_as_full"] = sum(a["route"] == b["route"] for a, b in zip(groups["FULL"], group))
        else:
            for r in group:
                if sorted(t["index"] for t in r["tasks"].values()) != list(BLOCKS[r["block"]]):
                    raise ValueError("Incorrect fixtures")
            result["block_ms"] = times
            result["passed"] = sum(t["passed"] for r in group for t in r["tasks"].values())
            result["completed"] = sum(t["state"] == "COMPLETED" for r in group for t in r["tasks"].values())
            result["agents"] = [[r["tasks"][node]["agent"] for node in ("a", "b", "seed", "child")] for r in group]
        report[policy] = result
    return report


def generate(folder, replay):
    return dict(pairs=paired_summary(json.loads((folder / "paired.json").read_text())),
                live=compare(json.loads((folder / "dags.json").read_text())),
                replay=compare(json.loads(replay.read_text()), True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--folder", type=Path, default=Path("docs/runs"))
    parser.add_argument("--replay", type=Path, default=Path("target/replay.json"))
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    result = generate(args.folder, args.replay)
    print(json.dumps(result, indent=2))
    if args.check and result != json.loads((args.folder / "summary.json").read_text()):
        raise SystemExit("Archived results disagree with recomputation")
