"use strict";
const $ = id => document.getElementById(id);
const text = (id, value) => { const el = $(id); if (el) el.textContent = value; };
const names = { codex: "Codex", agy: "Antigravity" };
const colors = { codex: "#3b82f6", agy: "#f97316", pending: "#64748b" };
const accents = { codex: "#60a5fa", agy: "#fb923c", pending: "#94a3b8" };
const defaultModels = {
  codex: ["gpt-5.4", "gpt-5.4", "gpt-5.4-mini", "gpt-5.4", "gpt-5.4-mini"],
  agy: ["Carbon-Med", "Neon-Med", "Carbon-Med", "Helium-Med", "Carbon-Med"]
};
const subAgentSpecs = [
  [{ role: "目录探针", model: "repo-scout" }, { role: "契约提取", model: "ast-index" }],
  [{ role: "调用链分析", model: "call-graph" }, { role: "补丁草拟", model: "patch-sub" }],
  [{ role: "边界构造", model: "fuzz-gen" }, { role: "断言核对", model: "assert-sub" }],
  [{ role: "并发扫描", model: "race-audit" }, { role: "回滚推演", model: "guard-sub" }],
  [{ role: "冲突比对", model: "diff-judge" }, { role: "终审汇总", model: "gate-sub" }]
];
const poolRoster = [
  { id: "C-01", vendor: "codex", model: "gpt-5.4", title: "主架构师", homeX: 82, homeY: 84, lead: true },
  { id: "C-02", vendor: "codex", model: "gpt-5.4", title: "核心研发", homeX: 172, homeY: 84, lead: false },
  { id: "C-03", vendor: "codex", model: "gpt-5.4-mini", title: "快速巡检", homeX: 262, homeY: 84, lead: false },
  { id: "A-01", vendor: "agy", model: "Carbon-Med", title: "接力主核", homeX: 368, homeY: 84, lead: true },
  { id: "A-02", vendor: "agy", model: "Neon-Med", title: "系统攻坚", homeX: 458, homeY: 84, lead: false },
  { id: "A-03", vendor: "agy", model: "Helium-Med", title: "独立验收", homeX: 548, homeY: 84, lead: false }
];
const cycleScenarios = [
  { name: "Cycle #01 · 常规异构协同 → 5h 配额中断接管", mode: 2, cut: 5500, cooldownCodex: false, goal: "工单 #101：存储层并发锁与空列表审查" },
  { name: "Cycle #02 · Codex 充电冷却中 → Antigravity 全池直连绕行", mode: 1, cut: 0, cooldownCodex: true, goal: "工单 #102：SSE 断线游标续接与幂等校验" },
  { name: "Cycle #03 · 冷却恢复重上线 → 双核满血负载均衡", mode: 1, cut: Infinity, cooldownCodex: false, goal: "工单 #103：PostgreSQL 租约防脑裂回归" }
];
const policies = ["FACTORY", "FULL", "LEAST_LOAD", "NO_WIP", "NO_DYNAMIC"];
const projects = { a: "boltons", b: "more-itertools", seed: "Click", child: "Werkzeug" };
const roles = [
  ["plan", "任务拆解", "以只读方式分析仓库，提出一次可靠性审查的范围和可验证验收条件。", 0, 3],
  ["design", "方案设计", "按照上游工单，输出改动方案与受影响的代码位置。", 3, 10],
  ["test", "测试设计", "按照上游工单，设计回归用例，写出预期与边界输入。", 3, 9],
  ["risk", "风险排查", "按照上游工单，独立评估兼容性与失败恢复风险。", 9, 13],
  ["review", "交叉验收", "核对三份报告与上游验收条件，列出冲突、未验证项和最终建议。", 13, 17]
];

let models = false, capacity = 2, live = false, mode = 1, selected = 1, clock = 0, timer = null;
let cut = Infinity, jobs = [], events = [], total = 17000, config = [], record = null;
let autoLoop = false, cycleIndex = 0, animTick = 0, rafId = null, subCrewEnabled = true;

const sec = t => (t / 1000).toFixed(1) + " s";
const clamp = (v, lo, hi) => Math.max(lo, Math.min(hi, v));
const lerp = (a, b, t) => a + (b - a) * clamp(t, 0, 1);

function stop() {
  clearInterval(timer);
  timer = null;
  text("play", live ? "▶　回放 ×10" : clock ? "▶　继续模拟" : "▶　开始模拟");
}

function ensureAmbientLoop() {
  if (rafId) return;
  const loop = () => {
    animTick = performance.now();
    draw();
    rafId = requestAnimationFrame(loop);
  };
  rafId = requestAnimationFrame(loop);
}

function advance(value) {
  if (value >= total && autoLoop && !live) {
    cycleIndex = (cycleIndex + 1) % cycleScenarios.length;
    applyCycleScenario();
    clock = 0;
    draw();
    panel();
    return;
  }
  clock = Math.min(total, value);
  if (clock >= total) stop();
  draw();
}

function applyCycleScenario() {
  const sc = cycleScenarios[cycleIndex];
  mode = sc.mode;
  [...$("modes").children].forEach((b, i) => (b.className = i === mode ? "on" : ""));
  config = roles.map((_, i) => ({
    agent: sc.cooldownCodex ? "agy" : (i % 2 === 1 ? "codex" : i === 0 ? "codex" : "agy"),
    model: ""
  }));
  if (cycleIndex === 0) {
    config = roles.map((_, i) => ({ agent: [2, 4].includes(i) ? "agy" : "codex", model: "" }));
  }
  cut = sc.cut;
  simulate(sc.goal);
  text("cycle-badge", `CYCLE #0${cycleIndex + 1}`);
}

