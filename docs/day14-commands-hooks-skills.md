# Day 14 —— 斜杠命令 + Hook 系统 + Skill 系统

> 目标：把"加一个功能要改三个地方"变成"注册一行 / 挂一个钩子 / 丢一个文件"。
> 三件事共享同一个主题：**可扩展性**（开闭原则的三次落地）。

---

## 一、今天做了什么

| 类型 | 文件 | 职责 |
|---|---|---|
| 新增 | [cli/command/Command.java](../src/main/java/com/clicoding/cli/command/Command.java) | 命令接口：`name()` / `execute(args, repl)` |
| 新增 | [cli/command/CommandRegistry.java](../src/main/java/com/clicoding/cli/command/CommandRegistry.java) | 命令注册表：注册、分发、自动生成帮助、相近建议 |
| 新增 | [cli/command/](../src/main/java/com/clicoding/cli/command/) 下 12 个命令类 | help/clear/context/compact/sessions/resume/tools/permissions/config/exit/skills/skill 各成一个小对象 |
| 新增 | [hook/HookEvent.java](../src/main/java/com/clicoding/hook/HookEvent.java) | 三个触发时机 + 失败方向的语义（`failClosedOnFault()`） |
| 新增 | [hook/HookContext.java](../src/main/java/com/clicoding/hook/HookContext.java) | 事件上下文，`toJson()` 交给外部进程 |
| 新增 | [hook/HookDecision.java](../src/main/java/com/clicoding/hook/HookDecision.java) | **三态**裁决：允许 / 拦截 / 故障 |
| 新增 | [hook/Hook.java](../src/main/java/com/clicoding/hook/Hook.java) | hook 接口（Java 侧扩展点） |
| 新增 | [hook/HookRunner.java](../src/main/java/com/clicoding/hook/HookRunner.java) | 调度台：筛选、短路、汇总、**裁定失败方向** |
| 新增 | [hook/CommandHook.java](../src/main/java/com/clicoding/hook/CommandHook.java) | 外部命令实现：stdin JSON、退出码协议、超时杀进程 |
| 新增 | [hook/HookLoader.java](../src/main/java/com/clicoding/hook/HookLoader.java) | 解析 hooks.json，两层来源，坏条目跳过并记录 |
| 新增 | [skill/Skill.java](../src/main/java/com/clicoding/skill/Skill.java) | 技能 record：name / description / body / source |
| 新增 | [skill/SkillStore.java](../src/main/java/com/clicoding/skill/SkillStore.java) | 扫两层目录、frontmatter 解析、项目级覆盖用户级 |
| 新增 | [tool/impl/SkillTool.java](../src/main/java/com/clicoding/tool/impl/SkillTool.java) | `skill` 工具 —— 模型侧的按需加载入口 |
| 新增 | [os/ShellSupport.java](../src/main/java/com/clicoding/os/ShellSupport.java) | 平台 shell / 进程树终止 / 环境清理（BashTool 与 CommandHook 共用） |
| 新增 | [os/Charsets.java](../src/main/java/com/clicoding/os/Charsets.java) | 系统本地编码（文件兜底解码、子进程输出解码共用一份答案） |
| 新增 | [CommandRegistryTest](../src/test/java/com/clicoding/cli/command/CommandRegistryTest.java) | 6 条 |
| 新增 | [HookRunnerTest](../src/test/java/com/clicoding/hook/HookRunnerTest.java) | 11 条 |
| 新新增 | [CommandHookTest](../src/test/java/com/clicoding/hook/CommandHookTest.java) | 12 条 |
| 新增 | [HookLoaderTest](../src/test/java/com/clicoding/hook/HookLoaderTest.java) | 10 条 |
| 新增 | [SkillStoreTest](../src/test/java/com/clicoding/skill/SkillStoreTest.java) | 10 条 |
| 新增 | [SkillToolTest](../src/test/java/com/clicoding/tool/impl/SkillToolTest.java) | 9 条 |
| 新增 | [ToolRegistryHookTest](../src/test/java/com/clicoding/tool/ToolRegistryHookTest.java) | 7 条（hook 挂接点的集成测试） |
| 修改 | [ToolRegistry](../src/main/java/com/clicoding/tool/ToolRegistry.java) | 挂 PreToolUse / PostToolUse 两个触发点 |
| 修改 | [Repl](../src/main/java/com/clicoding/cli/Repl.java) | 命令走注册表；UserPromptSubmit 触发点；技能 pending 缓冲 |
| 修改 | [Output](../src/main/java/com/clicoding/cli/Output.java) | `help()` 自动生成对齐表格；`skills()` 技能清单 |
| 修改 | [AgentSubAgentRunner](../src/main/java/com/clicoding/agent/AgentSubAgentRunner.java) | 子 Agent 的工具表也要带 hook（构造器注入） |
| 修改 | [Main](../src/main/java/com/clicoding/Main.java) | 组合根最终形态：所有扩展都是一行注册 |

