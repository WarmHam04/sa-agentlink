# 开发会话接管

该工具为 macOS 单用户、单线程的实验性监听器，独立于 Java DAG 服务。它依据本机观察到的 Codex Desktop JSONL 结构工作。应用升级、会话换文件或错误格式变化可能使触发失效。

## 触发与边界

- 只有绑定线程安装后的最新一轮，以 `task_complete.error.codex_error_info` 返回 `usage_limit_exceeded`、`usage_limit_reached` 或 `quota_exhausted`，且存在用户请求时才接管。普通文本、429 提示、主动取消和历史错误均不触发。新轮次会取代尚未开始的旧工作。
- 同一轮用文件锁与独占目录去重。断电或失败也不会反复消费额度。运行期间收到新一轮请求时结果标记为 review，原项目保持不变。
- 输入为最近两条历史请求摘要、当前轮最多五条用户消息和五条可见进度、Git HEAD、变动文件名及当前源码副本。会截断文本并过滤部分凭据。不会传递内部推理、系统指令、原始工具输出或完整聊天文件。上下文转移不能恢复供应商内部会话、未完成的进程或后台终端。
- 文件列表来自 Git 跟踪文件和未忽略的新文件，读取工作区版本。只复制白名单文本格式，排除隐藏目录、常见密钥特征、符号链接、构建产物及大文件。Markdown 遇到疑似凭据信息时会替换匹配片段，审阅补丁时注意与原文件的差异。单文件上限 512000 字节，每个仓库 32 MB。忽略的文件、模型权重和未归档实验结果可能需要单独补充。
- 使用本机登录的 Antigravity CLI，开启 `--sandbox --mode accept-edits`。它能读取提供的副本并将内容交给模型服务，消耗该账号额度。启发式过滤不能保证清除全部敏感信息，仅绑定允许分享的开发线程和仓库。副本与提示限制不能替代操作系统级隔离。
- 每次只启动一次 agy，限时约 15 分钟。结果保存在本地，没有自动发布、修改原仓库或向 Codex 窗口发消息。ready 仅代表 CLI 返回成功，业务结果仍需复核。

## 安装与日常使用

需要 macOS 图形登录、Python 3.9+、Git 及已登录的 agy。从目标 Git 仓库根目录运行。安装时读取 CODEX_THREAD_ID，也可用 `--thread` 指定本地线程。安装会在用户的 LaunchAgents 中注册 io.agentlink.session-relay，每 15 秒检查一次文件变化。监听器拷贝到用户目录，更新代码后需 remove 再 install。

```sh
python3 -m session.manage install --repo '.,agentlink,agent-link,接管,调度器' --require-match
python3 -m session.manage status
python3 -m session.manage sync
python3 -m session.manage retry
python3 -m session.manage pause
python3 -m session.manage resume
python3 -m session.manage remove
```

可重复传入 `--repo`，第一个是缺省仓库。开启 require-match 后，仅当当前请求、可见进度或最近两条历史请求包含仓库名或别名时启动。暂停仅阻止新任务启动，恢复时仍会检查最新一轮。移除监听器保留本地记录。

macOS 可能禁止 LaunchAgent 读取“文稿”。安装时会保存一份本地源码快照，后台优先尝试直接读取工作区，无法读取时使用已有快照。可在有权限的项目终端运行以下命令更新。follow 在登录会话内运行，每 8 秒检查一次会话文件的变化，有变化时刷新快照。终端进程退出或重新登录后如未重启 follow，备用快照可能落后。请核对 status 的时间和每次接管的 sources 字段。

```sh
python3 -m session.manage refresh
python3 -m session.manage follow
```

## 查看与验收

`~/.local/share/sa-agentlink/session/runs/<轮次哈希>/` 下有 status.json、context.json、before、workspace、changes.patch，成功时还有 result.md。目录可能包含项目源码，请勿公开。补丁适用于文本变更，不记录文件权限和空文件。先审阅，再从单个目标仓库内用 `git apply --check -p2 /path/to/changes.patch` 检查。多个仓库时先按仓库拆分。原文件发生变化时以实际工作区为准。

```sh
python3 -m unittest session.test_relay
python3 -m session.exercise
# 以下两项使用真实模型额度
python3 -m session.exercise --live
python3 -m session.exercise --live --launchd
```

实测在临时仓库中让真实 Codex 完成第一处修改，然后构造桌面会话事件，注入结构化限额错误。真实 agy 继续完成第二处。验收程序检查文件内容、重复投递、原工作区隔离以及在临时仓库中应用补丁的结果。后台版本另行移走原始仓库以验证快照回退。测试不会耗尽真实账户额度。参见[直接运行](runs/session-live.json)和[后台运行](runs/session-launchd.json)。

## 增量源码快照

refresh 和 follow 每次仍以同一套白名单扫描源码，随后按文件内容的 SHA-256 复用对象。checkpoint/index.json 原子替换，记录变更、删除及当前文件清单。previous.json 保留上一个有文件变化的版本。只在发布成功后清理这两代未引用的对象。首次升级需要重建对象，旧版完整目录不会被自动删除。没有差异时不再重写源码内容，仍会更新清单。

LaunchAgent 无权读取原仓库时，在共享锁内将同路径的清单恢复到新目录，逐对象核对摘要，缺失或损坏则拒绝继续。仍能读取旧版完整快照。这里保护的是过滤后的源码内容，不保存 Git 对象、进程状态、完整权限和文件系统元数据。若工作区在扫描过程中发生修改，不保证跨文件同一时刻的一致性。见[增量实验](factory.md#增量检查点)。