function setup() {
  clock = 0;
  stop();
  selected = 1;
  $("sim").className = live ? "" : "on";
  $("live").className = live ? "on" : "";
  $("modes").hidden = live;
  $("runs").hidden = !live;
  $("export").hidden = live;
  $("loop").hidden = live;
  [...$("modes").children].forEach((b, i) => (b.className = i === mode ? "on" : ""));
  text("title", live ? "开源任务实机复盘" : "异构多核智能体自循环产线");
  text("kicker", live ? "02　/　CLI TRACE REPLAY" : "01　/　AGENT-OS FACTORY KERNEL");
  text("tag", live ? "RECORDED · SSE" : autoLoop ? "AUTO-CYCLE · KERNEL" : "SIMULATED");
  text(
    "note",
    live
      ? "来自归档真实 CLI 记录。节点验收采用单条 Python 语句的 AST 比对，连线表示编排依赖，小人移动还原实际选核与派发时刻。"
      : "智能体算力池 + 自循环多核调度模拟 · 顶部为待命小人池与 5h 配额充电冷却舱，工位内由特定主模型 Agent 领衔并派生子 Agent 迷你小人协同。导出生成标准 DAG JSON。"
  );
  $("wip").hidden = live;
  models = live && ["FIRST", "MODELS"].includes($("policy").value);
  $("round").hidden = models;

  if (models) {
    text("title", "多模型协作实机复盘");
    text("tag", "RECORDED · 1 s");
    text("note", "受控小任务 · 只读审查空列表输入。每个工位由独立指定的具体模型主导，全部上游子任务完成后解锁交叉验收。");
    jobs = roles.map(([id, label], idx) => {
      const t = ($("policy").value === "FIRST" ? window.modelFirst : window.modelTrace).tasks.find(x => x.node === id);
      const ag = t.agent?.split("-")[0];
      return {
        ...t,
        id,
        label,
        start: t.first_working_ms ?? t.end_ms,
        end: t.end_ms,
        original: ag,
        agent: ag,
        modelLabel: t.requested === "default" ? defaultModels[ag || "codex"][idx] : t.requested,
        passed: t.state === "COMPLETED" && t.chars > 0
      };
    });
    total = Math.max(...jobs.map(j => j.end));
    events = jobs.flatMap(j =>
      j.agent
        ? [
            [j.start, `${j.label} · ${names[j.agent]} (${j.modelLabel}) 领衔进驻工位`],
            [j.end, `${j.label} · ${j.state} · 产出 ${j.chars} 字符`]
          ]
        : [[j.end, `${j.label} · 上游失败阻断，未从算力池派工`]]
    );
  } else if (live) {
    record = window.trials.find(r => r.policy === $("policy").value && r.block === $("round").selectedIndex);
    total = record.ms;
    jobs = ["seed", "a", "b", "child"].map((id, idx) => {
      const task = record.tasks[id];
      const route = record.decisions.find(e => e[1] === id && e[2].startsWith("scheduler/select"));
      const mig = record.decisions.find(e => e[1] === id && e[2].startsWith("scheduler/migrate"));
      const ag = task.agent?.split("-")[0];
      const firstSelect = route ? (route[2].includes("codex") ? "codex" : "agy") : ag;
      return {
        id,
        label: projects[id],
        start: route?.[0] ?? task.end,
        end: task.end,
        original: mig ? firstSelect : ag,
        agent: ag,
        migratedAt: mig ? mig[0] : Infinity,
        modelLabel: defaultModels[ag || "codex"][idx],
        passed: task.passed,
        info: route?.[2],
        state: task.state
      };
    });
    events = record.decisions.map(([t, id, msg]) => [t, `${projects[id]} · ${msg}`]);
    for (const j of jobs) events.push([j.end, j.label + (j.passed ? "　✓ AST 验收通过" : "　× 未通过 · " + j.state)]);
  } else {
    if (autoLoop) {
      applyCycleScenario();
    } else {
      text("cycle-badge", "CYCLE #01");
      cut = mode === 2 ? 5500 : Infinity;
      config = roles.map((_, i) => ({ agent: mode === 1 && [2, 4].includes(i) ? "agy" : "codex", model: "" }));
      simulate();
    }
  }
  draw();
  panel();
  ensureAmbientLoop();
}

function simulate(customGoal) {
  const banner = customGoal || "工单已入就绪队列 · 算力池派发主模型 Agent 与子 Agent 班组";
  events = [[0, banner]];
  let free = Array(capacity).fill(0);
  jobs = roles.map(([id, label, info, s, e], i) => {
    const slot = free.indexOf(Math.min(...free));
    let start = i === 0 ? 0 : i === 4 ? Math.max(...free) : Math.max(3000, free[slot]);
    let end = start + (e - s) * 1000;
    const original = config[i].agent;
    const moved = original === "codex" && cut < end;
    const agent = moved ? "agy" : original;
    const activeModel = config[i].model || defaultModels[agent][i];
    if (moved && cut > start) {
      events.push([cut + 1500, `${label} · Antigravity (${defaultModels.agy[i]}) 挂载逻辑 PCB 芯片，续接剩余进度`]);
      end += 1500;
      events.push([cut, `${label} · Codex 触发 5h 限额陷阱！落盘 PCB 快照并退回充电冷却舱，恢复开销 1.5 s`]);
    }
    if (i === 0) free.fill(end);
    else free[slot] = end;
    events.push(
      [
        start,
        `${label} → ${names[moved && cut <= start ? agent : original]} [${activeModel}]` +
          (moved && cut <= start ? " · 冷却期直连绕行" : " · 从算力池出列")
      ],
      [end, label + (i === 4 ? " · 终审通过，工单闭环归档" : " · 产出 Artifact 胶囊送入下游传送带")]
    );
    return { id, label, info, start, end, original, agent, modelLabel: activeModel, passed: true };
  });
  total = jobs[4].end;
  if (cut < Infinity && cut > 0) {
    events.push([cut, "⚡ KERNEL TRAP: Codex 5h 配额耗尽 · 锁定冷却舱充电，算力池热备 Antigravity 出动接管"]);
  } else if (cut === 0) {
    events.push([0, "🔋 Codex 处于冷却充电周期 · 内核调度器将就绪队列 100% 路由至 Antigravity 算力池"]);
  }
}

function workflow() {
  return {
    contextId: globalThis.crypto?.randomUUID?.() || "factory-" + Date.now(),
    goal: "仓库可靠性审查",
    nodes: jobs.map((j, i) => {
      const { agent, model } = config[i];
      const metadata = {
        mode: "plan",
        sandbox: "read-only",
        agentId: agent + "-cli",
        estimateMs: String((roles[i][4] - roles[i][3]) * 1000)
      };
      if (mode !== 0 || cut < Infinity) metadata.fallbackAgents = agent === "codex" ? "agy-cli" : "codex-cli";
      if (model) metadata["model." + agent] = model;
      return {
        nodeId: j.id,
        skill: "coding",
        instruction: j.info,
        dependsOn: i === 0 ? [] : i === 4 ? ["design", "test", "risk"] : ["plan"],
        metadata
      };
    })
  };
}