**测试**：371 条全绿（306 → **371**，Day 14 新增 65 条）。

---

## 二、要解决的三个问题，其实是同一个问题

### 2.1 加一条斜杠命令，要改三个地方

Day 2 写的 `Repl.handleCommand` 是一个 15 行的 `switch`，`Output.help()` 里
硬编码着 10 条命令的说明文字。加一条 `/permissions` 要动：

```
Repl.handleCommand 的 switch      ← 分发
Output.help() 的一串 print        ← 帮助文本
可能还要在 Repl 里加一个方法        ← 逻辑
```

**帮助文本和实际行为分在两处**，是最容易烂掉的一种结构：
改了行为忘了改帮助，用户看到的说明就是骗人的。

### 2.2 用户想在"工具执行前后"插进自己的动作

改完文件想自动格式化、跑一遍测试、给群里发个通知。
今天唯一的办法是改我们的源码重新编译 —— 而用户手边的 prettier、mvn、curl
全都已经在了，他要的是**挂上去**。

### 2.3 能力包要能"丢个文件就生效"

项目里反复出现的规矩（提交信息格式、本项目怎么跑测试）今天只能靠口头交代
或者塞进 CLAUDE.md 常驻系统提示词 —— 常驻的代价是每一轮都付一遍 token，
哪怕这个任务根本用不上它。

**三个问题的共同结构**：扩展点被封死在代码里，加东西 = 改核心。
今天要把三个扩展点分别打开：**注册一行、挂一个钩子、丢一个文件**。

---

## 三、核心决策一：命令模式 —— 命令是对象，不是 switch 分支

### 3.1 接口长什么样

```java
public interface Command {
    String name();                    // "/help"
    String description();             // "显示帮助"
    default String usage() { return name(); }
    default List<String> aliases() { return List.of(); }
    void execute(String args, Repl repl);
}
```

和 Day 4 的 `Tool` 接口刻意对称（`name()` / `description()` / `execute()`）——
**工具表和命令表是同一个形状**，理解了一个就理解了另一个。
`CommandRegistry` 对应 `ToolRegistry`，连"同名注册抛异常"的规矩都一样。

### 3.2 关键决策：命令对象无状态，`Repl` 在执行时才拿到

最容易想到的写法是命令对象持有 Repl：

```java
new HelpCommand(repl)      // ← 构造时就绑死
```

这样 Main 里注册命令就必须在 `new Repl(...)` **之后**，组合根的装配顺序
被一个 UI 对象绑住了。改成 `execute(String args, Repl repl)` 后：

- 命令对象**没有字段**（技能命令持有 SkillStore 是数据依赖，不算状态），
  可以先建后用
- Main 里"注册命令"和"创建 Repl"解耦，想加命令在哪个位置注册都行

**代价**：命令对象拿不到"构造期注入"的编译期保证。
对命令这种纯转发的东西，这个代价几乎为零。

### 3.3 命令逻辑放在哪：自带 vs 委托 Repl

12 条命令分了两类，判断标准是**有没有触及会话生命周期**：

| 类型 | 例子 | 逻辑放哪 | 为什么 |
|---|---|---|---|
| 简单命令 | `/help` `/tools` `/exit` `/skills` | 命令对象自己 | 自包含，委托反而绕 |
| 深耦合会话 | `/sessions` `/resume` `/config` | 委托 `repl.listSessions()` 等 | 那些逻辑本来就是 Repl 的职责 |

**命令对象的定位是入口，不是把 Repl 的每个方法都复制一份。**
要是每条命令都自带全套逻辑，Repl 的方法就成了没人用的死代码。

### 3.4 `/exit` 只立标志位，不 `System.exit()`

```java
// ExitCommand.execute
repl.requestExit();   // 只是把 exitRequested 置 true
```

