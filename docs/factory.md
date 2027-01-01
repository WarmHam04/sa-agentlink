# 协作工厂与调度实验

[交互页面](../src/main/resources/static/factory/index.html)可下载仓库后直接打开。也可在项目根目录启动本地静态服务。

```sh
python3 -m http.server 8765 --bind 127.0.0.1 --directory src/main/resources/static/factory
```

浏览器访问 http://127.0.0.1:8765/ 。页面无外部依赖，默认不调用模型。实机复盘读取归档的选择、派发与终态时间，可切换策略、组别、拖动时间轴、查看工位选择记录。复盘给出的“通过”来自语法树比对。模拟的工时和剩余额度仅用于交互演示。

## 一张工单如何流转

1. 在“同构分工”中点击各个工位，给方案、测试、风险分析分别设置模型。每个子任务对应一次独立 CLI 调用，工单和上游产物通过 DAG 传递。没有复用供应商内部的子会话。
2. 切换“异构协作”，更换首选框架。调节在制任务上限，观察排队和最终验收的变化。借鉴 [Kanban 的在制品控制](https://kanbanguides.org/the-kanban-guide/2025.5/)，只有空出工位才拉取下一个就绪任务。工作流并发上限是硬约束，运行时繁忙程度是软成本。
3. 选择“限额接管”或手动触发额度耗尽。模拟器用 1.5 秒表现交接核对，再派发未完成的任务。车间左侧提供 **Agent 池子（待命小人）** 与 **5h 限额冷却充电舱**：主导模型 Agent（如 `gpt-5.4`、`Carbon-Med`、`Neon-Med`、`Helium-Med`）领衔工位并指挥子 Agent 小人穿梭协作；触发 5h 限额陷阱时，受限核心退回冷却舱充电，待命池中的 Antigravity 小人出池接过逻辑 PCB 芯片续跑。开启顶栏 **♻ 自循环系统** 可观察“双核正常协作 → 5h 限额中断与 PCB 接管 → 冷却期自动绕行 → 冷却恢复重回双核”的闭环调度演示。借鉴 [TeamSTEPPS 的交接与确认](https://www.ahrq.gov/teamstepps-program/curriculum/communication/overview/index.html)，把已交付的产物、未完成任务、验收角色分开。真实 Java 运行时可短等或迁移，传递步骤与工作区摘要。桌面会话备用快照由独立 Python 工具维护。模拟中的确认时长与动画轨迹没有用作后端参数，当前没有自动验证接收方是否理解任务。
4. 导出工作流只下载 JSON。模型 ID 必须在账号可用范围内。留空沿用默认模型。模拟的故障、时间和并发设置不写入工作流。服务端另设 slots。显式指定 agentId 优先于成本排序，自动选路实验省略 agentId 和 fallbackAgents。模板使用内存模式下的 CLI ID，JDBC 部署需替换为实际注册 ID。

下列操作会使用本机凭证、消耗额度，并可能把工作区内容提交给模型服务。仅在受信任的机器上使用脱敏的演示目录。CLI 的 plan 参数不构成系统级隔离。

```sh
mvn verify
mkdir -p target/review
echo 'def latest(entries): return entries[-1]' > target/review/cache.py
java -jar target/agentlink-*.jar --server.address=127.0.0.1 \
  --agentlink.runtimes.demo-agents=false --agentlink.runtimes.workspace-root="$PWD/target/review" \
  --agentlink.scheduler.slots=2 --agentlink.scheduler.policy=FACTORY
# 另一个终端，进入下载目录
curl --fail -H 'Content-Type: application/json' --data-binary @workflow.json http://127.0.0.1:8096/api/v1/workflows
```

## 策略与可证伪假设

- FACTORY 针对同一 JVM 内多个工作流共享的执行器，选择与占用在同一锁内完成。相同 process 端点共享计数，远端按 agent ID 统计。执行完成、同步异常或迁移时释放旧占用。等待重试不计入执行器占用，但仍占工作流槽位。尚未跨协调器聚合。
- 以任务声明的 calibratedMs.&lt;agent&gt; 或 estimateMs 为先验。按租户、agent、技能及声明的模型分别保存最近 21 个成功、无接管调用。每次评分从先验按时间顺序重放，观测值截断到当前估计的 1/3 至 3 倍，再按 0.35 权重更新。显式 estimateMs.&lt;agent&gt; 可覆盖。CLI 默认模型发生变化时历史不会自动清空。
- 基础成本沿用[原策略](scheduler.md)的耗时、注册负载、上下文恢复和返工项。总分为基础成本乘以 1 + 0.75 × min(在途数, 4)，按整数毫秒计算。该系数是启发式选择。预计同一执行器的并发干扰较强时分流更有利，干扰弱时绕开快执行器可能反而变慢。
- FULL 是原滚动中位数策略。LEAST_LOAD 只比较注册负载，不使用关键路径排序。NO_WIP 删除在途惩罚，保留动态预测。NO_DYNAMIC 固定先验，保留在途惩罚。默认 slots 为 0，开启后默认仍为 FULL。

## 数据与复现

安装 Java 21、Maven、Python 3.9+、Git。浏览器测试另需 Chrome。脚本将新输出写入 target，避免覆盖归档。两条 --live 命令须在可信机器上显式执行，会调用已登录的 CLI。复现实机条件时 PATH 仅保留 Codex 和 agy 两个兼容 coding 的 CLI，关闭其他自动注册的模型工具。

```sh
mvn verify
python3 -m unittest discover -s demo
python3 -m unittest session.test_relay session.test_delta
python3 -m session.exercise
python3 demo/contention.py
python3 demo/factory_report.py
python3 demo/factory_smoke.py
python3 demo/factory_trials.py
python3 demo/checkpoint_trials.py
python3 demo/factory_trials.py --live
python3 demo/factory_smoke.py --live
# macOS 图形登录环境，临时启动独立的测试 LaunchAgent
python3 -m session.exercise --live --launchd
```

[任务定义与固定提交](../demo/factory_trials.py)取自 [boltons](https://github.com/mahmoud/boltons)、[more-itertools](https://github.com/more-itertools/more-itertools)、[Click](https://github.com/pallets/click) 和 [Werkzeug](https://github.com/pallets/werkzeug)。Git 读取指定版本的文件，在临时目录只放缺失一行的函数片段。三个根节点 a、b、seed 分别对应前三个项目。child 对应 Werkzeug，依赖 seed 仅用于制造就绪时间差。指令含语法提示，忽略无关上游答案。每组四题，三组共十二题。解析返回的单条语句，去除代码围栏后与原始 AST 比较，不执行返回代码。等价改写可能判错。未运行上游项目的测试套件，也没有检验完整 issue 修复或真实跨仓库依赖。

[模拟](runs/factory-simulation.json)通过相同的打包服务和脚本化 CLI 返回已知答案，只验证端到端流程。[实机](runs/factory-live.json)每个策略使用独立常驻进程，跨组保留历史。每组五策略按脚本顺序两两并发，最后一个单跑。每工作流两槽，先验 35 秒，单次调用超时 120 秒。计时从首条 SSE 事件到最后一个节点终态，包含失败和模型等待，排除 JVM 启动。每个任务与策略组合只运行一次。第一组与桌面接管验证部分重叠。账号、网络、机器和时段共享，三组不足以推断总体显著性。

[归档汇总](runs/factory-summary.json)由 factory_report.py 校验。替换归档时先审查 target 下的脱敏结果，再显式复制到 docs/runs 并用 --write 刷新派生文件。归档不保存模型原文，核验的是记录一致性，独立重新判分需重新调用。预测误差以同策略同执行器已有成功记录为条件，按选择至终态的近似时长，依次比较 35 秒常数、中位数、截断加权估计。只读选择时刻以前的样本。这项事后诊断不等于模型运行的纯服务时间。

## 实机结果

环境为 macOS arm64、OpenJDK 21.0.13.1、Python 3.9.6、Codex CLI 0.180.0-alpha.5.1、agy 1.6.6。五策略均使用 CLI 默认模型。每格为工作流秒数，末列统计通过语法树核验的节点。

| 策略 | 第 1 组 | 第 2 组 | 第 3 组 | 平均 | 通过 |
|---|---:|---:|---:|---:|---:|
| FACTORY |105.913|131.941|56.000|97.951|12/12|
| FULL |95.654|134.766|78.987|103.136|11/12|
| LEAST_LOAD |140.546|130.290|95.496|122.111|12/12|
| NO_WIP |92.559|104.360|63.596|86.838|12/12|
| NO_DYNAMIC |112.771|88.636|69.254|90.220|12/12|

按各组用时总和计算，FACTORY 相对 FULL 减少 5.03%，相对 LEAST_LOAD 减少 19.78%。相对 NO_WIP 多用 12.80%，相对 NO_DYNAMIC 多用 8.57%。FULL 第二组的 boltons 节点在约 120 秒时失败，已计入。FACTORY 对 FULL 赢两组，第三组贡献了主要优势。NO_DYNAMIC 的均值受第二组影响较大，三组中两组慢于 FACTORY。

FACTORY 的十次有历史样本的成功调用中，常数、中位数和动态估计平均绝对误差分别约为 14.86、20.33、19.00 秒。动态估计没有超过常数。当前记录不能证明两个新组件叠加能稳定获益，也不足以确认 NO_WIP 在其他负载上最优。可优先测试基于同类任务测得的并发退化比进行惩罚，防止历史延迟与当前在途数重复计价。

## 争用敏感性

[结果](runs/contention-summary.json)基于旧版[同题配对记录](runs/paired.json)。前四题校准，其余八题在同一 DAG 下排列 100 次，使用虚拟时钟。对到达时同一执行器已有任务的新调用附加假设耗时，既有调用保持原时长。每格给出 100 个排列的平均秒数。

| 额外耗时 | FACTORY | FULL | LEAST_LOAD | NO_WIP | NO_DYNAMIC |
|---|---:|---:|---:|---:|---:|
| 0% |174.39|162.54|208.48|175.69|167.17|
| 50% |174.39|204.38|251.07|221.42|167.17|
| 100% |174.39|247.35|294.43|248.55|167.17|

该模型下 FACTORY 和 NO_DYNAMIC 避开了重叠，故各档用时不变。无争用时 FULL 更快。固定先验在三档都优于 FACTORY，动态更新可能吸收任务难度和临时拥堵。1,500 次回放共用原始测量，不能当成 1,500 次独立实机实验。

## 增量检查点

[24 次试验](runs/checkpoints.json)每仓库预热后对一个模块追加六次短注释，交替先做全量和增量。逐次在新目录恢复并逐文件比对过滤后的内容，24 次全部一致。全量写入 22,078,176 字节，增量 606,174 字节，减少 97.25%。快照耗时中位数 205.424 与 175.005 毫秒，增量恢复中位数 18.979 毫秒。写入量只统计源文件内容，不含索引、文件系统开销和初始快照。每次仍扫描源文件，密集修改、首次快照和大仓库需要单测。

[真实双 CLI 接管](runs/factory-checkpoint-live.json)中 Codex 先修改一个文件，再注入桌面限额事件并令原目录不可用，Antigravity 通过临时 LaunchAgent 接续。校验剩余编辑、原目录隔离、去重与补丁应用。事件是测试夹具，不能据此宣称真实配额耗尽的触发率。见[会话接管说明](session-relay.md)。

## 下一轮确认实验

这轮属于机制验证。确认实验先冻结任务清单、代码版本、模型、策略超参数和排除规则。用未参与选参的真实 issue 及其测试作为独立单位，按仓库分层，随机交叉安排策略顺序，同账号串行运行各策略，工作流内部控制 1、2、4 槽。对同一任务重复测量空闲和同执行器重叠条件，估计真实争用代价。动态预测单独比较误差和调度效果，避免重复计算排队时间。

主终点建议采用给定预算内通过仓库测试的任务比例。次终点报告所有工作流的端到端耗时、超时、重试、令牌成本和接管后重复工作量。工作流失败仍计入分母，按任务成对比较，按仓库或问题聚类报告区间。先用独立预实验估计方差与所需样本量。增量恢复单独测试首次全量、大小文件、修改比例、回滚和中断，不把字节节省直接加到调度收益中。

## 从浏览器到两种真实 CLI

实机复盘下拉菜单中的多模型工单使用合成的 cache.py 空列表审查。Chrome 生成页面工单，脚本给每个节点追加相同的只读范围与字数要求，提交给真实服务，每秒读取状态。此处显式指定执行器，不纳入开源任务测速。

[首次](runs/factory-models-attempt1.json)请求 gemini-4-neon-medium 的方案工位失败，最终验收按依赖规则未派发，三个节点完成。未归档首次错误正文，原因未确定。可用 --live --first 请求原配置。[复测](runs/factory-models.json)改用 gemini-helium-medium，测试工位仍请求 gemini-4-carbon-medium，拆解与风险排查交给 Codex，汇总交给默认 agy。五个节点均在首选执行器交付非空结果，耗时 135.99 秒。这里只记录请求 ID，未独立确认服务端实际模型版本。

复测中的方案节点返回 313 个字符，超出 80 字提示，且没有命中空列表关键词。关键词是粗略诊断。执行成功不能保证内容合格，后续应以可运行的测试、结构化产物及不合格重试作为验收标准。
