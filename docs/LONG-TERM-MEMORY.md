# 跨对话项目长时记忆

更新日期：2026-12-16。此模块用于让新会话复用项目事实、偏好、决策和踩坑记录，不需要恢复原会话。

## 1. 与已有上下文能力的关系

| 能力 | 保存什么 | 新会话如何使用 |
|---|---|---|
| Transcript / 会话摘要 | 指定对话的消息与压缩记录 | /resume 恢复该会话 |
| Artifact | 工具历史输出 | 通过输出检索工具按需查询 |
| CLAUDE.md / Skills | 项目规则和可复用操作指南 | 启动加载或按需注入 |
| 长时记忆 | 独立的项目知识条目 | 按当前任务自动检索和参考，或显式查询 |

当前为项目级词项检索实现，支持中文、英文和文件名，不需要向量数据库、Embedding 服务或额外模型请求。不会自动扫描旧聊天并将整段对话当成事实。没有跨项目用户全局库、语义向量检索或自动过期机制。

## 2. 快速验证跨对话复用

正常启动已有 CLI，输入：

```text
/memory remember {"key":"build.test","kind":"fact","content":"本项目使用 mvn test 验证修改","tags":["maven","测试"]}
/memory remember {"key":"reply.language","kind":"preference","content":"默认使用中文解释代码，并给出对应文件位置","pinned":true}
/memory list
/memory get build.test
/exit
```

重新启动，不使用 /resume，普通输入：

```text
这个项目怎么运行测试？
/memory status
/context
```

应出现“已检索项目记忆”的提示，/memory status 列出最近参考的 key@revision，/context 显示长时参考估算 token 和字符数。模型的实际解释仍应结合代码核对。

`/clear` 清空当前聊天与临时参考层，不删除记忆库；下次相关任务会重新检索。修改工作区后使用另一个项目的独立记忆库，旧项目条目不会自动带入。

## 3. 记忆数据与管理命令

每条数据包括稳定 key、UUID、kind、content、tags、pinned、revision、创建/更新时间，以及最近写入来源 user/agent 和来源会话 ID。kind 支持 preference、fact、decision、pitfall，这些是分类，不能证明正文已经被验证。

```text
/memory status
/memory list
/memory list 20
/memory search 工具权限
/memory get build.test
/memory update {"key":"build.test","revision":1,"content":"本项目修改后运行 mvn verify"}
/memory forget build.test
```

key 不区分大小写，长度为 1~64 字符。list 每页最多 20 条，只展示索引；get/search 展示正文及来源。正文最多 2000 字符，标签最多 8 个、每个最多 32 字符。

remember 新建，已有相同内容重复保存是幂等操作，内容不同会拒绝覆盖。update 必须提供 get 读到的 revision，省略的类型/标签/pinned/正文保留原值，成功后修订号递增。其他进程已更新同一条时，本次更新或遗忘会报冲突，需要重新读取。

pinned 默认 false。可以更新固定状态：

```text
/memory update {"key":"reply.language","revision":1,"pinned":false}
```

固定条目适合少量长期偏好，不应把所有事实都固定。来源表示最后一次写入者及会话，不提供全部修订历史。

forget 删除当前数据库中的条目，后续自动检索不会再选择它。不会自动擦除已产生的聊天、摘要、工具历史输出或模型已经重复说出的正文；需要时另行清理这些记录。当前对话可使用 /clear 清空上下文。

## 4. Agent 读写工具与权限

- search_memory：只读，支持 search/get/list，受限工作流角色与只读子 Agent 也可使用。
- save_memory：支持 remember/update/forget，属于写工具，经过 PermissionManager 与 Pre/PostToolUse。写入来源标为 agent；更新和遗忘必须提供修订号。

自然语言“请记住……”可以让模型调用 save_memory，但应通过 /memory get 确认真实保存结果。ask 模式下需要审阅写入，auto 沿用本次会话的授权策略，read-only 会拒绝模型写工具。

用户显式输入的 /memory 管理命令直接表达编辑意图，不受模型工具 read-only 模式限制。关闭全部记忆能力使用 --no-memory。

记忆是明文项目资料，不是凭据存储。正文及来源会在检索或查看时交给模型/终端，不应把密钥等内容写入条目。

## 5. 自动检索与上下文预算