`System.exit()` 会**跳过 try-with-resources 的逆序关闭** ——
会话 end 记录、终端恢复（raw mode 关不掉，终端卡住）、HTTP 连接池全丢。
主循环看到标志位 `break`，走正常收尾链。

**这条教训在 Day 10 会话持久化时就写过，今天第二次落地。**

### 3.5 参数解析统一

`CommandRegistry.execute` 统一 `input.split("\\s+", 2)`：
第一个空格前是命令名，**剩下的整体**是参数，怎么分由命令自己决定
（`/resume` 要整串，`/compact` 不要参数）。
注册表不该替命令决定参数结构 —— 那是每个命令自己的事。

### 3.6 未知命令给相近建议

`unknownMessage` 从 `execute` 里抽成独立方法（纯字符串运算）：

```
未知命令 /hepl。相近的有：/help
```

抽出来的原因很实际：**"算"与"印"分开后它可以单测**，
不需要为了测一个字符串去造一个活的 Repl。
（这也是今天反复出现的手法，见第七节。）

---

## 四、核心决策二：Hook —— 接口 + 外部命令两层

### 4.1 为什么是两层

```
Hook 接口        ← Java 侧扩展：我们自己、或者嵌入方写的
CommandHook      ← 配置驱动：用户在 hooks.json 里挂 shell 命令
```

只做接口层，用户得学我们的类结构再重新编译 —— **受众是开发者**；
只做外部命令层，我们自己想挂个 Java 逻辑就得绕道 shell。
两层各有受众，且 `CommandHook implements Hook`，调度层（HookRunner）
**只面对接口**，不关心底下是 Java 还是进程。

> **配置驱动的扩展，受众是用户；代码驱动的扩展，受众是开发者。**
> hook 的场景里用户才是作者，所以外部命令必须是第一等公民。

### 4.2 三个事件，不多不少

| 事件 | 时机 | 典型用途 |
|---|---|---|
| `PreToolUse` | 工具执行前（**权限检查之前**） | 把关：禁止动某些文件、先静态检查 |
| `PostToolUse` | 工具执行后（不论成败） | 增强：自动格式化、跑测试、发通知 |
| `UserPromptSubmit` | 用户输入进对话之前 | 输入侧把关：敏感词、拼写检查 |

**事件是承诺**：每加一个事件，所有 hook 实现都要考虑"我在不在乎它"，
用户配置里也多一种写错的可能。先把三个做扎实，比铺开十个半成品值钱。

wireName 对齐业界写法（`PreToolUse` 而不是 `PRE_TOOL_USE`）——
用户的 hooks.json 是照着生态文档写的，**能直接复制粘贴比风格纯粹更值钱**。
（和 Day 12 的 `CLAUDE.md` 沿用原名是同一个理由。）

### 4.3 跨进程协议：stdin 一行 JSON + 退出码

```
stdin    ← 一行 JSON（HookContext.toJson()）
退出码 0  → 放行；stdout 作为给用户看的附注
退出码 2  → 拦截；stderr 作为拦截原因（回传给模型）
其他 / 超时 / 起不来 → hook 自身故障，交给 HookRunner 裁定
```

**上下文为什么走 stdin，不走命令行参数？** 三个理由：

1. **转义**：工具参数里有引号、换行、反斜杠，拼进命令行是 shell 注入的经典入口
2. **长度**：参数可能很大，命令行长度有上限
3. **泄露**：命令行参数在 `ps` / 任务管理器里可见，stdin 不可见

**退出码 2 选得不随意**：0 是通用成功码；1 在 shell 世界里常表示
"否定结果"（grep 没找到、diff 有差异）；2 留给"有话要说的拒绝"，三者互不干扰。
这和 `BashTool` 对非零退出码的宽容（照常返回 ok）形成对照 ——
**协议的含义由协议定，不由 shell 的习惯定。**

### 4.4 HookDecision 必须是三态

```
allow / block / fault
```

**"hook 说不行"和"hook 坏了"是完全不同的两件事。**
如果故障也用 `block("hook 崩了")` 表达，调度层就得去解析原因字符串
才能决定失败方向 —— 而那两个方向恰恰相反（见下节）。

类型能表达的区分越多，下游猜错的机会就越少。
`fault` 的占位 `allowed=true` 也有讲究：万一调用方忘了看 fault 标志，
默认后果是"少拦了一个"而不是"把用户的正常工作全挡住"——
通知类事件占绝大多数，这个方向的爆炸半径更小。

