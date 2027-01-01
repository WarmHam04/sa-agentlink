"use strict";
const $ = id => document.getElementById(id);
const text = (id,value) => $(id).textContent=value;
const names = {codex:"Codex", agy:"Antigravity"};
const colors = {codex:"#376ce4",agy:"#dd7426",pending:"#8295a9"};
const policies=["FACTORY","FULL","LEAST_LOAD","NO_WIP","NO_DYNAMIC"];
const projects={a:"boltons",b:"more-itertools",seed:"Click",child:"Werkzeug"};
const roles=[
 ["plan","任务拆解","以只读方式分析仓库，提出一次可靠性审查的范围和可验证验收条件。",0,3],
 ["design","方案设计","按照上游工单，输出改动方案与受影响的代码位置。",3,10],
 ["test","测试设计","按照上游工单，设计回归用例，写出预期与边界输入。",3,9],
 ["risk","风险排查","按照上游工单，独立评估兼容性与失败恢复风险。",9,13],
 ["review","交叉验收","核对三份报告与上游验收条件，列出冲突、未验证项和最终建议。",13,17]
];
let models=false,capacity=2,live=false,mode=1,selected=1,clock=0,timer,cut=Infinity,jobs,events,total,config,record;
const sec=t=> (t/1000).toFixed(1)+" s";
function stop(){
 clearInterval(timer);timer=null;
 text("play",live?"▶　回放 ×10":clock?"▶　继续模拟":"▶　开始模拟");
}
function advance(value){
 clock=Math.min(total,value);
 if(clock>=total) stop();
 draw();
}
function setup(){
 clock=0;stop();selected=1;
 $("sim").className=live?"":"on";$("live").className=live?"on":"";
 $("modes").hidden=live;$("runs").hidden=!live;$("export").hidden=live;
 [...$("modes").children].forEach((b,i)=>b.className=i===mode?"on":"");
 text("title",live?"开源任务实机复盘":"智能体协作产线");
 text("kicker",live?"02　/　CLI TRACE REPLAY":"01　/　FACTORY SIMULATOR");
 text("tag",live?"RECORDED · SSE":"SIMULATED");
 text("note",live?"来自归档 CLI 记录。节点验收采用单条 Python 语句的 AST 比对，连线表示编排依赖。时间自首条事件起算。":
 "离线模拟 · 在制上限按工作流设置，工时和额度均为示意。子任务使用独立 CLI 调用。导出只生成 JSON，实际运行需在本机配置适配器及可用模型。");
 $("wip").hidden=live;
 models=live&&["FIRST","MODELS"].includes($("policy").value);
 $("round").hidden=models;
 if(models){
   text("title","多模型协作实机复盘");
   text("tag","RECORDED · 1 s");
   text("note","受控小任务 · 只读审查空列表输入。时间来自每秒轮询。完成代表 CLI 交付非空产物，未验证方案正确性或供应商内部模型选择。");
   jobs=roles.map(([id,label])=>{
     const t=($("policy").value==="FIRST"?window.modelFirst:window.modelTrace).tasks.find(x=>x.node===id);
     return {...t,label,start:t.first_working_ms??t.end_ms,end:t.end_ms,agent:t.agent?.split("-")[0],passed:t.state==="COMPLETED"&&t.chars>0};
   });
   total=Math.max(...jobs.map(j=>j.end));
   events=jobs.flatMap(j=>j.agent?[[j.start,j.label+" · "+names[j.agent]+" / "+j.requested],[j.end,j.label+" · "+j.state+" · "+j.chars+" 字符"]]:[[j.end,j.label+" · 上游失败，未派工"]]);
 }else if(live){
   record=window.trials.find(r=>r.policy===$("policy").value&&r.block===$("round").selectedIndex);
   total=record.ms;
   jobs=["seed","a","b","child"].map(id=>{
     const task=record.tasks[id], route=record.decisions.find(e=>e[1]===id&&e[2].startsWith("scheduler/select"));
     return {id,label:projects[id],start:route?.[0]??task.end,end:task.end,agent:task.agent?.split("-")[0],passed:task.passed,info:route?.[2],state:task.state};
   });
   events=record.decisions.map(([t,id,msg])=>[t,projects[id]+" · "+msg]);
   for(const j of jobs) events.push([j.end,j.label+(j.passed?"　AST 通过":"　未通过 · "+j.state)]);
 }else{
   cut=mode===2?5500:Infinity;
   config=roles.map((_,i)=>({agent:mode===1&&[2,4].includes(i)?"agy":"codex",model:""}));
   simulate();
 }
 draw();panel();
}
function simulate(){
 events=[[0,"工单已下发 · 拆解 → 三个专业子任务 → 交叉验收"]];
 let free=Array(capacity).fill(0);
 jobs=roles.map(([id,label,info,s,e],i)=>{
   const slot=free.indexOf(Math.min(...free));
   let start=i===0?0:i===4?Math.max(...free):Math.max(3000,free[slot]);
   let end=start+(e-s)*1000;
   const original=config[i].agent;
   const moved=original==="codex"&&cut<end;
   const agent=moved?"agy":original;
   if(moved&&cut>start){
     events.push([cut+1500,label+" · 接收方核对检查点，确认剩余工单"]);
     end+=1500;
     events.push([cut,label+" · 保存进度，Antigravity 接手，恢复开销 1.5 s"]);
   }
   if(i===0)free.fill(end);else free[slot]=end;
   events.push([start,label+" → "+names[moved&&cut<=start?agent:original]+(moved&&cut<=start?" · 避开限额":"")],
     [end,label+(i===4?" · 汇总交付":" · 提交产物供后续读取")]);
   return {id,label,info,start,end,original,agent,passed:true};
 });
 total=jobs[4].end;
 if(cut<Infinity)events.push([cut,"Codex 额度耗尽 · 暂停新派工，未完成任务切换执行器"]);
}
function workflow(){
 return {contextId:globalThis.crypto.randomUUID?.()||"factory-"+Date.now(),goal:"仓库可靠性审查",nodes:jobs.map((j,i)=>{
   const {agent,model}=config[i];
   const metadata={mode:"plan",sandbox:"read-only",agentId:agent+"-cli",estimateMs:String((roles[i][4]-roles[i][3])*1000)};
   if(mode!==0||cut<Infinity)metadata.fallbackAgents=agent==="codex"?"agy-cli":"codex-cli";
   if(model)metadata["model."+agent]=model;
   return {nodeId:j.id,skill:"coding",instruction:j.info,dependsOn:i===0?[]:i===4?["design","test","risk"]:["plan"],metadata};
 })};
}
function current(j){
 if(live)return clock<j.start?"pending":j.agent;
 return clock<cut?j.original:j.agent;
}
function robot(x,y,color,working){
 return `<g transform="translate(${x} ${y}) scale(.8)">
 <ellipse cy="39" rx="45" ry="10" fill="#203759" opacity=".09"/>
 <path d="M-53 20 0 3 53 20V33L0 50 -53 33Z" fill="#839bb8"/>
 <path d="M-53 20 0 3 53 20 0 38Z" fill="#cedbe8" stroke="#94acc6"/>
 <path d="M-43 29 -13 39" stroke="#e3efff" stroke-width="4" stroke-dasharray="6 4"/>
 <g transform="translate(0 ${working?Math.sin(clock/320)*3:0})" stroke="#243957" stroke-width="2.5">
 <rect x="-20" y="-9" width="40" height="36" rx="11" fill="#f9fcff"/>
 <path d="M-23 2q-11 5 -8 15m54-15q11 5 8 15" stroke-width="11" stroke-linecap="round"/>
 <rect x="-10" y="9" width="20" height="8" rx="4" fill="${color}" stroke="none"/>
 <path d="M0 -35v-17"/><circle cy="-53" r="5" fill="${color}"/>
 <rect x="-39" y="-26" width="78" height="16" rx="6" fill="${color}"/>
 <rect x="-32" y="-40" width="64" height="45" rx="16" fill="white"/>
 <rect x="-24" y="-31" width="48" height="27" rx="11" fill="#132946"/>
 <path d="M-10 -21v7m20-7v7" stroke="#67f8e9" stroke-width="6" stroke-linecap="round"/>
 </g></g>`;
}
function station(j,i,x,y){
 const done=clock>=j.end,busy=!done&&clock>=j.start;
 const agent=current(j),color=colors[agent]||colors.pending;
 const transferring=!live && j.original!==j.agent && j.start<cut && clock>=cut && clock<cut+1500;
 const status=transferring?"交接确认中":done?(j.passed?(models?"✓ 已交付":"✓ 通过"):"× 未通过"):busy?"● 执行中":"待命";
 const ink=done?(j.passed?"#008070":"#b93535"):busy?color:"#788b9f";
 const delay=!live&&j.original!==j.agent&&j.start<cut?1500:0;
 const pct=done?1:busy?(clock-j.start-Math.min(delay,Math.max(0,clock-cut)))/(j.end-j.start-delay):0;
 return `<g class="station" tabindex="0" role="button" aria-label="${j.label}" data-i="${i}" transform="translate(${x} ${y})">
 <rect x="-119" y="-49" width="238" height="106" rx="15" fill="#304f70" opacity=".07"/>
 <rect class="card" x="-119" y="-54" width="238" height="106" rx="15" fill="white" stroke="${selected===i?"#039c90":"#cad7e5"}" stroke-width="${selected===i?2.5:1.3}"/>
 ${robot(-66,-2,color,busy)}
 <g transform="translate(-12 -20)">
 <text font-weight="700" fill="#122d49" font-size="17">${j.label}</text>
 <text y="22" fill="${color}" font-weight="600" font-size="14">${names[agent]||(done?"未派工":"待派工")}</text>
 <text y="43" fill="${ink}" font-size="13">${status}</text>
 <rect y="53" width="110" height="4" rx="2" fill="#e4ecf4"/><rect y="53" width="${110*pct}" height="4" rx="2" fill="${ink}"/></g></g>`;
}
function belt(path,active){
 return `<path d="${path}" fill="none" stroke="#bbccdb" stroke-width="19"/><path d="${path}" fill="none" stroke="#e9f0f6" stroke-width="15"/><path d="${path}" fill="none" stroke="${active?"#12aca3":"#a6bace"}" stroke-width="11" stroke-dasharray="4 9" stroke-dashoffset="${active?-clock/45:0}"></path>`;
}
function draw(){
 const complete=jobs.filter(j=>clock>=j.end).length;
 text("line",models?"代码审查 · 实机":live?record.policy+"　/　第 "+(record.block+1)+" 组":"可靠性审查 · 模拟");
 text("count",complete+" / "+jobs.length+" 已结束");
 text("stamp",sec(clock));text("end",sec(total));$("seek").max=total;$("seek").value=clock;
 const active=i=>clock>=jobs[i].start&&clock<jobs[i].end;
 const portrait=matchMedia("(max-width:600px)").matches;
 let coords,svg="";
 $("map").setAttribute("viewBox",portrait?"0 0 530 490":"0 0 900 440");
 if(portrait){
   if((live&&!models)){
     coords=[[135,90],[135,249],[135,408],[395,90]];
     svg=belt("M245 90H285",active(3));
   } else {
     coords=[[265,61],[135,191],[395,191],[265,314],[265,434]];
     svg=belt("M265 110V126H135V146",active(1))+belt("M265 110V126H395V146",active(2))
          +belt("M265 110V270",active(3))+belt("M135 240V434H153",active(4))
          +belt("M395 240V434H377",active(4))+belt("M265 360V390",active(4));
   }
 }else{
 coords=(live&&!models)?[[195,104],[195,236],[195,368],[699,104]]:[[144,236],[450,104],[450,236],[450,368],[756,236]];

 svg=((live&&!models)?["01　独立任务","02　后继任务"]:["01　工单拆解","02　并行子任务","03　质量验收"]).map((s,i)=>
   `<text x="${((live&&!models)?[195,699]:[144,450,756])[i]}" y="28" font-size="15" fill="#587188" font-weight="600" text-anchor="middle">${s}</text>`).join("");
 if((live&&!models)) svg+=belt("M310 104H590",active(3));
 else [104,236,368].forEach((y,i)=>{
   svg+=belt("M260 236H297V"+y+"H333",active(i+1))+belt("M567 "+y+"H603V236H640",active(4));
 });
 }
 const previousFocus=document.activeElement?.dataset.i;
 $("map").innerHTML=svg+jobs.map((j,i)=>station(j,i,...coords[i])).join("");
 if(previousFocus!=null)$("map").querySelectorAll(".station")[previousFocus]?.focus({preventScroll:true});
 $("log").innerHTML=events.filter(e=>e[0]<=clock).sort((a,b)=>b[0]-a[0]).map(([t,msg])=>`<div><time>${sec(t)}</time>${msg}</div>`).join("")||"<p>等待首条调度记录</p>";
 if(models){
   $("summary").innerHTML="<b>工位产物 · 字符数</b>"+jobs.map(j=>meter(j.label,clock>=j.end?j.chars:"—",clock>=j.end?100*j.chars/Math.max(1,...jobs.map(x=>x.chars)):0,colors[j.agent])).join("");
 }else if(live){
   $("summary").innerHTML="<b>本组总耗时 · AST 通过数</b>"+policies.map(p=>{
     const row=window.trials.find(r=>r.policy===p&&r.block===record.block);
     return meter(p,sec(row.ms)+"　"+Object.values(row.tasks).filter(t=>t.passed).length+"/4",100*row.ms/Math.max(...window.trials.map(r=>r.ms)),record.policy===p?"#009e91":"#a5b8ce");
   }).join("");
 }else{
   if(!$("limit"))$("summary").innerHTML='<b>模拟剩余额度</b><div id="meters"></div><button id="limit">模拟 Codex 额度耗尽</button>';
   $("meters").innerHTML=Object.keys(names).map(a=>{
     const used=jobs.reduce((sum,j)=>sum+Math.max(0,Math.min(clock,j.end,a==="codex"?cut:Infinity)-Math.max(j.start,j.original===a?0:cut)),0);
     const left=a==="codex"&&clock>=cut?0:Math.max(0,100-Math.floor(used/450));
     return meter(names[a],left+"%",left,colors[a]);
   }).join("");
   $("limit").disabled=clock>=cut||clock>=total||!jobs.some(j=>j.original==="codex"&&clock<j.end);
   $("limit").onclick=()=>{cut=clock;simulate();draw();panel()};
   if($("route"))text("route","当前执行器　"+names[current(jobs[selected])]);
 }
}
function meter(label,value,width,color){
 return `<div class="row"><span>${label}</span><span>${value}</span></div><div class="track"><div style="width:${width}%;background:${color}"></div></div>`;
}
function panel(){
 const j=jobs[selected];
 $("side").innerHTML=`<strong>${live?"TRACE":"STATION"}　/　0${selected+1}</strong><h2>${j.label}</h2>`;
 if(models){
   $("side").innerHTML+=`<p>${names[j.agent]||"未派工"} · ${j.state}</p><div class="divider"></div><b>请求的模型 ID</b><p>${j.requested==="default"?"CLI 默认":j.requested}</p>
   <b>观测区间</b><p>${sec(j.start)} — ${sec(j.end)}</p><b>输出长度</b><p>${j.chars} 字符</p><div class="divider"></div><p>任务来自页面导出的五节点工单。全部子任务成功后才启动验收。</p>`;
   return;
 }
 if(live){
   $("side").innerHTML+=`<p>${names[j.agent]||"未派工"} · ${j.state}</p><div class="divider"></div>
    <b>${j.passed?"✓ AST 一致":"未通过 AST 验收"}</b><p>选择执行器　${sec(j.start)}<br>结束时间　　${sec(j.end)}<br>区间耗时　　${sec(j.end-j.start)}</p>
    <div class="divider"></div><b>路由记录</b><p>${j.info||"无选择记录"}</p><p>costMs 是综合评分，inFlight 是分配前该执行器的在途任务数。</p>`;
   return;
 }
 const cfg=config[selected];
 $("side").innerHTML+=`<p>${j.info}</p>
 <label for="engine">首选框架</label><select id="engine"><option value="codex">Codex CLI</option><option value="agy">Antigravity CLI</option></select>
 <label for="model">子任务模型 ID</label><input id="model" maxlength="96" list="options" placeholder="留空使用 CLI 默认值" pattern="[A-Za-z0-9][A-Za-z0-9._/\\-]{0,95}">
 <datalist id="options">${(cfg.agent==="agy"?["gemini-helium-medium","gemini-4-carbon-medium"]:["gpt-5.4","gpt-5.4-mini"]).map(x=>'<option value="'+x+'">').join("")}</datalist>
 <p>候选 ID 仅供示例，请核对账号权限。调整配置会重置时间轴。</p>
 <div class="divider"></div><b id="route">当前执行器　${names[current(j)]}</b><p>依赖　${workflow().nodes[selected].dependsOn.join("、")||"无"}<br>预估用时　${roles[selected][4]-roles[selected][3]} s</p>
 <button id="next">下一个工位　→</button>`;
 $("engine").value=cfg.agent;$("model").value=cfg.model;
 $("engine").onchange=e=>{
   stop();clock=0;cfg.agent=e.target.value;cfg.model="";
   if(mode===0&&config.some(x=>x.agent!==config[0].agent)){mode=1;[...$("modes").children].forEach((b,i)=>b.className=i===mode?"on":"")}
   simulate();draw();panel();
 };
 $("model").oninput=e=>{
   stop();clock=0;draw();
   cfg.model=e.target.validity.valid?e.target.value:"";
   e.target.reportValidity();
 };
 $("next").onclick=()=>{selected=(selected+1)%jobs.length;draw();panel()};
}
function select(e){
 const target=e.target.closest(".station");
 if(!target)return;
 selected=+target.dataset.i;draw();panel();
 if(e.type==="keydown")$("map").querySelectorAll(".station")[selected].focus();
}
$("map").onclick=select;
$("map").onkeydown=e=>{if(e.key==="Enter"||e.key===" "){e.preventDefault();select(e)}};
$("wip").onchange=e=>{capacity=Number(e.target.value);$("reset").click()};
$("play").onclick=()=>{
 if(timer)return stop();
 if(clock===total)clock=0;
 text("play","Ⅱ　暂停");
 timer=setInterval(()=>advance(clock+(live?1000:100)),100);
};
$("seek").oninput=e=>{stop();advance(+e.target.value)};
$("step").onclick=()=>{stop();advance(Math.min(total,...events.map(e=>e[0]).filter(t=>t>clock)))};
$("reset").onclick=()=>{stop();clock=0;if(!live){cut=mode===2?5500:Infinity;simulate()}draw();panel()};
$("policy").innerHTML=policies.map(p=>"<option>"+p+"</option>").join("");
if(window.modelFirst)$("policy").add(new Option("多模型 · 首次","FIRST"));
if(window.modelTrace)$("policy").add(new Option("多模型 · 复测","MODELS"));
$("policy").onchange=$("round").onchange=setup;
$("sim").onclick=()=>{live=false;setup()};
$("live").onclick=()=>{live=true;setup()};
[...$("modes").children].forEach((b,i)=>b.onclick=()=>{mode=i;setup()});
$("export").onclick=()=>{
 if(!$("model").reportValidity())return;
 const a=document.createElement("a");
 a.href=URL.createObjectURL(new Blob([JSON.stringify(workflow(),null,2)],{type:"application/json"}));
 a.download="workflow.json";a.click();setTimeout(()=>URL.revokeObjectURL(a.href),1000);
};
setup();
matchMedia("(max-width:600px)").addEventListener("change",draw);