function current(j) {
  if (live) {
    if (clock < j.start) return "pending";
    if (j.migratedAt && clock < j.migratedAt) return j.original;
    return j.agent;
  }
  return clock < cut ? j.original : j.agent;
}

function stationCoords(portrait) {
  if (portrait) {
    return live && !models
      ? [[145, 230], [145, 360], [145, 490], [390, 230]]
      : [[265, 195], [138, 315], [392, 315], [265, 430], [265, 540]];
  }
  return live && !models
    ? [[230, 255], [230, 390], [230, 520], [785, 255]]
    : [[165, 385], [520, 240], [520, 385], [520, 530], [875, 385]];
}

/* Articulated walking / working humanoid Agent character */
function renderDude({ x, y, color, accent, badge, tag, walking, working, cooling, scale = 1, facing = 1, crown = false, phaseOffset = 0 }) {
  const t = animTick / 120 + phaseOffset;
  const stride = walking ? Math.sin(t * 1.9) * 7 : working ? Math.sin(t * 1.2) * 1.5 : 0;
  const armSwing = walking ? -stride * 0.9 : working ? Math.sin(t * 2.6) * 5 : Math.sin(t * 0.5) * 1.5;
  const bob = walking ? Math.abs(Math.cos(t * 1.9)) * -3.2 : working ? Math.sin(t * 1.8) * -2 : Math.sin(t * 0.6) * -1.2;
  const eyeColor = cooling ? "#fbbf24" : working ? "#5efce8" : "#bae6fd";
  const badgeWidth = Math.max(46, (badge || "").length * 6.4 + 14);

  return `<g transform="translate(${x.toFixed(1)} ${y.toFixed(1)}) scale(${scale})">
    <ellipse cy="23" rx="14" ry="4.5" fill="#020817" opacity=".45"/>
    ${working ? `<ellipse cy="23" rx="${17 + Math.sin(t) * 3}" ry="6" fill="none" stroke="${accent}" stroke-width="1.4" opacity=".65"/>` : ""}
    <g transform="translate(0 ${bob.toFixed(1)}) scale(${facing} 1)">
      <!-- Legs -->
      <line x1="-5" y1="9" x2="${(-5 + stride).toFixed(1)}" y2="21" stroke="#cbd5e1" stroke-width="3.6" stroke-linecap="round"/>
      <line x1="5" y1="9" x2="${(5 - stride).toFixed(1)}" y2="21" stroke="#94a3b8" stroke-width="3.6" stroke-linecap="round"/>
      <!-- Backpack / Core unit -->
      <rect x="-12" y="-7" width="5" height="13" rx="2.5" fill="${accent}" opacity=".9"/>
      <!-- Torso -->
      <rect x="-9" y="-9" width="18" height="19" rx="6" fill="${color}" stroke="#e2e8f0" stroke-width="1.4"/>
      <rect x="-5" y="-4" width="10" height="6" rx="2" fill="#0f172a" opacity=".75"/>
      <circle cx="0" cy="-1" r="1.8" fill="${eyeColor}"/>
      <!-- Arms -->
      <line x1="-9" y1="-5" x2="${(-14 - armSwing * 0.6).toFixed(1)}" y2="${(4 + armSwing * 0.5).toFixed(1)}" stroke="#e2e8f0" stroke-width="3.2" stroke-linecap="round"/>
      <line x1="9" y1="-5" x2="${(14 + armSwing * 0.8).toFixed(1)}" y2="${(3 - armSwing * 0.6).toFixed(1)}" stroke="#e2e8f0" stroke-width="3.2" stroke-linecap="round"/>
      <!-- Helmet & Visor -->
      <line x1="0" y1="-25" x2="0" y2="-31" stroke="${accent}" stroke-width="2"/>
      <circle cx="0" cy="-32.5" r="2.6" fill="${eyeColor}"/>
      <rect x="-11" y="-26" width="22" height="17" rx="7" fill="#f8fafc" stroke="${color}" stroke-width="1.8"/>
      <rect x="-8" y="-22" width="16" height="9" rx="3.5" fill="#091526"/>
      <circle cx="-3.5" cy="-17.5" r="1.7" fill="${eyeColor}"/>
      <circle cx="3.5" cy="-17.5" r="1.7" fill="${eyeColor}"/>
      ${crown ? `<path d="M-6 -27 L-3 -32 L0 -28 L3 -32 L6 -27 Z" fill="#facc15" stroke="#ca8a04" stroke-width=".8"/>` : ""}
    </g>
    ${badge ? `<g transform="translate(0 ${(bob - 42).toFixed(1)})">
      <rect x="${(-badgeWidth / 2).toFixed(1)}" y="-9" width="${badgeWidth.toFixed(1)}" height="14" rx="5" fill="#081222" opacity=".92" stroke="${accent}" stroke-width="1.1"/>
      <text y="1.5" text-anchor="middle" fill="#f1f5f9" font-size="9.2" font-family="ui-monospace,monospace" font-weight="700">${badge}</text>
    </g>` : ""}
    ${tag ? `<text y="33" text-anchor="middle" fill="#94a3b8" font-size="9.5" font-family="ui-monospace,monospace" font-weight="600">${tag}</text>` : ""}
  </g>`;
}