**而 HookRunner 的返回值里 fault 永远是 false** ——
三态在调度台内部消化完，调用方只理解两态。

### 4.5 失败方向：fail-closed vs fail-open（今天最重要的一处判断）

一个 hook 崩了，是拦住工具还是放行？**没有统一答案，按事件语义分：**

| 事件 | hook 的角色 | 故障时 | 理由 |
|---|---|---|---|
| `PreToolUse` | **把关人** | 拦（fail-closed） | 用户配它就是要求"必须先过检查"。**关卡坏了 ≠ 关卡撤了** |
| `PostToolUse` / `UserPromptSubmit` | 通知 / 增强 | 放（fail-open） | 工具已执行完，拦也拦不回；拦下输入只会挡住正常工作 |

一句话记法：**拦截型 hook 故障时依然拦截，通知型 hook 故障时保持沉默之外的一切照旧。**

判断依据是"这个 hook 在场是为了**挡住什么**，还是为了**多做点什么**"。

误拦的代价 = 用户看一眼错误、去修自己的 hook；
漏放的代价 = 未经检查的写操作已经落盘。
**PreToolUse 两侧的代价不对称，所以选 fail-closed。**

### 4.6 PreToolUse 挂在权限检查之前

```
ToolRegistry.execute:
  解析参数 → [PreToolUse hook] → 权限检查 → 执行 → [PostToolUse hook]
```

**为什么 hook 在权限之前**：用户自设的自动策略（比如"禁止动 lock 文件"）
先挡住的话，就不用再弹审批打断用户。

**代价**（注释里写明了）：被权限拒绝的调用也可能跑过 pre-hook ——
用户设的 hook 自己也有副作用（起进程、写日志），这是已知取舍。

### 4.7 PostToolUse 拦截不改写成败

```java
String merged = result.content() + "\n\n[PostToolUse hook 拦截] " + post.reason();
return result.success() ? ToolResult.ok(merged) : ToolResult.error(merged);
```

副作用已经发生了，拦不回 —— hook 的"拦截"此刻只是**一条意见**。
所以只把原因**追加**进 ToolResult 让模型看见，
**不把成功改写成失败**：事实就是事实，hook 的意见是另一条信息。
模型看到追加的原因，下次才会换做法。

### 4.8 HookRunner 串行化 hook 执行

Day 13 之后同一批工具调用可能在多个虚拟线程上并发跑（ToolRunner 的并发批），
它们会**同时**触发 PostToolUse。用户配置的 hook 是任意脚本 ——
两个"跑测试"的 hook 同时启动，轻则互相踩构建目录。

**hook 的作者从没承诺过线程安全，我们就不该替他并发。**
串行化放在资源（hook 执行）侧，而不是指望每个调用点记得加锁 ——
和 Day 13 的 `askLock` / `outputLock` 同一条原则。

### 4.9 block 短路，不跑完全部再汇总

PreToolUse 的 hook 往往**自己就有副作用**。第一个把关人已经说"不行"，
还让后面几个继续跑，只是白白多付成本。"第一个说不行就不行"也正是门卫语义的直觉。

### 4.10 两层来源 + 坏配置只跳过

```
~/.clicoding/hooks.json              ← 个人通用：每次改完文件发个通知
<工作区>/.clicoding/hooks.json       ← 跟项目走：改完 .java 必须跑测试
```

两层是**叠加**（先用户级后项目级），不是覆盖 —— hook 没有名字可以撞。
和 CLAUDE.md 的分层加载呼应：**通用的在上、具体的在下**。

**任何一条坏配置都只跳过那一条，不阻止启动**（附加能力降级，
和 Day 10 会话目录、Day 12 CLAUDE.md 同一条原则）。但降级必须**说出来**：
`Loaded.problems()` 会显示给用户 —— **用户写了 hook 却没生效，
是最难自己发现的一类问题。**

一个特别的配置错误在装载期就拦：`UserPromptSubmit` 带了工具名 matcher
永远不会触发（那个事件没有工具名可匹配），这种"从一开始就不可能生效"的
配置不警告的话，用户会以为程序没跑他的 hook。

---

## 五、核心决策三：Skill —— 能力包是数据，不是代码

### 5.1 文件格式：frontmatter 给程序，正文给模型

```markdown
---
name: commit-style
description: 需要写提交信息时用
---
（正文：给模型的操作指南）
```

