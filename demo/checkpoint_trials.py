"""Compare a full source copy vs. incremental snapshots on disposable local Git clones."""
import json
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

from factory_trials import SOURCES, ROOT, source
sys.path.insert(0, str(ROOT))
from session.relay import refresh, restore_manifest, snapshot


def timed(call):
    start = time.monotonic_ns()
    info = call()
    return info, round((time.monotonic_ns()-start)/1e6, 3)


def trial(repo, rev, module, cases):
    source(repo,rev,module)
    src = ROOT/"target/upstream"/repo.split("/")[1]
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp).resolve()
        work = root/"repo"
        subprocess.run(["git","clone","--quiet","--no-checkout",str(src),str(work)],check=True)
        subprocess.run(["git","-C",str(work),"checkout","-q",rev],check=True)
        config = {"repositories":{"repo":{"path":str(work)}}}
        def delta():
            return refresh(config, root)["repo"]
        initial = delta()
        rows = []
        for n in range(6):
            with (work/module).open("a") as f:
                f.write("\n# trial %d\n"%n)
            fullpath = root/"full"
            def full():
                return snapshot(work,fullpath)
            if n%2:
                d, dt = timed(delta)
                f, ft = timed(full)
            else:
                f, ft = timed(full)
                d, dt = timed(delta)
            recovered = root/"recovered"
            _, rt = timed(lambda: restore_manifest(root/"checkpoint",d,recovered))
            def files(path):
                return {p.relative_to(path):p.read_bytes() for p in path.rglob("*") if p.is_file()}
            if files(recovered)!=files(fullpath) or d["updated"] != [module]:
                raise RuntimeError(f"restore mismatch for {repo}")
            rows.append(dict(full_ms=ft, delta_ms=dt, restore_ms=rt, full_bytes=f["written_bytes"],
                             delta_bytes=d["written_bytes"], identical=True))
            shutil.rmtree(fullpath)
            shutil.rmtree(recovered)
        return dict(repo=repo, commit=rev, files=initial["files"], rows=rows)


if __name__=="__main__":
    reports = [trial(*s) for s in SOURCES]
    (ROOT/"target/checkpoints.json").write_text(json.dumps(reports,indent=2)+"\n")
    print([(r["repo"],r["files"],r["rows"][0]) for r in reports])
