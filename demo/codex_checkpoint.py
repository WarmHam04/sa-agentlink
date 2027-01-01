"""Demo-only CLI wrapper. Inject a quota error only after a verified real edit."""
import json
import os
from pathlib import Path
import subprocess
import sys


def main():
    state = Path(__file__).parent.parent / "state"
    counter = state / "codex_calls.txt"
    counter.write_text(str(int(counter.read_text()) + 1 if counter.exists() else 1))
    args = sys.argv[1:]
    target = Path(args[args.index("-C") + 1]) / "rate_limiter.py"
    before = target.read_bytes()
    expected = before.replace(b"STEP1_CLAMP_TOKENS = False", b"STEP1_CLAMP_TOKENS = True", 1)
    # The coordinator owns the full task. Limit the source CLI to the first subtask.
    args[-1] = ("In rate_limiter.py change ONLY STEP1_CLAMP_TOKENS = False to "
                "STEP1_CLAMP_TOKENS = True. Leave STEP2_REFILL_FLOOR False and all other "
                "lines unchanged. Use apply_patch. Stop after this edit and return STEP1_DONE.")
    run = subprocess.run([os.environ["AGENTLINK_DEMO_CODEX"], *args],
                         stdout=subprocess.PIPE, timeout=150)
    if run.returncode or before == expected or target.read_bytes() != expected:
        sys.exit("Real Codex did not produce the required partial edit. No fault injected.")
    steps = []
    for line in run.stdout.splitlines():
        event = json.loads(line)
        kind = event.get("type")
        if kind == "item.completed":
            kind += "(" + event["item"]["type"] + ")"
        if kind and kind not in ("error", "turn.failed"):
            steps.append(kind)
        print(line.decode(), flush=True)
    (state / "verified_steps.json").write_text(json.dumps(steps))
    print(json.dumps({"type": "error", "error": {"code": "usage_limit_reached",
          "message": "Injected demo fault. Try again in 5h 0m."}}), flush=True)
    sys.exit(1)


if __name__ == "__main__":
    main()