frontmatter 是**手写的极简解析**（`---` 包围的 `key: value` 行），**不引 YAML 库** ——
整个字段就两个，为它加一个依赖讲不清楚为什么。
解析规则刻意宽容：键大小写不敏感、值两侧空白去掉、冒号后第一个空格之后都算值
（值里允许再有冒号，比如 URL）。

**文件名不是名字，frontmatter 里的 name 才是**：
重命名文件不会破坏 `/commit-style` 这个命令，
也允许一个文件被复制到两层目录后靠 name 判定覆盖关系。

### 5.2 按需加载是卖点：正文不进 system prompt

```
常驻成本：  只有 name + 一行 description
用到时：    正文随触发进入上下文
```

如果技能全塞进 system prompt，20 个技能 × 2000 字正文 = 每一轮对话
都背着 4 万字走，哪怕这一轮只在问天气。**这是 Day 11 上下文压缩
同一个思路的反面：不是压缩大上下文，而是根本不让它进上下文。**

### 5.3 两条触发路径

| 路径 | 入口 | 行为 |
|---|---|---|
| 人触发 | `/commit-style`（SkillCommand） | 正文注入**下一条**用户消息 |
| 模型触发 | `skill` 工具（SkillTool） | 返回正文进工具结果 |

**为什么人触发不单独烧一轮模型调用**：技能是"给下个任务的背景"，
拼在用户提问前一起发，一次网络往返解决，且"指南 + 任务"天然同上下文。

`Repl` 里的实现是一个 **pending 缓冲**：

```java
composeMessage(userInput):
    把 pendingSkills 拼成 "【技能指南 · name】\n" + body + "\n————————\n" 前缀
    拼完 pendingSkills.clear()
```

- 可以先 `/style` 再 `/commit-style`，**累积多条**再提问
- 分隔线 `————————` 防止技能正文和用户提问黏成一句
- 拼完即清空：技能只对下一条消息生效，不是永久注入

### 5.4 SkillTool.description() 动态列清单，和 prompt 缓存的权衡

模型靠**工具描述**决定"要不要调 skill 工具、调哪个"，
所以 description 必须动态列出技能清单 —— 但清单变化会让 prompt 缓存失效
（Day 12 讲过缓存友好性）。

折中：**SkillStore 启动时扫一次、按名排序、之后不再变化** ——
清单稳定（缓存友好），想要改技能就重启（丢缓存的频率降到最低）。

### 5.5 两层来源：项目级覆盖用户级

```
~/.clicoding/skills/*.md        ← 个人通用习惯
<工作区>/.clicoding/skills/*.md ← 跟代码进版本库，谁 clone 谁能用
```

同名时**项目级覆盖用户级** —— "越贴近当前场景的越优先"，
和 `ProjectInstructions` 里"具体覆盖通用"是同一条规则。
**项目的版本答案理应胜过个人习惯。**

和 hook 不同（hook 是叠加）：技能有名字可以撞，撞了就得定优先级。

**覆盖是预期行为，不是错误，但要说出来**：

```
技能 style：项目级 <项目>/.clicoding/skills/style.md 覆盖了用户级
~/.clicoding/skills/style.md（已生效的是前者）
```

否则"我明明改了用户级那份怎么没生效"会成为一桩悬案。

### 5.6 坏文件只跳过、不阻止启动

缺 frontmatter、缺字段、正文为空 → 跳过 + 记录问题。
和 hooks.json 同一个失败方向，但每条问题都显示给用户 ——
**用户写了技能却用不了，和 hook 没生效一样，是最难自己发现的问题。**

---

## 六、组合根的最终形态

`Main` 现在长这样（节选）：

```java
HookLoader.Loaded hooks = HookLoader.load(workspace.root());
HookRunner hookRunner = new HookRunner(hooks.hooks());
ToolRegistry tools = new ToolRegistry(permissions, hookRunner);

SkillStore skills = SkillStore.scan(workspace.root());
tools.register(new SkillTool(skills));

CommandRegistry commands = new CommandRegistry();
commands.register(new HelpCommand(commands));
commands.register(new ClearCommand());
// ... 12 条内置命令
for (Skill skill : skills.all()) commands.register(new SkillCommand(skill));

new Repl(config, provider, tools, agentLoop, permissions,
         store, compressor, systemPrompt, commands, hookRunner);
```

