# Day 15：测试 + 打包 + 复盘（第四阶段收官）

> 今日主线：**把"能跑"变成"能交付、能讲、能守住"。**
> 功能在 Day 14 已经齐了，今天补三块收尾能力：
> ① 会话清理（结案 R3-P3-4）② 可执行 fat jar（里程碑 M5）
> ③ 测试策略与面试材料整理 —— 再用一次全量验证收口。

---

## 一、今天做了什么

| # | 事项 | 产出 |
|---|---|---|
| 1 | `/sessions --clean` 保守版 | `SessionStore.delete` + 两步式命令 + 4 条回归测试，结案 R3-P3-4 |
| 2 | shade 打包（M5） | pom 加 maven-shade-plugin，`java -jar target/clicoding.jar` 可直接跑 |
| 3 | 启动脚本改造 | `run.cmd` / `run.sh` 优先跑 fat jar，没打包则退回 `exec:java` |
| 4 | README.md | 仓库门面：定位、快速开始、架构、扩展点、15 天索引 |
| 5 | INTERVIEW.md | 30 秒 / 3 分钟讲法 + 跨天高频题 + 深挖地图 |
| 6 | 文档收官 | CODE-REVIEW 挂账处置、ROADMAP 15/15、ARCHITECTURE 速查表同步 |

**明确不做**：R7-D-1（中断后 `get` 剩余 future，当前不可达）、R7-D-2（子 Agent token 用量不可见）。
收尾日不引入新风险 —— 理由写在 [CODE-REVIEW.md](CODE-REVIEW.md) 的待办条目里。

---

## 二、`/sessions --clean` 的设计取舍

### 2.1 为什么要它

会话目录**只增不减**：每次 `/resume` 都复制一份完整历史（这样每个文件自包含，
删任何一个都不影响其他）。Day 10 的取舍是"目录不会撑爆，先手动删文件"，
Day 14 本该补命令却排到了今天。现在结案。

### 2.2 交互：两步式，不搞交互式二次确认

```
/sessions --clean          → 只预览：列出候选 + 总数 + 总大小，提示加 --yes
/sessions --clean --yes    → 真删：逐个删除，报告"删除 N 个会话，释放 X"
```

**为什么不是"删之前问一句 y/n"？** 三个理由：

1. **命令对象保持无状态**。`Command.execute` 不读 stdin —— 一旦开始读终端输入，
   命令就没法脱离 Repl 单测，和 Day 14「命令是纯转发」的定位冲突。
2. **危险操作显式确认**。呼应权限系统的"空回车 = 拒绝"：
   预览是免费的，破坏性动作必须带上明确的旗标。
3. **测试不需要模拟终端输入**。预览 / 删除是两个纯函数式入口，断言直写。

### 2.3 删除放在哪一层

放在 **`SessionStore.delete(id)`**（数据层），不放在 Repl：

- 删文件本来就是存储层的职责，Repl 只该决定"删哪些、要不要删"；
- id 穿越防御可以**复用已有的 `fileOf(id)`**（空 id / 带 `\` `/` / 越界都返回 null，
  上层抛 `IllegalArgumentException`）—— 同一套防御不写第二遍；
- 顺带删 `sub/<id>/` 旁路记录目录。子 Agent 记录从属于会话，单看不自包含，
  留着就是孤儿；别的会话的 `sub/` 不受影响。

返回值是**释放的字节数**：不存在返回 0（幂等），存在的按文件大小累加，
`sub/` 目录递归统计。用户能看见"释放了多少"，比只说"删完了"更有信息量。

### 2.4 候选集合：绝不删当前会话

候选 = `resumeCandidates()`，它天然**排除当前正在写的会话** ——
句柄还开着，删了要么报错要么留下半截文件。`--no-session` 启动时也能清理
（清理的是历史文件，与本次是否记录无关）。

### 2.5 回归测试（`SessionStoreTest` 新增 4 条）

| 测试 | 守的是什么 |
|---|---|
| `deleteRemovesTheSessionFile` | 文件真的消失 + 返回字节数 ≥ 文件大小 + 列表为空 |
| `deleteIsIdempotentForMissingSessions` | 删不存在的返回 0，不抛异常 |
| `deleteRejectsPathTraversal` | `../outside`、`a/b`、`..\\outside`、空串全部抛 `IllegalArgumentException` |
| `deleteAlsoRemovesSubAgentRecords` | 自己的 `sub/<id>/` 被删、**别人的 sub 不受影响** |

---

## 三、shade 打包：每个配置为什么（里程碑 M5）

`mvn package` 要产出**一个能 `java -jar` 直接跑的 fat jar**，
依赖是 Jackson + JLine，本身不复杂，但 fat jar 有三个经典坑：

```xml
<transformer implementation="...ManifestResourceTransformer">
    <mainClass>com.clicoding.Main</mainClass>
