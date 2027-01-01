# Codex 与 Antigravity 协作演示

[离线回放](replay.html) · [任务定义](../examples/codex-antigravity.json) · [执行与验收脚本](run.py)

## 三分钟演示

1. 下载仓库，用浏览器打开 `demo/replay.html`。这份独立文件内嵌脱敏事件，无需登录。点“重播”，拖动进度条可查看每条事件。为了便于讲解，播放器按事件匀速前进，横条和时间戳保留实测时间。
2. 在第 2 条事件处指出客户端已重连。它在收到第一条后关闭连接，携带上一条事件 ID 重新订阅。这里的 offset 从 12 开始，因为同一服务先处理了规划任务。
3. 在第 19 条事件处暂停。Codex 已选中当前生产规则 R27，Antigravity 尚未返回最终结果，汇总节点仍在等待。再看第 25、26 条，第二份产物完成后汇总才启动。
4. 最终结果是 HOLD。两批测试分别通过 37/40、56/60，合计 93/100，低于 95% 的生产门槛。汇总提示词没有提供数值，输入由编排器从两个上游节点注入。
5. 打开终端运行下面的命令。离线方式可演示接口和编排，真实方式会使用本机模型账户额度。

## 运行

需要 JDK 21、Maven 3.8+ 和 Python 3.9+。从仓库根目录执行。首次构建需要下载 Maven 依赖。

```sh
# 本地固定响应，关闭外部 CLI 注册
sh demo/launch.sh

# 检查终端账户，登录只在本机进行
codex login status
agy login --status

# 两个真实 CLI，预设依赖，三次模型调用
sh demo/launch.sh --live

# 加上 Codex 规划步骤，共四次模型调用
sh demo/launch.sh --live --plan
```

兼容已验证的 Codex CLI 0.180.0-alpha.5.1 和 Antigravity CLI 1.6.6。使用 [Codex CLI](https://developers.openai.com/codex/cli/) 和 [Antigravity CLI](https://antigravity.google/docs/cli/reference/) 的本机登录。启动脚本会查找 PATH、用户目录下的 .local/bin 和 macOS ChatGPT 内置 Codex 路径。Windows 可在构建后直接使用 Python 脚本。

每次启动一个临时工作目录和监听 127.0.0.1 的随机端口，结束后关闭服务。脚本只提交合成任务。请勿将未受信任的提示词或内部数据交给有账户权限的 CLI。工作目录检查仅约束进程启动路径，无法代替操作系统沙箱。模型服务会收到本次任务内容，供应商客户端可能保留会话。

## 功能与验收

| 功能 | 实现与验证 |
| --- | --- |
| 统一协作对象 | AgentCard、AgentSkill、AgentTask、Artifact、TaskEvent。客户端提交 REST 工作流并接收 SSE，CLI 使用各自的进程协议。A2A HTTP 接口单独测试。 |
| 能力发现和路由 | 列出健康 Agent，未指定执行者时按技能、健康状态、上报负载与 ID 排序。DirectoryRoutingTest 用心跳改变负载、健康和有效期。真实演示绑定两个 CLI，防止其他已安装的 Agent 替代它们。 |
| 协调与依赖 | 可选 Codex 规划器仅输出预定义节点的依赖边。客户端校验允许的图，服务端再次校验环路和未知依赖。DependencyBarrierTest 控制完成顺序，检查并行启动、等待和按依赖顺序注入。 |
| 失败和取消 | WorkflowOrchestratorIntegrationTest 让一个上游缺少技能，验证依赖节点没有产物，独立分支仍完成。TaskLifecycleTest 检查终态拒绝迟到的结果。按任务 ID 取消当前会取消所属工作流。 |
| 上下文与查询 | 重复提交同一 contextId 和定义须返回相同 taskId 集合。逐个调用 GET /a2a/tasks/{taskId} 核对节点和 artifactId。 |
| 事件续接 | 主动断连一次，校验新事件 ID 严格递增、全部提交事件各出现一次、每个终态的产物 ID 一致。内存模式默认每条流仅保留最近 1000 条，重启后清空。 |

## 输出与边界

成功后查看 `target/live.json` 或 `target/offline.json`，包含相对时间、节点、事件名称及校验后的结构化结果。固定回放保存了一次实际执行，新的运行不会覆盖它。不同模型版本可能输出不符合约定的 JSON，此时脚本报错，不回退到模拟结果。比较前请确认本次命令显示 PASS。

规划与任务执行使用两个上下文。规划器只能选择本案例允许的依赖关系。图中的技能、命令和工作目录由受信任的配置决定。执行时长不包含 Maven、JVM 启动或规划。单次记录无法证明通用加速比、跨节点一致性或生产可靠性。

---

## 异构切核续跑与跨语言 HTTP A2A 演示

[异构切核离线回放](handoff-replay.html) · [切核工作流定义](../examples/codex-agy-handoff.json) · [切核与 Python A2A 验收脚本](handoff_demo.py) · [调度基准压测](benchmark.py)

本场景演示“**Codex 5h 额度耗尽中断 → 逻辑 PCB（`HandoffSnapshot`）现场保护 → Antigravity 挂载同一 Git 工作区无缝续跑 → Python 状态图 HTTP A2A 节点流式审计**”完整闭环：

1. 离线查看：在浏览器打开 `demo/handoff-replay.html`，拖动时间轴观察第 14 号事件处 `codex-cli` 触发 5 小时配额陷阱进入 `PT5H` 冷却、调度器采集 `git status/diff` 与已完成步骤组装逻辑 PCB，并热切至 `agy-cli` 完成剩余修改。
2. 终端确定性验收（无需云端密钥，自动启动本地 Spring Boot 协调器与内嵌 Python StateGraph HTTP A2A 服务）：

```sh
python3 demo/handoff_demo.py
```

3. 调用本机已登录的真实 `agy` CLI 接管半成品 Git 仓库续跑：

```sh
python3 demo/handoff_demo.py --live-agy
```

4. 运行并发扇出（8 分支并发 + 屏障汇聚）、SSE `Last-Event-ID` 断线回放及切核开销基准测试：

```sh
python3 demo/benchmark.py
```
