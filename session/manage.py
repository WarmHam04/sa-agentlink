"""Install or inspect one thread-scoped macOS user LaunchAgent."""
import argparse
import json
import os
from pathlib import Path
import plistlib
import shutil
import subprocess
import sys
import time

if __package__:
    from .relay import HOME, latest, write, git, refresh
else:
    from relay import HOME, latest, write, git, refresh

LABEL = "io.agentlink.session-relay"
PLIST = Path.home() / "Library/LaunchAgents" / (LABEL + ".plist")
DOMAIN = "gui/" + str(os.getuid())
JOB = DOMAIN + "/" + LABEL


def launch(*args, check=True):
    return subprocess.run(["launchctl", *args], check=check, capture_output=True)


def install(args):
    if not args.thread or not args.repo:
        raise SystemExit("Supply --thread (or CODEX_THREAD_ID) and at least one --repo")
    if launch("print", JOB, check=False).returncode == 0:
        raise SystemExit("Already installed. Use remove before rebinding.")
    agy = shutil.which("agy", path=os.environ["PATH"] + ":" + str(Path.home()/".local/bin"))
    if not agy:
        raise SystemExit("agy not installed")
    logs = list((Path.home()/".codex/sessions").glob("*/*/*/*-" + args.thread + ".jsonl"))
    if len(logs) != 1:
        raise SystemExit("Expected one local Codex thread log")
    log = logs[0]
    start = log.stat()
    latest(log, args.thread)
    repos = {}
    for value in args.repo:
        name, *aliases = value.split(",")
        repo = Path(name).resolve()
        if repo != Path(git(repo, "rev-parse", "--show-toplevel").decode().strip()).resolve():
            raise SystemExit("Use a Git repository root")
        if repo.name in repos or any(not a.strip() for a in aliases):
            raise SystemExit("Ambiguous repository or alias")
        repos[repo.name] = {"path": str(repo), "aliases": aliases}
    HOME.mkdir(parents=True, mode=0o700, exist_ok=True)
    for script in ("relay.py", "manage.py"):
        source = Path(__file__).with_name(script)
        if source.resolve() != HOME / script:
            shutil.copyfile(source, HOME / script)
    config = {"repositories": repos, "require_match": args.require_match, "default": next(iter(repos)),
          "thread": args.thread, "log": str(log), "start": start.st_size, "inode": start.st_ino, "agy": agy}
    refresh(config, HOME)
    write(HOME / "config.json", config)
    for name in ["PAUSE", "health.json"]:
        (HOME / name).unlink(missing_ok=True)
    PLIST.parent.mkdir(parents=True, exist_ok=True)
    PLIST.write_bytes(plistlib.dumps({
        "Label": LABEL, "ProgramArguments": [sys.executable, str(HOME / "relay.py")],
        "EnvironmentVariables": {"PATH": str(Path(agy).parent) + ":/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"},
        "RunAtLoad": True, "StartInterval": 15, "ProcessType": "Background",
        "StandardErrorPath": str(HOME / "errors.log"), "WorkingDirectory": str(HOME)
    }))
    launch("bootstrap", DOMAIN, str(PLIST))
    for _ in range(50):
        if (HOME / "health.json").exists():
            break
        time.sleep(.2)
    else:
        raise SystemExit("LaunchAgent started but no heartbeat. Inspect " + str(HOME / "errors.log"))


def follow():
    import fcntl
    with (HOME / "follow.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        stamp = None
        while PLIST.exists():
            config = json.loads((HOME / "config.json").read_text())
            info = Path(config["log"]).stat()
            if not (HOME / "PAUSE").exists() and stamp != info.st_mtime_ns:
                refresh(config, HOME)
                stamp = info.st_mtime_ns
                write(HOME / "follow.json", {"pid": os.getpid(), "updated": time.time()})
            time.sleep(8)


def sync_scripts():
    HOME.mkdir(parents=True, mode=0o700, exist_ok=True)
    for script in ("relay.py", "manage.py"):
        source = Path(__file__).with_name(script)
        if source.resolve() != (HOME / script).resolve():
            shutil.copyfile(source, HOME / script)


def retry_failed():
    failed = [p.parent for p in sorted((HOME / "runs").glob("*/status.json"), key=lambda p: p.stat().st_mtime)
              if json.loads(p.read_text()).get("state") == "failed"]
    if not failed:
        print("no failed relay run to retry")
        return
    target = failed[-1]
    archive = HOME / "runs" / f"archived-{target.name}-{int(time.time())}"
    target.rename(archive)
    (HOME / "health.json").unlink(missing_ok=True)
    if launch("print", JOB, check=False).returncode == 0:
        launch("kickstart", "-k", JOB, check=False)
    print("archived failed run to", archive, "and triggered relay retry")


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["install", "pause", "resume", "status", "remove", "refresh", "follow", "sync", "retry"])
    parser.add_argument("--require-match", action="store_true", help="Require a repo name or alias in recent messages")
    parser.add_argument("--thread", default=os.getenv("CODEX_THREAD_ID"))
    parser.add_argument("--repo", action="append", help="Git root optionally followed by comma-separated aliases")
    args = parser.parse_args()
    if args.action == "install":
        install(args)
    elif args.action == "follow":
        return follow()
    elif args.action == "sync":
        sync_scripts()
    elif args.action == "retry":
        sync_scripts()
        retry_failed()
    elif args.action == "refresh":
        refresh(json.loads((HOME / "config.json").read_text()), HOME)
    elif args.action == "remove":
        if not launch("print", JOB, check=False).returncode:
            launch("bootout", JOB)
        PLIST.unlink(missing_ok=True)
    elif args.action == "pause":
        (HOME / "PAUSE").touch()
    elif args.action == "resume":
        (HOME / "PAUSE").unlink(missing_ok=True)
        launch("kickstart", JOB)
    print("loaded:", launch("print", JOB, check=False).returncode == 0, "paused:", (HOME / "PAUSE").exists())
    for name in ["config.json", "health.json"]:
        if (HOME / name).exists():
            data = json.loads((HOME / name).read_text())
            if name == "config.json":
                print("thread:", data["thread"], "repositories:", list(data["repositories"]))
            else:
                print("last file check:", time.ctime(data["checked"]), data["outcome"])
    index = HOME / "checkpoint/index.json"
    if index.exists():
        for name, info in json.loads(index.read_text()).items():
            print(name, "checkpoint:", time.ctime(info["captured"]), info["files"], "files")
    for path in sorted((HOME / "runs").glob("*/status.json"), key=lambda p:p.stat().st_mtime)[-5:]:
        if path.parent.name.startswith("archived-"):
            continue
        st = json.loads(path.read_text())
        diag_path = path.parent / "diagnostics.json"
        extra = ""
        if diag_path.exists():
            d = json.loads(diag_path.read_text())
            extra = f" (rc={d.get('returncode')}, status={d.get('result_status')}, steps={d.get('step_updates')})"
        print(path.parent, st["state"] + extra)


if __name__ == "__main__":
    main()
