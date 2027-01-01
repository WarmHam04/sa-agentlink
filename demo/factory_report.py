"""Audit the raw records and derive the offline replay and descriptive comparisons."""
import argparse
import json
from statistics import mean, median
from factory_trials import ROOT, POLICIES, SOURCES, ORDER

ARCHIVE = ROOT/"docs/runs"
PAGE = ROOT/"src/main/resources/static/factory/data.js"


def load(name):
    return json.loads((ARCHIVE/(name+".json")).read_text())


def require(value, msg):
    if not value:
        raise ValueError(msg)


def validate(mode):
    data = load("factory-"+mode)
    require(data["mode"]==mode and data["revisions"]=={s[0]:s[1] for s in SOURCES}, "wrong revision")
    rows=data["rows"]
    require([(r["block"],r["policy"]) for r in rows]==
            [(b,POLICIES[p]) for b,order in enumerate(ORDER) for p in order], "missing or reordered runs")
    for r in rows:
        tasks=r["tasks"]
        require(set(tasks)=={"seed","a","b","child"} and max(t["end"] for t in tasks.values())==r["ms"],"time")
        for k,t in tasks.items():
            require(t["agent"] in {"codex-cli","agy-cli"} and type(t["passed"]) is bool
                    and (not t["passed"] or t["state"]=="COMPLETED"),"task")
            require(t["passed"] or mode=="live","simulation failed")
            selection=[ms for ms,node,s in r["decisions"] if node==k and s.startswith("scheduler/select ")]
            require(len(selection)==1 and 0<=selection[0]<=t["end"],"selection")
            if k=="child":
                require(selection[0]>=tasks["seed"]["end"], "dependency")
    return rows


def prediction(rows):
    # Counterfactual predictors score the same observed successful calls, never future data.
    errors=[[],[],[]]
    samples={}
    for r in rows:
        events=[]
        for k,t in r["tasks"].items():
            if t["state"]!="COMPLETED":
                continue
            start=next(ms for ms,node,s in r["decisions"] if node==k and s.startswith("scheduler/select "))
            actual=t["end"]-start
            events.extend([(start,0,t["agent"],actual),(t["end"],1,t["agent"],actual)])
        for _,end,agent,actual in sorted(events):
            history=samples.setdefault(agent,[])
            if end:
                history.append(actual)
                continue
            if not history:
                continue
            est=35000
            for obs in history[-21:]:
                est+=.35*(min(est*3,max(est/3,obs))-est)
            for i,p in enumerate([35000,median(history[-21:]) if len(history)>=3 else 35000,est]):
                errors[i].append(abs(actual-p))
    return dict(warm=len(errors[0]),mae_seconds=[round(mean(x)/1000,3) if x else None for x in errors])


def summarize(rows):
    by_policy={p:[r for r in rows if r["policy"]==p] for p in POLICIES}
    ref=[r["ms"] for r in by_policy["FACTORY"]]
    out={}
    for p,runs in by_policy.items():
        ms=[r["ms"] for r in runs]
        tasks=[t for r in runs for t in r["tasks"].values()]
        out[p]=dict(seconds=[t/1000 for t in ms],mean=round(mean(ms)/1000,3),
                    completed=sum(t["state"]=="COMPLETED" for t in tasks),
                    correct=sum(t["passed"] for t in tasks),agy=sum(t["agent"]=="agy-cli" for t in tasks),
                    factory_wins=sum(f<b for f,b in zip(ref,ms)),
                    factory_saved_pct=round(100*(1-sum(ref)/sum(ms)),2),prediction=prediction(runs))
    return out


def checkpoints():
    data=load("checkpoints")
    require([(r["repo"],r["commit"]) for r in data]==[s[:2] for s in SOURCES],"checkpoint sources")
    rows=[r for repo in data for r in repo["rows"]]
    require(len(rows)==24 and all(r["identical"] for r in rows),"restore")
    total={k:sum(r[k] for r in rows) for k in ("full_bytes","delta_bytes")}
    return dict(**total,saved_pct=round(100*(1-total["delta_bytes"]/total["full_bytes"]),2),
                **{k:round(median(r[k] for r in rows),3) for k in ("full_ms","delta_ms","restore_ms")})


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--write", action="store_true")
    args=parser.parse_args()
    validate("simulation")
    rows=validate("live")
    output={"live":summarize(rows),"checkpoint":checkpoints()}
    js="window.trials="+json.dumps(rows,separators=(",",":")).replace("<","\\u003c")+";\n"
    for key,name in [("modelFirst","factory-models-attempt1"),("modelTrace","factory-models")]:
        if not (ARCHIVE/(name+".json")).exists():
            continue
        models=load(name)
        tasks={t["node"]:t for t in models["tasks"]}
        require(set(tasks)=={"plan","design","test","risk","review"}, "review nodes")
        require(all(t["end_ms"] is not None for t in tasks.values()),"missing review time")
        for name in ("design","test","risk"):
            t=tasks[name]
            require(tasks["plan"]["end_ms"]<=(t["first_working_ms"] or t["end_ms"])<=t["end_ms"]
                    <=(tasks["review"]["first_working_ms"] or tasks["review"]["end_ms"]), "review dependencies")
        js+="window."+key+"="+json.dumps(models,separators=(",",":")).replace("<","\\u003c")+";\n"
    report=json.dumps(output,indent=2)+"\n"
    for path,data in [(PAGE,js),(ARCHIVE/"factory-summary.json",report)]:
        if args.write:
            path.write_text(data)
        require(path.read_text()==data,"out of date "+str(path))
    print(report)


if __name__=="__main__":
    main()