</transformer>
```
**为什么**：合并后的 jar 里 Manifest 不会自己知道入口是谁。
`Main-Class` 必须显式写进去，`java -jar` 才有处可去。

```xml
<transformer implementation="...ServicesResourceTransformer"/>
```
**为什么**：JLine 用 `ServiceLoader` 加载终端 Provider，每个依赖 jar 都可能带
`META-INF/services/*`。**不合并就互相覆盖**，运行期抛 `ServiceConfigurationError` ——
编译期完全看不见，调试极隐蔽。这是 shade 相对 assembly 最值钱的一条。

```xml
<filter>
    <artifact>*:*</artifact>
    <excludes>
        <exclude>META-INF/*.SF</exclude>
        <exclude>META-INF/*.DSA</exclude>
        <exclude>META-INF/*.RSA</exclude>
    </excludes>
</filter>
```
**为什么**：依赖 jar 可能带签名文件。合并进 fat jar 后签名不再匹配，
JVM 直接抛 `SecurityException`。本项目不验证依赖签名，丢掉残留即可。

其余两个决定：

- **用 shade 不用 assembly**：shade 在字节码层合并，能顺手处理 Manifest 与
  services 合并；assembly 只是打 zip，这两个坑要自己填。
- **`finalName` 保持 `clicoding`**：产出 `target/clicoding.jar`，启动脚本按这个名字找。

### 启动脚本为什么改成"优先跑 jar"

```bash
if [ -f target/clicoding.jar ]; then
    exec java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar target/clicoding.jar "$@"
fi
exec mvn -q compile exec:java "$@"
```

- **打过包就直跑 jar**：跳过 Maven JVM 启动 + 增量编译，冷启动明显更快；
- **没打过包退回 `exec:java`**：clone 下来不用先 `mvn package` 也能跑；
- **`-Dstdout.encoding=UTF-8`**：Windows 上直接 `java -jar` 时 stdout 默认用系统代码页，
  中文会乱码（和 day01 讲的是同一类问题，只是触发点从 Maven JVM 换成了 java 启动器）；
- `run.cmd` 的 `chcp 65001` **保留** —— 它管的是控制台代码页，和 JVM 侧的
  `stdout.encoding` 是两道闸，缺一道都可能乱码。

---

## 四、测试策略整理

### 4.1 按"谁在跑"分四层

| 层 | 代表测试类 | 手法 | 为什么放这层 |
|---|---|---|---|
| 纯逻辑单测 | `CommandRegistryTest` / `HookRunnerTest` / `SkillStoreTest` | 无 IO，算与印分开 | 快、稳、失败信息精确到逻辑分支 |
| `@TempDir` 文件系统 | `FileToolsTest` / `SessionStoreTest` / `TranscriptTest` | 双路径重载、`-Duser.home` 隔离 | 文件语义必须真读真写才算数，但要隔离不污染仓库 |
| 真起进程 | `BashToolTest` / `CommandHookTest` | **平台分支只在测试数据** | 进程语义（超时/退出码/环境清理）没法 mock，mock 了等于没测 |
| ScriptedProvider 链路 | `AgentLoopTest` / `SessionRecordingTest` / `ToolRegistryHookTest` | 假 LLM 走真链路 | 模型输出不可控，但"模型说了 X 之后系统会做什么"完全可测 |

**设计原则：测可以确定的部分，把不可确定的部分换成脚本。**
工具执行、权限决策、压缩算法、记录格式都是确定的；模型说了什么不确定。
真 LLM 只做手动冒烟，不进测试。

### 4.2 手法清单（都是被真实缺陷逼出来的）

1. **把询问器换成"一律拒绝"再断言它被调用过** —— 证明权限真的走到了，
   而不是"看起来像走了"。改权限逻辑必跑。
2. **`AtomicBoolean` 断言副作用没发生** —— 比断言返回值强：
   "没被调用"和"被调用了但没生效"是两回事。
3. **`CyclicBarrier` 证明真并发** —— 两个线程同时到达才放行，
   单线程跑两遍不算并发测试。
4. **断言写文档宣称的值** —— 文档说 30K 截断、说 0700 权限，就测那个值。
   文档与代码不符是最难被发现的缺陷。
5. **断言用户可观察的事实** —— 文件真的消失了、输出真的包含那句话，
   而不是断言私有字段的状态。
6. **平台分支只在测试数据** —— 被测逻辑不分平台，平台差异推到测试参数里，
   否则 Windows 上跑不了一半用例。
7. **坏输入当一等公民** —— 半截 JSONL、坏 frontmatter、越界 id、未知参数，
   每个都配一条测试。Day 10 的"连续坏行"边界就是这么抓出来的。

### 4.3 不测什么

- **Repl 的 UI 渲染**：颜色、光标、行编辑是终端实现细节，测它等于测 JLine。
- **真实 LLM 输出**：不可复现、要花钱、失败了不知道是提示词还是网络。
  需要验证链路时用 `ScriptedProvider`。
- **第三方库本身**：Jackson 解析、JLine 行为不在本项目契约里。

---

## 五、15 天复盘（每阶段一条主线）

| 阶段 | 主线 | 一句话 |
|---|---|---|
| Day 1-3 地基 | **能说话** | 分层 + 适配器 + SSE 流式，核心不绑终端 |
| Day 4-8 工具 | **能动手** | 工具契约 + ReAct 循环 + 必经之路的执行入口 |
| Day 9-12 工程化 | **能用** | 权限、会话、压缩、提示词 —— 全是失败方向 |
| Day 13-15 进阶 | **能扩展、能交付** | 子 Agent、命令/Hook/Skill、测试与打包 |

四个台阶对应的面试话术见 [INTERVIEW.md](INTERVIEW.md)。

回头看，**贯穿全程的只有两件事**：

1. **每个失败分支都选定了方向**（放行还是拦截、降级还是报错），
   而不是等它崩了再补。
2. **每个扩展点都挂在绕不过的位置**（工具执行入口、组合根注册、目录结构隔离），
   而不是"约定大家自觉"。

---

## 六、面试 Q&A（今日部分）

**Q：为什么选 shade 而不是 assembly？**
> shade 合并依赖时顺手处理 Manifest 与 `META-INF/services` 合并；
> assembly 只是归档，这两个坑要自己填。fat jar 的经典故障（`ServiceConfigurationError`、
> 签名 `SecurityException`）都出在这两处。

**Q：`--clean` 为什么要 `--yes` 二次确认，而不是交互式问 y/n？**
> 命令对象保持无状态、不读 stdin，才能脱离终端单测；危险操作靠显式旗标确认，
> 呼应权限系统"空回车 = 拒绝"的取舍。

**Q：删除会话为什么顺带删 `sub/<id>/`？**
> 子 Agent 记录从属于父会话，单看不自包含。留着就是孤儿，
> 而且会让"这个目录里有什么"变成一个没有答案的问题。

**Q：你的测试怎么绕开"必须真调模型"？**
> 四层分工，最后一层用 `ScriptedProvider` 脚本化模型输出、走完整链路。
> 模型说的话是输入数据，不是被测对象 —— 被测的是"系统接到这句话之后做什么"。

---

## 七、项目现状与已知边界

**测试基线**：371 条全绿（1 条 POSIX 权限测试在 Windows 上 skip）。
`mvn package` 产出 `target/clicoding.jar`，`java -jar` 可直接运行。

**保持待办、收尾日不动核心代码的两项**（详见 [CODE-REVIEW.md](CODE-REVIEW.md)）：

| 项 | 现象 | 为什么不动 |
|---|---|---|
| R7-D-1 | `ToolRunner.await` 恢复中断标志后继续 `get()` 剩余 future，会拿到伪造的"被中断" | 全项目目前没有中断源（3 处 `interrupt()` 全是"恢复"）。加"取消任务"时会立刻显形，到那时连同取消机制一起设计 |
| R7-D-2 | 子 Agent 的 token 用量只记在自己的临时 `Conversation`，用户看不到 | 要给 `Report` 加字段 + 记录文件加事件类型，改动面不小且不影响正确性 |

**其他已知边界**：

- `CLAUDE.md` 修改后需要重启才生效（提示词在启动时组装一次）；
- 会话记录包含提问/回答/工具读到的内容，处理敏感项目用 `--no-session`；
- 不读 `.gitignore`，搜索忽略清单是固定规则（day08 有详述）；
- glob 的 `**` 语义已按"零层或多层"展开修正（day08 / R2 顺带修复）。

---

## 八、明日预告

无 —— Day 15 是 15 天计划的最后一天。后续可选方向：

- 接 Anthropic 协议（验证 `LlmProvider` 适配器的扩展性）；
- 加"取消当前任务"（顺带结案 R7-D-1）；
- 把 Repl 换成 Web 界面（验证核心不绑终端的分层承诺）。