**加工具 / 加命令 / 加 hook / 加技能，全部是 Main 里的注册动作。**
想知道"谁用了谁"，看 Main 就够 —— 这是 Day 1 定下组合根约定时的承诺，
今天是它兑现得最完整的一天。

**一条容易漏的线：子 Agent 也要带 hook。**
`AgentSubAgentRunner` 构造时注入同一个 `hookRunner`，子 Agent 的工具表
（`new ToolRegistry(permissions, hookRunner)`）才不会绕过 PreToolUse 检查。
用构造器注入而不是 setter —— **hook 不属于"暂时没有也安全"的依赖，
忘了传就该编译不过**（漏了 = 安全后门）。

### 6.1 顺带揪出的包级双向依赖：`ShellSupport` 必须下沉

写架构文档核对依赖图时发现一个真问题：

```
ToolRegistry（tool 包）──用──▶ HookRunner（hook 包）
CommandHook（hook 包）──用──▶ ShellSupport（tool 包）    ← 环！
```

`tool` ↔ `hook` 成了**包级双向依赖**，"单向依赖链"当场不成立。
类级没有环，包级有 —— 包是编译和部署的边界，环在这里就是架构问题。

**根因**：`ShellSupport` 是被 **tool 和 hook 两边共用**的基础设施，
却住在其中一边（tool）的家里。**被多个包共享的东西，要放在它们共同的下方。**

**修法**：下沉到新的 `os` 包（`os/ShellSupport`），两边都指向它：

```
tool ──▶ hook ──▶ os
  └──────────────▶ os        （BashTool 也直接用）
```

连带把"系统本地编码"（`nativeCharset`，文件兜底解码和子进程输出解码都要用）
也下沉成 `os/Charsets` —— 理由一样：**同一个问题只许有一份答案，
而答案要放在问问题的双方都能看到的最底层。**

> 这个 bug 编译器不会报、测试也不会挂（编译器只看类级依赖），
> **只有画依赖图的人会看见** —— 所以架构文档不只是事后总结，
> 写文档的过程本身就是一次审查。

---

## 七、测试上的一课：隔离重载的"显式路径"

### 7.1 问题

`SkillStore.scan(workspaceRoot)` 会读真实的 `~/.clicoding/skills/`。
本机只要有一条技能，断言"共 1 条"就挂 —— **测试结果随环境漂移**。

### 7.2 修法

给两个装载器各加一个**双路径重载**：

```java
SkillStore.scan(Path userDir, Path projectDir)          // 测试用
HookLoader.load(Path userFile, Path projectFile)        // 测试用
```

生产方法委托它，测试全部走显式路径版本（两层都在 @TempDir 里造）。
Javadoc 里写明理由：**测试的确定性优先于 API 的"少一个方法"。**
之所以 public 而不是包私有：`SkillToolTest` 在 `tool.impl` 包里也要用。

### 7.3 顺带揪出一个设计 bug

`SkillStore.isUserLevel(skill)` 原本是静态方法，硬编码真实 `userSkillsDir()`：

```java
return skill.source().startsWith(userSkillsDir());   // ← 测试里永远是 false
```

测试临时目录造的"用户级"技能被判成项目级，当场挂掉。
**根因不是测试写错，是设计写错**："用户级"本来就是相对**本次扫描配置**而言的，
不是相对"这台机器的家目录"。改成实例方法，store 记住扫描时的 userDir：

```java
public boolean isUserLevel(Skill skill) {
    return skill.source().startsWith(userDir);
}
```

硬编码真实家目录 = **把生产环境的巧合写死进了代码**。
连带把 `Output.skills` 的签名从两个 List 改成收 `SkillStore` 本身 ——
层级判断需要的 userDir 是 store 的内部事实，不该由调用方凑出来。

---

## 八、实测

测试覆盖的核心断言（摘）：

| 测试类 | 关键断言 |
|---|---|
| `CommandRegistryTest` | 同名注册抛异常；`split("\\s+", 2)` 只拆第一个；别名分发；帮助顺序稳定、别名不单独成行；相近建议 |
| `HookRunnerTest` | **Pre 故障→拦、Post 故障→放**；block 短路；note 汇总；返回值 fault 永远 false；并发串行化（AtomicBoolean 重叠检测） |
| `CommandHookTest` | 退出码 0/2/其他；超时杀进程；起不来；**stdin JSON 落盘验证**；不读 stdin 不致命 |
| `HookLoaderTest` | 坏 JSON 全跳过；**一条坏不连累其余**；UserPromptSubmit 带工具名 matcher 报错 |
| `SkillStoreTest` | frontmatter 宽容解析；文件名不是名字；项目级覆盖 + "覆盖"提示；按名排序 |
| `SkillToolTest` | 返回正文原样；宽名字（大小写/斜杠）；未知列清单；description 动态清单 |
| `ToolRegistryHookTest` | **Pre 拦下时工具不执行**（不是"执行了再补失败"）；Pre 故障→拦；**hook 先于审批弹窗**；Post note 不污染 content；Post 拦截不改写成败；失败也触发 Post |

