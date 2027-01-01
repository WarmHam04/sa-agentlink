"""Headless, no model credentials. Browser export -> packaged coordinator -> test CLI processes."""
import argparse
import html
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time

from quota_guard import ROOT, managed_coordinator, request

PAGE = ROOT/"src/main/resources/static/factory"


def standalone():
    page = (PAGE/"index.html").read_text()
    page = page.replace('<link rel="stylesheet" href="style.css">', '<style>'+(PAGE/"style.css").read_text()+'</style>')
    for script in ["data.js", "app.js"]:
        page = page.replace(f'<script src="{script}"></script>', '<script>'+(PAGE/script).read_text()+'</script>')
    return page


CHECK = """
<script>
function check(ok){ if(!ok)throw Error('unexpected UI state'); }
$('modes').children[0].click();
for(const [cap,seconds] of [[1,24],[2,17],[3,14]]){
 $('wip').value=String(cap); $('wip').dispatchEvent(new Event('change'));
 check(total===seconds*1000);
}
$('wip').value="2"; $('wip').dispatchEvent(new Event('change'));
check(workflow().nodes.every(n=>n.metadata.agentId==='codex-cli'));
$('modes').children[2].click();
advance(6000);
check(current(jobs[1])==='agy' && current(jobs[0])==='codex');
$('reset').click();
$('step').click();
check(clock===3000);
$('limit').click();
check(current(jobs[1])==='agy');
if(window.trials.length){
 $('live').click();
 for(let p of policies)for(let r=0;r<3;r++){
   $('policy').value=p; $('round').selectedIndex=r; setup(); advance(total);
   check(jobs.length===4 && jobs.every(j=>clock>=j.end));
 }
 if(window.modelFirst){
   $('policy').value="FIRST"; setup(); advance(total);
   check(jobs.length===5 && !jobs[4].agent && !jobs[4].passed);
 }
 if(window.modelTrace){
   $('policy').value="MODELS"; setup(); advance(total);
   check(jobs.length===5 && jobs.every(j=>clock>=j.end));
 }
}
$('sim').click(); $('modes').children[1].click();
for(let model of ['code-1','audit-2','risk-3']){
 $('model').value=model; $('model').dispatchEvent(new Event('input'));
 $('next').click();
}
const out=document.createElement('pre');
out.id='payload';
out.textContent=JSON.stringify(workflow());
document.body.replaceChildren(out);
</script>
"""


def run(live=False, first=False):
    chrome = (shutil.which("google-chrome") or shutil.which("chromium")
              or "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome")
    with tempfile.TemporaryDirectory() as tmp:
        folder = Path(tmp)
        page = folder/"test.html"
        test = CHECK
        if live:
            test = CHECK.replace("for(let model of ['code-1','audit-2','risk-3']){", """
$('engine').value='agy'; $('engine').dispatchEvent(new Event('change'));
for(let model of ['gemini-helium-medium','gemini-4-carbon-medium','']){
""")
            if first:
                test=test.replace("gemini-helium-medium","gemini-4-neon-medium")
        page.write_text(standalone().replace("</html>", test+"</html>"))
        result = subprocess.run([chrome, "--headless","--no-first-run","--disable-background-networking",
             "--user-data-dir="+str(folder/"profile"),"--dump-dom",page.as_uri()],
             capture_output=True, text=True, check=True, timeout=45)
        match = re.search('<pre id="payload">(.*?)</pre>', result.stdout)
        if not match:
            raise RuntimeError("UI smoke failed: "+result.stderr[-300:])
        body = json.loads(html.unescape(match.group(1)))
        work = folder/"workspace"
        work.mkdir()
        if live:
            return run_live(work, body, first)
        for name in ["codex","agy"]:
            exe = folder/name
            exe.write_text('''#!/usr/bin/env python3
import sys,json
model=sys.argv[sys.argv.index("--model")+1] if "--model" in sys.argv else "default"
if sys.argv[0].endswith("agy"):
 print(json.dumps({"event":"result","result":{"status":"SUCCESS","response":model}}))
else:
 print(json.dumps({"type":"item.completed","item":{"type":"agent_message","text":model}}))
''')
            exe.chmod(0o700)
        with managed_coordinator(work,"PT5H",slots=2,bin_dir=folder,policy="FACTORY") as base:
            url = base+"/api/v1/workflows"
            request(url,body)
            for _ in range(100):
                tasks = request(url+"/"+body["contextId"])["tasks"]
                if all(t["state"]=="COMPLETED" for t in tasks):
                    break
                time.sleep(.1)
            results = {t["nodeId"]:(t["agentId"],(t.get("artifact") or {}).get("content","").strip()) for t in tasks}
            if results != {"plan":("codex-cli","default"),"design":("codex-cli","code-1"),
                           "test":("agy-cli","audit-2"),"risk":("codex-cli","risk-3"),"review":("agy-cli","default")}:
                raise RuntimeError(results)
            print(results)


def run_live(work, body, first):
    """A tiny synthetic code review. Record the requested IDs, never raw responses."""
    (work/"cache.py").write_text("def latest(entries):\n    return entries[-1]\n")
    for node in body["nodes"]:
        node["instruction"] += " 只读检查 cache.py 中的 latest，关注空列表。最多回复 80 字。"
    with managed_coordinator(work,"PT5H",slots=2,policy="FACTORY",timeout="PT3M") as base:
        url=base+"/api/v1/workflows"
        started=time.monotonic()
        request(url, body)
        starts,ends={},{}
        while time.monotonic()-started<800:
            tasks=request(url+"/"+body["contextId"])["tasks"]
            for t in tasks:
                elapsed=round((time.monotonic()-started)*1000)
                if t["state"]=="WORKING":
                    starts.setdefault(t["nodeId"],elapsed)
                if t["state"] in {"COMPLETED","FAILED","CANCELED","REJECTED"}:
                    ends.setdefault(t["nodeId"],elapsed)
            if all(t["state"] in {"COMPLETED","FAILED","CANCELED","REJECTED"} for t in tasks):
                break
            time.sleep(1)
        specs={n["nodeId"]:n["metadata"] for n in body["nodes"]}
        rows=[]
        for task in tasks:
            if task.get("error"): print(task["nodeId"],task["error"][:300],flush=True)
            meta=specs[task["nodeId"]]
            content=(task.get("artifact") or {}).get("content","")
            rows.append(dict(node=task["nodeId"],agent=task["agentId"],preferred=meta["agentId"],
                             requested=meta.get("model.agy","default"),state=task["state"],
                             first_working_ms=starts.get(task["nodeId"]),end_ms=ends.get(task["nodeId"]),
                             chars=len(content.strip()),mentions_empty=any(s in content.lower()
                                   for s in ["空", "empty", "indexerror"])))
        report=dict(seconds=round(time.monotonic()-started,2),tasks=rows)
        print(report)
        filename="factory-models-attempt1.json" if first else "factory-models.json"
        (ROOT/"target"/filename).write_text(json.dumps(report,indent=2)+"\n")
        if not all(t["state"]=="COMPLETED" and t["chars"] and t["preferred"]==t["agent"] for t in rows):
            raise RuntimeError("incomplete or rerouted")


if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--live",action="store_true",help="Consumes CLI quota for 5 nodes")
    parser.add_argument("--first",action="store_true",help="With --live, request the first archived model pair")
    args=parser.parse_args()
    run(args.live, args.first)