/* Mini Sub-Agent workers orbiting/shuttling around the Lead Agent's left/bottom sub-benches (never covering card text) */
function renderSubAgents(cx, cy, vendor, jobIdx) {
  if (!subCrewEnabled) return "";
  const specs = subAgentSpecs[jobIdx % subAgentSpecs.length];
  const color = vendor === "agy" ? "#10b981" : "#38bdf8";
  const accent = vendor === "agy" ? "#6ee7b7" : "#7dd3fc";
  const t = animTick / 650 + jobIdx;
  const routes = [
    { ax: cx - 88, ay: cy + 20, bx: cx - 134, by: cy + 36 },
    { ax: cx - 54, ay: cy + 32, bx: cx - 12, by: cy + 54 }
  ];

  return specs.map((sp, k) => {
    const r = routes[k % routes.length];
    const progress = (Math.sin(t * 1.4 + k * 2.1) + 1) / 2;
    const sx = lerp(r.ax, r.bx, progress);
    const sy = lerp(r.ay, r.by, progress);
    const vel = Math.cos(t * 1.4 + k * 2.1) * (r.bx - r.ax);
    const facing = vel >= 0 ? 1 : -1;
    return `
      <line x1="${r.ax}" y1="${r.ay + 10}" x2="${r.bx}" y2="${r.by + 10}" stroke="${accent}" stroke-width="1.2" stroke-dasharray="3 3" opacity=".5"/>
      <circle cx="${r.bx}" cy="${r.by + 10}" r="3.2" fill="${color}" opacity=".8"/>
      ${renderDude({
        x: sx,
        y: sy,
        color,
        accent,
        badge: sp.role,
        tag: "",
        walking: true,
        working: false,
        scale: 0.54,
        facing,
        phaseOffset: k * 3.1
      })}
    `;
  }).join("");
}

function renderTopPoolAndPods(codexCooling, activeCounts) {
  const pulse = 0.65 + 0.35 * Math.sin(animTick / 260);
  const chargePct = codexCooling
    ? clamp(Math.round(((clock - cut) / Math.max(1000, total - cut)) * 100), 8, 98)
    : 100;

  return `
    <!-- Agent Pool Zone -->
    <rect x="24" y="14" width="604" height="118" rx="14" fill="#0f213c" stroke="#244571" stroke-width="1.5"/>
    <rect x="36" y="24" width="176" height="20" rx="6" fill="#152f54"/>
    <text x="46" y="38" fill="#67e8f9" font-size="11" font-family="ui-monospace,monospace" font-weight="700">AGENT POOL · 待命算力池</text>
    <text x="224" y="38" fill="#93adc8" font-size="11">空闲小人在此待命，按关键路径与亲和度出列派工（Codex 在途 ${activeCounts.codex} · Agy 在途 ${activeCounts.agy}）</text>
    <!-- Pool Dispatch Gate -->
    <path d="M295 132 L335 132" stroke="#2de2d5" stroke-width="3.5" stroke-linecap="round"/>
    <text x="315" y="145" text-anchor="middle" fill="#45f0da" font-size="9.5" font-family="ui-monospace,monospace">▼ DISPATCH GATE</text>

    <!-- Cooldown & Recharge Bay -->
    <rect x="646" y="14" width="370" height="118" rx="14" fill="${codexCooling ? "#261619" : "#0f213c"}" stroke="${codexCooling ? "#f97316" : "#244571"}" stroke-width="${codexCooling ? 2 : 1.5}"/>
    <rect x="658" y="24" width="214" height="20" rx="6" fill="${codexCooling ? "#451e14" : "#152f54"}"/>
    <text x="668" y="38" fill="${codexCooling ? "#fdba74" : "#93c5fd"}" font-size="11" font-family="ui-monospace,monospace" font-weight="700">
      ${codexCooling ? "⚡ 5h QUOTA COOLDOWN · 冷却充电舱" : "🔋 QUOTA MONITOR · 配额充电舱"}
    </text>
    <text x="882" y="38" fill="#94a3b8" font-size="11">${codexCooling ? `恢复进度 ${chargePct}%` : "双核配额正常"}</text>

    <!-- Two Recharge Pods -->
    ${[0, 1].map(idx => {
      const px = 716 + idx * 116;
      return `<g transform="translate(${px} 84)">
        <rect x="-36" y="-28" width="72" height="58" rx="12" fill="#091322" stroke="${codexCooling ? "#fb923c" : "#2b4c77"}" stroke-width="1.6" stroke-dasharray="${codexCooling ? "4 2" : "none"}"/>
        <ellipse cy="20" rx="24" ry="5" fill="${codexCooling ? "#f97316" : "#1e3a5f"}" opacity="${codexCooling ? pulse : 0.35}"/>
        <rect x="-26" y="24" width="52" height="4" rx="2" fill="#1e293b"/>
        <rect x="-26" y="24" width="${52 * (chargePct / 100)}" height="4" rx="2" fill="${codexCooling ? "#fb923c" : "#2dd4bf"}"/>
      </g>`;
    }).join("")}
    <g transform="translate(946 84)">
      <rect x="-50" y="-26" width="100" height="54" rx="10" fill="#091426" stroke="#23436c"/>
      <text y="-7" text-anchor="middle" fill="#67e8f9" font-size="10" font-family="ui-monospace,monospace" font-weight="700">LOGICAL PCB</text>
      <text y="9" text-anchor="middle" fill="${codexCooling ? "#fde047" : "#94a3b8"}" font-size="10.5" font-weight="700">${codexCooling ? "已移交 git diff" : "增量快照就绪"}</text>
      <text y="22" text-anchor="middle" fill="#64748b" font-size="8.8" font-family="ui-monospace,monospace">SHA-256 CAS</text>
    </g>
  `;
}

function renderConveyor(path, isFlowing, isDone) {
  const dashOffset = isFlowing ? -(animTick / 22) : 0;
  const railStroke = isFlowing ? "#2de2d5" : isDone ? "#0d9488" : "#294366";
  return `
    <path d="${path}" fill="none" stroke="#091322" stroke-width="16" stroke-linecap="round" stroke-linejoin="round"/>
    <path d="${path}" fill="none" stroke="#182d4d" stroke-width="12" stroke-linecap="round" stroke-linejoin="round"/>
    <path d="${path}" fill="none" stroke="${railStroke}" stroke-width="4" stroke-dasharray="6 10" stroke-dashoffset="${dashOffset.toFixed(1)}" stroke-linecap="round"/>
  `;
}

function renderArtifactCapsule(x1, y1, x2, y2, activeFlag) {
  if (!activeFlag) return "";
  const p = ((animTick / 900) % 1);
  const x = lerp(x1, x2, p);
  const y = lerp(y1, y2, p);
  return `<g transform="translate(${x.toFixed(1)} ${y.toFixed(1)})">
    <rect x="-13" y="-7" width="26" height="14" rx="5" fill="#062c30" stroke="#2de2d5" stroke-width="1.5"/>
    <text y="3" text-anchor="middle" fill="#5efce8" font-size="8.5" font-family="ui-monospace,monospace" font-weight="700">ART</text>
  </g>`;
}