真起进程的测试（`CommandHookTest`）按平台分支（Windows 用 `ping -n` 模拟长任务，
Unix 用 `sleep`）—— **超时逻辑没有平台分支，测试数据有。**

### 8.1 手动冒烟（真跑 REPL）

| 验证点 | 结果 |
|---|---|
| 启动提示 `[提示] 已加载 2 个 hook` | ✅ 两层 hooks.json 装载 + 问题打印通道 |
| `/help` 自动生成 | ✅ 12 条内置命令 + `/commit-style`（技能自动进帮助） |
| `/skills` | ✅ 名字/描述/「项目级 · 来源路径」齐全 |
| `/commit-style` 后提问 | ✅ 「✓ 已加载技能」提示；模型给出的提交信息**按技能正文的 Conventional Commits 格式**——指南真的进了上下文 |
| PostToolUse echo hook | ✅ `⤷ [smoke] PostToolUse hook was here` 作为附注挂在工具结果下 |
| PreToolUse exit 2 拦截 | ⚠ 手动路径未走完（API 余额耗尽 402）—— 由 `ToolRegistryHookTest` 覆盖同一挂接点 |

冒烟夹具（`.clicoding/hooks.json`、`smoke-test.txt`）测完即删；
`.clicoding/skills/commit-style.md` 保留作为技能格式的活例子。

---

## 九、面试 Q&A

**Q：命令模式解决什么问题？你的项目里怎么落的？**
A：把"请求"封装成对象，让调用方对扩展开放、对修改关闭。
我这里每条斜杠命令是一个 `Command` 对象（`name()` + `execute(args, repl)`），
注册进 `CommandRegistry`，加命令 = 注册一行。和工具系统（`Tool`/`ToolRegistry`）
刻意同构 —— 理解一个就理解了另一个。帮助文本从注册表自动生成，
行为和说明不可能再对不上。

**Q：为什么命令对象不持有 Repl，而在 execute 时传入？**
A：为了让组合根的装配顺序自由。构造注入会逼着 Main 在 `new Repl` 之后才能注册命令；
execute 传参则命令对象无状态、可以先建后用。代价是少一层编译期保证，
对纯转发的命令几乎为零。

**Q：观察者模式在你项目里用了几次？**
A：三次。`AgentListener`（Agent 进度回调 UI）、`MessageSink`（子 Agent 输出旁路）、
hook（用户挂横切动作）。共同点是**核心循环不认识具体观察者**，
只朝接口说话 —— 这也是 `agent` 包不依赖 `cli` 包的实现手段。

**Q：hook 自己崩了，你是拦还是放？**
A：看事件语义，不搞统一答案。`PreToolUse` 是把关人，fail-closed ——
关卡坏了不等于关卡撤了，误拦的代价是用户修一下 hook，
漏放的代价是未经检查的写操作落盘，两侧不对称。
`PostToolUse` / `UserPromptSubmit` 是通知/增强，fail-open ——
工具都执行完了拦也拦不回，把故障说清楚继续走。

**Q：怎么区分"hook 说不行"和"hook 坏了"？**
A：`HookDecision` 三态：allow / block / fault。故障单独一档，
调度层（HookRunner）按事件语义裁定后**返回值里的 fault 永远是 false** ——
三态在调度台消化完，调用方只理解两态。
类型能表达的区分越多，下游猜错的机会就越少。

**Q：hook 上下文为什么走 stdin，不放命令行参数？**
A：三个理由 —— 转义（参数里的引号换行是 shell 注入入口）、
长度（命令行有上限）、泄露（`ps` 能看到命令行，看不到 stdin）。