```mermaid
flowchart TD
  Write[用户 memory 命令或经授权的 save_memory] --> Store[项目记忆快照]
  Task[当前用户或步骤任务] --> Loop[AgentLoop 每轮]
  Loop --> Retrieve[MemoryService / MemorySearch]
  Store --> Retrieve
  Retrieve --> Ref[Conversation 临时参考层]
  Ref --> Budget[完整请求预算与原有压缩]
  Budget --> LLM[模型与工具执行]
  LLM --> Loop
```

普通任务、Plan 调查、工作流 Agent 步骤与子 Agent 共用 Main 注入的同一项目记忆服务。命令步骤不调用模型，因此不注入参考。独立评测与旧构造入口默认没有记忆源，不读取用户的记忆库，保持回放可复现。

检索将英文词项与路径片段、中文相邻双字作为词项，按 key、标签、正文的不同权重及逆文档频率评分。自动参考先选择最多两个最近更新的固定条目，再补充相关结果；最多五条，总参考正文不超过 4000 字符，小窗口模型还会进一步收窄预算。完整条目放不下则跳过，不截掉事实后半部分。

参考正文与新增工具 Schema 都会占输入 token，并计入原有请求预算；“无额外模型请求”不表示参考内容没有上下文成本。

参考附带分类、修订号、来源和更新时间，并明确标记为历史资料：它可能过时，不能覆盖当前用户指令或代替工具授权。相关事实应结合当前代码和测试核对。

每轮在请求预算计算前重新读取快照，使用替换而非追加方式更新参考。模型通过工具保存/遗忘后，下一轮会反映变化。它会参与 TokenEstimator、上下文阈值与压缩决策；读取期间取消后不会继续请求模型。

参考层不直接写入 Transcript，恢复会话时重新检索当前版本。若模型在回答中复述资料，或 save_memory/get 工具本身产生正文结果，这些正常消息仍按原会话机制记录。读取失败会清除旧参考、给出提示，普通任务继续，不把损坏条目当成有效事实。

## 6. 存储、一致性和关闭

默认位置：

```text
~/.clicoding/projects/<workspace>/memory/memory.json
```

沿用 SessionStore 项目隔离目录，并在快照中核对真实工作区路径。最多 500 条、总文件 4 MiB。schemaVersion 管理文件协议，version 管理数据库快照，revision 管理单条记忆的并发更新。

更新时锁覆盖读取、检查修订号及写入；同目录临时文件写入并 force 后原子替换。删除后的新快照不保存旧正文或备份。记录损坏、项目不匹配、重复 JSON 键、超限或不支持原子替换时拒绝覆盖。并发锁冲突直接报告，不无限等待。

```powershell
.\run.cmd --no-memory
.\run.cmd --no-session
```

两种模式都不读取或写入持久化记忆，也不注册记忆工具；/memory status 会解释关闭原因。会话目录初始化失败时同样关闭记忆。关闭不删除已保存数据，重新正常启动后可以继续使用；关闭也不会自动删除恢复的旧聊天中已经存在的内容。

## 7. 手动与自动检查

1. 保存条目，退出并新开会话，验证无需 resume 即可参考。
2. 使用 update 修改正文和修订号，重新提问，检查新参考没有旧值。
3. 使用 forget，清空当前聊天或重启，确认不再自动带入。
4. 在不同工作目录启动，确认 search 不返回原项目条目。
5. 使用 --no-memory、--no-session 启动，检查无参考注入且原记忆文件未变化。
6. read-only 下让模型尝试 save_memory，应被拒绝；search_memory 仍可读。
7. 两个 CLI 使用同一 revision 更新，后一个必须冲突而非静默覆盖。

```powershell
mvn '-Dtest=MemoryStoreTest,MemoryServiceTest,MemoryIntegrationTest' test
mvn test
mvn verify
```

专项测试使用临时目录和可控 Provider，覆盖持久化、项目隔离、中文/英文检索、固定偏好、预算、并发、遗忘、损坏、工具权限、消息日志、取消，以及 Plan/工作流/子 Agent 接入。实际验证结果见 [实施记录](LONG-TERM-MEMORY-PLAN.md)。

本阶段 `mvn verify` 已通过：545 项测试，0 失败/错误，2 项平台跳过；打包 CLI 的新会话检索、更新、遗忘、隔离及关闭模式均已通过本地模拟接口验证，没有调用真实付费模型。