function renderStationCard(j, i, x, y) {
  const done = clock >= j.end;
  const busy = !done && clock >= j.start;
  const agent = current(j);
  const color = colors[agent] || colors.pending;
  const accent = accents[agent] || accents.pending;
  const migPoint = live ? (j.migratedAt || Infinity) : cut;
  const transferring = j.original !== j.agent && j.start < migPoint && clock >= migPoint && clock < migPoint + 1500;
  const status = transferring
    ? "⚡ 交接逻辑 PCB 中"
    : done
      ? (j.passed ? (models ? "✓ 产物已交付" : "✓ AST 验证通过") : "× 验收未通过")
      : busy
        ? "● 主从协同执行中"
        : "○ 等待上游屏障";
  const statusColor = transferring ? "#fde047" : done ? (j.passed ? "#34d399" : "#f87171") : busy ? accent : "#64748b";
  const delay = !live && j.original !== j.agent && j.start < cut ? 1500 : 0;
  const pct = done
    ? 1
    : busy
      ? clamp((clock - j.start - Math.min(delay, Math.max(0, clock - cut))) / Math.max(1, j.end - j.start - delay), 0, 1)
      : 0;
  const modelText = (!live && config[i]?.model) ? config[i].model : (j.modelLabel || defaultModels[agent === "agy" ? "agy" : "codex"][i]);
  const isSelected = selected === i;

  return `<g class="station" tabindex="0" role="button" aria-label="${j.label}" data-i="${i}" transform="translate(${x} ${y})">
    <!-- Glow & Station Chassis -->
    ${busy ? `<rect x="-126" y="-56" width="252" height="112" rx="18" fill="${color}" opacity=".14"/>` : ""}
    <rect class="st-frame" x="-120" y="-50" width="240" height="100" rx="15" fill="#10223d"
          stroke="${isSelected ? "#2de2d5" : transferring ? "#facc15" : busy ? accent : "#254066"}"
          stroke-width="${isSelected ? 2.6 : busy ? 2 : 1.4}"/>
    <!-- Workstation Desk Pedestal (left side where moving dude stands) -->
    <ellipse cx="-68" cy="22" rx="32" ry="9" fill="#091426" stroke="${busy ? accent : "#243b5c"}" stroke-width="1.3"/>
    <rect x="-54" y="-6" width="22" height="15" rx="3" fill="#081222" stroke="${busy ? "#2de2d5" : "#334e73"}"/>
    <path d="M-50 -1 h14 M-50 3 h9" stroke="${busy ? "#5efce8" : "#475569"}" stroke-width="1.6" stroke-linecap="round"/>

    <!-- Station Metadata & Progress -->
    <g transform="translate(-22 -24)">
      <text font-weight="800" fill="#f1f5f9" font-size="15.5">${j.label}</text>
      <rect x="86" y="-12" width="46" height="15" rx="4" fill="#091528" stroke="#284770"/>
      <text x="109" y="-1" text-anchor="middle" fill="#7dd3fc" font-size="9.2" font-family="ui-monospace,monospace">S-0${i + 1}</text>
      <text y="19" fill="${accent}" font-weight="700" font-size="11.5">${names[agent] || (done ? "未派工" : "待调度")} · <tspan fill="#cbd5e1" font-family="ui-monospace,monospace" font-size="10.8">${modelText}</tspan></text>
      <text y="38" fill="${statusColor}" font-size="11.8" font-weight="600">${status}</text>
      <rect y="48" width="128" height="5.5" rx="3" fill="#091426"/>
      <rect y="48" width="${(128 * pct).toFixed(1)}" height="5.5" rx="3" fill="${statusColor}"/>
    </g>

    <!-- Glowing Logical PCB Chip during Handoff -->
    ${transferring ? `<g transform="translate(-68 -36)">
      <rect x="-38" y="-11" width="76" height="20" rx="6" fill="#422006" stroke="#facc15" stroke-width="1.6"/>
      <text y="3" text-anchor="middle" fill="#fef08a" font-size="9.5" font-family="ui-monospace,monospace" font-weight="800">⚡ PCB 移交中</text>
    </g>` : ""}
  </g>`;
}