**Q：退出码协议为什么是 0/2/其他？**
A：0 通用成功；1 在 shell 世界常表示"否定结果"（grep 没找到）；
2 留给"有话要说的拒绝"，stderr 是原因。其他退出码 = 故障。
协议的含义由协议定，不由 shell 习惯定 —— 所以 BashTool 对非零退出码宽容
（照常返回 ok），CommandHook 对非零退出码敏感。

**Q：技能和系统提示词的关系？为什么不全塞进去？**
A：技能正文不进 system prompt，常驻的只有名字 + 一行描述。
20 个技能 × 2000 字常驻 = 每轮对话都背着 4 万字。按需加载之后，
用到哪个加载哪个 —— 和上下文压缩是同一个思路的反面：
不是压缩大上下文，而是根本不让它进上下文。

**Q：工具描述是动态的，prompt 缓存怎么办？**
A：`SkillTool.description()` 动态列技能清单，确实会随清单变化失效缓存。
折中是**启动时扫一次、按名排序、之后不变** —— 清单稳定（缓存友好），
改技能要重启（丢缓存的频率降到最低）。

**Q：为什么 PreToolUse 挂在权限检查之前？**
A：用户自设的自动策略先挡住的话，就不用弹审批打断用户。
代价是被权限拒绝的调用也可能跑过 pre-hook（hook 自己有副作用），
这个取舍在注释里写明了。

**Q：PostToolUse 的拦截为什么不把成功改成失败？**
A：副作用已经发生，拦不回 —— 此刻"拦截"只是一条意见。
所以原因追加进 ToolResult 让模型看见，但成败保持事实原样：
事实就是事实，hook 的意见是另一条信息。

**Q：两层配置（用户级/项目级），hook 和技能的合并规则为什么不一样？**
A：技能有名字，撞了就要定优先级，选**覆盖**（项目级胜 —— 版本答案胜过个人习惯）；
hook 没有名字可撞，选**叠加**（都跑）。规则跟着数据的性质走，不是一刀切。

**Q：测试怎么做到不被本机 `~/.clicoding/` 污染？**
A：给装载器加显式双路径重载（`scan(userDir, projectDir)`、`load(userFile, projectFile)`），
测试全在 @TempDir 里造两层。顺带揪出一个设计 bug：`isUserLevel` 硬编码真实家目录，
应该是相对"本次扫描的 userDir"判断 —— 硬编码等于把生产环境的巧合写死进代码。

---

## 十、今日设计决策复盘

| 决策 | 备选 | 为什么这么选 |
|---|---|---|
| 命令对象不持有 Repl | 构造注入 | 装配顺序自由；代价（少一层编译检查）对转发对象为零 |
| Hook 两层（接口 + 外部命令） | 只做一层 | 受众不同：用户要挂 shell，开发者要挂 Java |
| HookDecision 三态 | 两态 + 解析原因字符串 | 故障与拒绝的失败方向相反，必须分开 |
| Pre 故障 fail-closed | 统一 fail-open | 代价不对称：漏放 = 未检查的写操作落盘 |
| Post 拦截只追加 | 改写 success | 副作用拦不回，意见和事实要分开 |
| hook 上下文走 stdin | 命令行参数 | 转义 / 长度 / 泄露 |
| HookRunner 串行化 | 指望调用点加锁 | hook 作者没承诺线程安全，锁放资源侧 |
| 技能注入下一条消息 | 单独烧一轮 | 省一次往返，且指南与任务同上下文 |
| 技能 frontmatter 手写解析 | 引 YAML 库 | 两个字段不值得一个依赖 |
| SkillStore 启动扫一次 | 每次现扫 | 清单稳定 → prompt 缓存友好 |
| 装载器显式路径重载 | 测试改断言 | 测试确定性优先于 API 精简 |
| isUserLevel 实例方法 | 静态 + 硬编码 | "用户级"相对扫描配置，不是相对家目录 |
| ShellSupport 下沉 os 包 | 留在 tool 包 | tool↔hook 包级环；共用设施要放共同底层 |

---

## 十一、明日预告（Day 15）—— 测试 + 打包 + 复盘

第四阶段收尾：

1. **测试策略整理** —— 单测边界在哪、哪些靠真起进程的集成测试
2. **shade 打包** —— `mvn package` 出可执行 jar，别人拿到就能跑（里程碑 M5）
3. **README + 面试题汇总** —— 十五天的东西怎么讲成一个故事
4. **遗留清理** —— `docs/CODE-REVIEW.md` 里还挂着的项（如 `/sessions --clean`）