/* Compute dynamic positions of all Agent Pool workers & active Station workers */
function renderAllMovingAgents(coords, portrait, codexCooling) {
  if (portrait) {
    // Compact mode on narrow mobile screens: render active dudes directly at stations
    return jobs.map((j, i) => {
      const agent = current(j);
      if (!agent || agent === "pending") return "";
      const [sx, sy] = coords[i];
      const done = clock >= j.end, busy = !done && clock >= j.start;
      const modelText = (!live && config[i]?.model) ? config[i].model : (j.modelLabel || defaultModels[agent][i]);
      return renderDude({
        x: sx - 68, y: sy - 2, color: colors[agent], accent: accents[agent],
        badge: modelText, walking: false, working: busy, scale: 0.9, crown: true, phaseOffset: i
      });
    }).join("");
  }

  const usedPoolIds = new Set();
  const renderedActors = [];
  const walkWindow = live ? 1600 : 850;
  let retreatingPodIdx = 0;

  // Map each job to concrete pool character(s)
  jobs.forEach((j, i) => {
    const [sx, sy] = coords[i];
    const deskX = sx - 68, deskY = sy - 2;
    const migPoint = live ? (j.migratedAt || Infinity) : cut;
    const hasMidHandoff = j.original && j.agent && j.original !== j.agent && j.start < migPoint && migPoint < j.end;
    const done = clock >= j.end;
    const preStart = clock >= j.start - walkWindow && clock < j.start;
    const busy = clock >= j.start && !done;

    if (!preStart && !busy && !done) return;

    const activeVendor = current(j) === "pending" ? (j.original || j.agent) : current(j);
    if (!activeVendor || activeVendor === "pending") return;

    // Pick a distinct roster worker matching vendor
    const candidates = poolRoster.filter(p => p.vendor === activeVendor);
    const chosen = candidates.find(p => !usedPoolIds.has(p.id)) || candidates[i % candidates.length];
    if (busy || preStart) usedPoolIds.add(chosen.id);

    const modelText = (!live && config[i]?.model) ? config[i].model : (j.modelLabel || chosen.model);

    // Check if worker can walk from an already-completed parent station (Context Affinity visual!)
    let originX = chosen.homeX, originY = chosen.homeY + 34;
    if (i > 0 && jobs[0] && clock >= jobs[0].end && jobs[0].agent === activeVendor && i < 4) {
      originX = coords[0][0] - 40;
      originY = coords[0][1];
    }

    if (preStart) {
      const p = (clock - (j.start - walkWindow)) / walkWindow;
      const wx = lerp(originX, deskX, p);
      const wy = lerp(originY, deskY, p);
      renderedActors.push(renderDude({
        x: wx, y: wy, color: colors[activeVendor], accent: accents[activeVendor],
        badge: modelText, tag: chosen.id, walking: true, working: false,
        facing: deskX >= originX ? 1 : -1, crown: true, phaseOffset: i * 1.7
      }));
    } else if (hasMidHandoff && clock >= migPoint && clock < migPoint + 1500) {
      // Mid-task handoff animation! Retreating Codex walks UP to its dedicated Recharge Pod; distinct Antigravity sprints DOWN!
      const p = (clock - migPoint) / 1500;
      const podSlot = retreatingPodIdx % 2;
      retreatingPodIdx++;
      const codexWorker = poolRoster.filter(r => r.vendor === "codex")[podSlot];
      usedPoolIds.add(codexWorker.id);
      const podX = 716 + podSlot * 116, podY = 84;
      const cx = lerp(deskX, podX, p), cy = lerp(deskY, podY, p);
      renderedActors.push(renderDude({
        x: cx, y: cy, color: colors.codex, accent: accents.codex,
        badge: "5h 限额撤离", tag: codexWorker.id, walking: true, cooling: true,
        facing: podX >= deskX ? 1 : -1, crown: false, phaseOffset: podSlot * 1.5
      }));

      const ax = lerp(chosen.homeX, deskX, p), ay = lerp(chosen.homeY + 30, deskY, p);
      renderedActors.push(renderDude({
        x: ax, y: ay, color: colors.agy, accent: accents.agy,
        badge: modelText, tag: chosen.id, walking: true, working: false,
        facing: deskX >= chosen.homeX ? 1 : -1, crown: true, phaseOffset: 2.2 + podSlot
      }));
    } else if (busy) {
      renderedActors.push(renderDude({
        x: deskX, y: deskY, color: colors[activeVendor], accent: accents[activeVendor],
        badge: modelText, tag: chosen.id, walking: false, working: true,
        facing: 1, crown: true, phaseOffset: i * 1.3
      }));
      renderedActors.push(renderSubAgents(sx, sy, activeVendor, i));
    } else if (done) {
      // Completed station: show verified holographic badge or resting specialist on rapid completion
      if (clock - j.end < 900) {
        const p = (clock - j.end) / 900;
        const rx = lerp(deskX, chosen.homeX, p), ry = lerp(deskY, chosen.homeY + 20, p);
        renderedActors.push(renderDude({
          x: rx, y: ry, color: colors[activeVendor], accent: accents[activeVendor],
          badge: "✓ 归队", tag: chosen.id, walking: true, working: false,
          facing: chosen.homeX >= deskX ? 1 : -1, scale: 0.88, phaseOffset: i
        }));
      }
    }
  });

  // Render remaining idle / cooling workers inside the Top Agent Pool & Recharge Pods!
  let cooledSlot = 0;
  poolRoster.forEach((p, idx) => {
    if (usedPoolIds.has(p.id)) return;
    if (p.vendor === "codex" && codexCooling && cooledSlot < 2) {
      const podX = 716 + cooledSlot * 116;
      cooledSlot++;
      renderedActors.push(renderDude({
        x: podX, y: 82, color: "#64748b", accent: "#fb923c",
        badge: "充电冷却中", tag: p.id, walking: false, working: false, cooling: true,
        scale: 0.84, phaseOffset: idx
      }));
      return;
    }
    const idleWander = Math.sin(animTick / 950 + idx * 1.8) * 9;
    renderedActors.push(renderDude({
      x: p.homeX + idleWander,
      y: p.homeY,
      color: colors[p.vendor],
      accent: accents[p.vendor],
      badge: p.model,
      tag: `${p.id}·${p.title}`,
      walking: Math.abs(Math.cos(animTick / 950 + idx * 1.8)) > 0.55,
      working: false,
      facing: Math.cos(animTick / 950 + idx * 1.8) >= 0 ? 1 : -1,
      scale: 0.84,
      crown: p.lead,
      phaseOffset: idx * 1.4
    }));
  });

  return renderedActors.join("");
}

function draw() {
  if (!jobs || !jobs.length) return;
  const complete = jobs.filter(j => clock >= j.end).length;
  const activeJobs = jobs.filter(j => clock >= j.start && clock < j.end);
  const activeCounts = {
    codex: activeJobs.filter(j => current(j) === "codex").length,
    agy: activeJobs.filter(j => current(j) === "agy").length
  };
  const liveMigrated = live && jobs.some(j => j.migratedAt && clock >= j.migratedAt);
  const codexCooling = (!live && clock >= cut) || liveMigrated;

  text("line", models ? "多模型代码审查 · 实机复盘" : live ? `${record.policy}　/　第 ${record.block + 1} 组实机轨迹` : autoLoop ? cycleScenarios[cycleIndex].name : "异构多核产线 · 算力池动态派工");
  text("count", `${complete} / ${jobs.length} 已交付`);
  text("stamp", sec(clock));
  text("end", sec(total));
  $("seek").max = total;
  $("seek").value = clock;

  const kState = $("kernel-state");
  if (kState) {
    kState.textContent = codexCooling ? "⚡ CODEX COOLDOWN · AGY ACTIVE" : activeJobs.length ? `● RUNNING (${activeJobs.length} IN-FLIGHT)` : "● SCHEDULER READY";
    kState.className = "k-chip " + (codexCooling ? "warn-dot" : "live-dot");
  }

  const isBusy = idx => jobs[idx] && clock >= jobs[idx].start && clock < jobs[idx].end;
  const isDone = idx => jobs[idx] && clock >= jobs[idx].end;
  const portrait = matchMedia("(max-width:600px)").matches;
  const coords = stationCoords(portrait);
  $("map").setAttribute("viewBox", portrait ? "0 0 530 610" : "0 0 1040 590");

  let svg = "";
  if (!portrait) {
    svg += renderTopPoolAndPods(codexCooling, activeCounts);
    const headers = live && !models
      ? [[230, "01　并发就绪工位 (Open-Source AST)"], [785, "02　依赖后继工位 (Affinity Check)"]]
      : [[165, "01　工单拆解工位"], [520, "02　多模型并行子任务工位 (含子 Agent 班组)"], [875, "03　汇总交叉验收"]];
    svg += headers.map(([hx, htext]) =>
      `<text x="${hx}" y="170" font-size="13" fill="#7dd3fc" font-weight="700" text-anchor="middle" letter-spacing=".6">${htext}</text>`
    ).join("");

    if (live && !models) {
      svg += renderConveyor("M350 255 H665", isBusy(3), isDone(3));
      svg += renderArtifactCapsule(350, 255, 665, 255, isDone(0) && isBusy(3));
    } else {
      [240, 385, 530].forEach((ry, idx) => {
        svg += renderConveyor(`M285 385 H340 V${ry} H400`, isBusy(idx + 1), isDone(idx + 1));
        svg += renderConveyor(`M640 ${ry} H698 V385 H755`, isBusy(4), isDone(4));
        svg += renderArtifactCapsule(285, 385, 400, ry, isDone(0) && isBusy(idx + 1));
        svg += renderArtifactCapsule(640, ry, 755, 385, isDone(idx + 1) && isBusy(4));
      });
    }
  } else {
    if (live && !models) {
      svg += renderConveyor("M265 230 H290", isBusy(3), isDone(3));
    } else {
      svg += renderConveyor("M265 245 V265 H138 V275", isBusy(1), isDone(1))
           + renderConveyor("M265 245 V265 H392 V275", isBusy(2), isDone(2))
           + renderConveyor("M265 245 V380", isBusy(3), isDone(3))
           + renderConveyor("M265 480 V500", isBusy(4), isDone(4));
    }
  }

  const previousFocus = document.activeElement?.dataset?.i;
  svg += jobs.map((j, i) => renderStationCard(j, i, ...coords[i])).join("");
  svg += renderAllMovingAgents(coords, portrait, codexCooling);
  $("map").innerHTML = svg;
  if (previousFocus != null) $("map").querySelectorAll(".station")[previousFocus]?.focus({ preventScroll: true });

  $("log").innerHTML =
    events
      .filter(e => e[0] <= clock)
      .sort((a, b) => b[0] - a[0])
      .map(([t, msg]) => `<div><time>${sec(t)}</time><span>${msg}</span></div>`)
      .join("") || "<p>等待内核派发首条工单...</p>";

  if (models) {
    $("summary").innerHTML =
      "<b>工位产物 · 字符数</b>" +
      jobs.map(j => meter(j.label, clock >= j.end ? j.chars : "—", clock >= j.end ? (100 * j.chars) / Math.max(1, ...jobs.map(x => x.chars)) : 0, colors[j.agent])).join("");
  } else if (live) {
    $("summary").innerHTML =
      "<b>本组各策略实测总耗时 · AST 通过数</b>" +
      policies.map(p => {
        const row = window.trials.find(r => r.policy === p && r.block === record.block);
        return meter(
          p,
          `${sec(row.ms)}　${Object.values(row.tasks).filter(t => t.passed).length}/4`,
          (100 * row.ms) / Math.max(...window.trials.map(r => r.ms)),
          record.policy === p ? "#059e91" : "#94a3b8"
        );
      }).join("");
  } else {
    if (!$("limit")) {
      $("summary").innerHTML =
        '<b>算力池配额监控 & 硬件中断注入</b><div id="meters"></div><button id="limit">⚡ 注入 Codex 5h 额度耗尽中断</button>';
    }
    $("meters").innerHTML = Object.keys(names).map(a => {
      const used = jobs.reduce(
        (sum, j) => sum + Math.max(0, Math.min(clock, j.end, a === "codex" ? cut : Infinity) - Math.max(j.start, j.original === a ? 0 : cut)),
        0
      );
      const left = a === "codex" && clock >= cut ? 0 : Math.max(0, 100 - Math.floor(used / 450));
      return meter(`${names[a]} (${a === "codex" ? "3 核池" : "3 核热备池"})`, left === 0 ? "0% · 冷却充电中" : left + "%", left, colors[a]);
    }).join("");
    $("limit").disabled = clock >= cut || clock >= total || !jobs.some(j => j.original === "codex" && clock < j.end);
    $("limit").onclick = () => {
      cut = clock;
      simulate();
      draw();
      panel();
    };
    if ($("route")) text("route", "当前执行器　" + names[current(jobs[selected])]);
  }
}

function meter(label, value, width, color) {
  return `<div class="row"><span>${label}</span><span>${value}</span></div><div class="track"><div style="width:${width}%;background:${color}"></div></div>`;
}

function panel() {
  const j = jobs[selected];
  if (!j) return;
  $("side").innerHTML = `<strong>${live ? "TRACE" : "WORKSTATION"}　/　0${selected + 1}</strong><h2>${j.label}</h2>`;
  if (models) {
    $("side").innerHTML += `<p>${names[j.agent] || "未派工"} · ${j.state}</p><div class="divider"></div>
      <b>主模型 ID</b><p>${j.requested === "default" ? "CLI 默认" : j.requested}</p>
      <b>观测区间</b><p>${sec(j.start)} — ${sec(j.end)}</p>
      <b>输出长度</b><p>${j.chars} 字符</p>
      <div class="divider"></div><p>任务来自页面导出的五节点 DAG 工单，全部上游节点交付后自动解锁终审工位。</p>`;
    return;
  }
  if (live) {
    $("side").innerHTML += `<p>${names[j.agent] || "未派工"} · ${j.state}</p><div class="divider"></div>
      <b>${j.passed ? "✓ AST 语法树一致" : "× 未通过 AST 验收"}</b>
      <p>派工时刻　${sec(j.start)}<br>完成时刻　${sec(j.end)}<br>净执行时长　${sec(j.end - j.start)}</p>
      <div class="divider"></div><b>内核选核记录</b><p>${j.info || "无选择记录"}</p>
      <p>costMs 为综合延迟/亲和评分，inFlight 为派发前该运行时在途并发数。</p>`;
    return;
  }
  const cfg = config[selected];
  const activeAgent = current(j);
  const leadModel = cfg.model || defaultModels[cfg.agent][selected];
  const subs = subAgentSpecs[selected % subAgentSpecs.length];

  $("side").innerHTML += `<p>${j.info}</p>
    <label for="engine">主导执行器框架 (Lead Runtime)</label>
    <select id="engine"><option value="codex">Codex CLI (OpenAI 算力池)</option><option value="agy">Antigravity CLI (Google 算力池)</option></select>
    <label for="model">主导大模型 ID (Lead Model)</label>
    <input id="model" maxlength="96" list="options" placeholder="默认：${defaultModels[cfg.agent][selected]}" pattern="[A-Za-z0-9][A-Za-z0-9._/\\-]{0,95}">
    <datalist id="options">${(cfg.agent === "agy"
      ? ["gemini-helium-medium", "gemini-4-carbon-medium", "gemini-4-neon-medium"]
      : ["gpt-5.4", "gpt-5.4-mini"]
    ).map(x => '<option value="' + x + '">').join("")}</datalist>
    <div class="crew-box">
      <div class="crew-row"><b>下属子 Agent 小人班组</b><label style="margin:0;display:inline-flex;align-items:center;gap:5px;cursor:pointer"><input type="checkbox" id="sub-toggle" style="width:auto;padding:0" ${subCrewEnabled ? "checked" : ""}>显示穿梭</label></div>
      <div class="crew-row"><span>👑 主导 Agent</span><span class="crew-tag ${cfg.agent === "agy" ? "agy" : ""}">${names[cfg.agent]} · ${leadModel}</span></div>
      ${subs.map(s => `<div class="crew-row"><span>🤖 子 Agent (${s.role})</span><span class="crew-tag ${cfg.agent === "agy" ? "agy" : ""}">${s.model}</span></div>`).join("")}
    </div>
    <div class="divider"></div>
    <b id="route">当前执行器　${names[activeAgent]}</b>
    <p>上游依赖　${workflow().nodes[selected].dependsOn.join("、") || "无（入度 0 根工位）"}<br>预计工时　${roles[selected][4] - roles[selected][3]} s</p>
    <button id="next">切换下一个工位　→</button>`;

  $("engine").value = cfg.agent;
  $("model").value = cfg.model;
  $("sub-toggle").onchange = e => {
    subCrewEnabled = e.target.checked;
    draw();
  };
  $("engine").onchange = e => {
    stop();
    clock = 0;
    cfg.agent = e.target.value;
    cfg.model = "";
    if (mode === 0 && config.some(x => x.agent !== config[0].agent)) {
      mode = 1;
      [...$("modes").children].forEach((b, i) => (b.className = i === mode ? "on" : ""));
    }
    simulate();
    draw();
    panel();
  };
  $("model").oninput = e => {
    stop();
    clock = 0;
    cfg.model = e.target.validity.valid ? e.target.value : "";
    if (jobs[selected]) jobs[selected].modelLabel = cfg.model || defaultModels[cfg.agent][selected];
    draw();
    e.target.reportValidity();
  };
  $("next").onclick = () => {
    selected = (selected + 1) % jobs.length;
    draw();
    panel();
  };
}

function select(e) {
  const target = e.target.closest(".station");
  if (!target) return;
  selected = +target.dataset.i;
  draw();
  panel();
  if (e.type === "keydown") $("map").querySelectorAll(".station")[selected]?.focus();
}

$("map").onclick = select;
$("map").onkeydown = e => {
  if (e.key === "Enter" || e.key === " ") {
    e.preventDefault();
    select(e);
  }
};
$("wip").onchange = e => {
  capacity = Number(e.target.value);
  $("reset").click();
};
$("loop").onclick = () => {
  autoLoop = !autoLoop;
  $("loop").className = "loop-btn" + (autoLoop ? " active" : "");
  text("loop", autoLoop ? "♻　自循环系统：运行中" : "♻　自循环系统：关");
  cycleIndex = 0;
  setup();
  if (autoLoop && !timer) $("play").click();
};
$("play").onclick = () => {
  if (timer) return stop();
  if (clock >= total) clock = 0;
  text("play", "Ⅱ　暂停");
  timer = setInterval(() => advance(clock + (live ? 1000 : 100)), 100);
};
$("seek").oninput = e => {
  stop();
  advance(+e.target.value);
};
$("step").onclick = () => {
  stop();
  advance(Math.min(total, ...events.map(e => e[0]).filter(t => t > clock)));
};
$("reset").onclick = () => {
  stop();
  clock = 0;
  if (!live) {
    if (autoLoop) applyCycleScenario();
    else {
      cut = mode === 2 ? 5500 : Infinity;
      simulate();
    }
  }
  draw();
  panel();
};

$("policy").innerHTML = policies.map(p => "<option>" + p + "</option>").join("");
if (window.modelFirst) $("policy").add(new Option("多模型 · 首次", "FIRST"));
if (window.modelTrace) $("policy").add(new Option("多模型 · 复测", "MODELS"));
$("policy").onchange = $("round").onchange = setup;
$("sim").onclick = () => {
  live = false;
  setup();
};
$("live").onclick = () => {
  autoLoop = false;
  $("loop").className = "loop-btn";
  text("loop", "♻　自循环系统：关");
  live = true;
  setup();
};
[...$("modes").children].forEach((b, i) => (b.onclick = () => {
  autoLoop = false;
  $("loop").className = "loop-btn";
  text("loop", "♻　自循环系统：关");
  mode = i;
  setup();
}));
$("export").onclick = () => {
  if ($("model") && !$("model").reportValidity()) return;
  const a = document.createElement("a");
  a.href = URL.createObjectURL(new Blob([JSON.stringify(workflow(), null, 2)], { type: "application/json" }));
  a.download = "workflow.json";
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 1000);
};

setup();
const shot = new URLSearchParams(location.search).get("shot");
if (shot === "work") {
  mode = 1;
  setup();
  advance(5200);
} else if (shot === "handoff") {
  autoLoop = true;
  $("loop").className = "loop-btn active";
  text("loop", "♻　自循环系统：运行中");
  cycleIndex = 1;
  setup();
  advance(6200);
}
matchMedia("(max-width:600px)").addEventListener("change", draw);
