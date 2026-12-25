# Day 4 —— 工具抽象与函数调用协议

> 目标：让程序从"能说"变成"能动手"。
> 今天不构成循环（那是 Day 5），但要**完整打通协议链路**：
> 发出工具定义 → 模型请求调用 → 我们解析并执行。

---

## 一、今天做了什么

| 类型 | 文件 | 职责 |
|---|---|---|
| 新增 | [llm/ToolCall.java](../src/main/java/com/clicoding/llm/ToolCall.java) | 模型发起的调用请求 |
| 新增 | [llm/ToolDefinition.java](../src/main/java/com/clicoding/llm/ToolDefinition.java) | 发给模型的工具说明书 |
| 新增 | [tool/JsonSchema.java](../src/main/java/com/clicoding/tool/JsonSchema.java) | 参数 Schema 的链式构造器 |
| 新增 | [tool/Tool.java](../src/main/java/com/clicoding/tool/Tool.java) | **工具契约（核心抽象）** |
| 新增 | [tool/ToolResult.java](../src/main/java/com/clicoding/tool/ToolResult.java) | 执行结果 |
| 新增 | [tool/ToolRegistry.java](../src/main/java/com/clicoding/tool/ToolRegistry.java) | 注册中心 + 统一执行入口 |
| 新增 | [tool/impl/ReadFileTool.java](../src/main/java/com/clicoding/tool/impl/ReadFileTool.java) | 第一个真实工具 |
| 新增 | [ToolProtocolTest.java](../src/test/java/com/clicoding/llm/openai/ToolProtocolTest.java) | 协议契约测试（11 条） |
| 修改 | [ChatMessage](../src/main/java/com/clicoding/llm/ChatMessage.java) / [ChatRequest](../src/main/java/com/clicoding/llm/ChatRequest.java) / [ChatResponse](../src/main/java/com/clicoding/llm/ChatResponse.java) | 支持 tool 相关字段 |
| 修改 | [LlmProvider](../src/main/java/com/clicoding/llm/LlmProvider.java) | 接口演化：新增带 tools 的重载 |
| 修改 | [OpenAiCompatibleProvider](../src/main/java/com/clicoding/llm/openai/OpenAiCompatibleProvider.java) | 发送 tools、解析 tool_calls（**含流式分片拼接**） |
| 修改 | [Repl](../src/main/java/com/clicoding/cli/Repl.java) / [Output](../src/main/java/com/clicoding/cli/Output.java) | 工具调用展示、`/tools` 命令 |

**实测结果**（真实运行，非模拟）：

```
你 › 读取 pom.xml，告诉我这个项目用了哪些依赖
│ I'll read the pom.xml file to check the project's dependencies.

· 模型请求调用 1 个工具
  → read_file  path=pom.xml
  ✓ 返回 80 行 / 3041 字符  ·  1ms
    1	<?xml version="1.0" encoding="UTF-8"?>
    2	<project xmlns="http://maven.apache.org/POM/4.0.0"
    3	         xmlns:xsi="http://www.w3.org/2001/XMLSchema-insta…
    4	         xsi:schemaLocation="http://maven.apache.org/POM/4…
    5	    <modelVersion>4.0.0</modelVersion>
    6	
    … 还有 75 行
```

**注意这里发生了什么**：模型自己决定要读 `pom.xml`，自己构造了参数 `{"path": "pom.xml"}`，
我们执行后拿到了真实内容。**没有人写"如果用户问依赖就去读 pom"这样的代码** ——
这个决策完全由模型做出。

---

## 二、核心原理：函数调用（Function Calling）

### 2.1 一个必须先破除的误解

> **模型从来不执行任何东西。**

它做的事只有一件：**输出文本**。所谓"工具调用"，本质是模型输出了一段
特定格式的文本，我们的代码识别这段文本后去执行，再把结果作为新的文本喂回去。

```
模型看到的              模型输出的                    我们做的
┌──────────────┐      ┌──────────────────────┐    ┌──────────────┐
│ 工具定义      │      │ tool_calls: [        │    │ 执行 read_file│
│ 用户问题      │ ───▶ │   {name: read_file,  │──▶ │ 拿到文件内容  │
│ 历史对话      │      │    arguments: {...}} │    │              │
└──────────────┘      │ ]                    │    └──────────────┘
                      └──────────────────────┘
```

**所以"Agent 的能力上限"= "工具集的设计"**。模型再聪明，也只能在
我们给的这些工具里选择。这就是为什么 MCP（协议化工具）这么重要 ——
它让工具可以跨程序共享，等于给所有 Agent 扩充能力。

### 2.2 模型是怎么学会"在什么时候输出这段文本"的？

分两步：

**① 训练阶段**：厂商构造大量样本 ——
给定（对话上下文 + 工具定义），标注"应当调用哪个工具、参数是什么"，
用这些数据微调模型，让它学会这种映射。

**② 推理阶段**：我们把工具定义随请求发过去。模型读到后，
如果判断需要动手，就输出 `tool_calls` 结构而不是普通文本。

**③ 约束解码（Constrained Decoding）**：这一步很多人不知道。
模型开始输出工具调用后，服务端会施加**语法约束**，
保证产出的 `arguments` 一定是合法 JSON —— 逐 token 过滤掉会破坏 JSON 结构的候选词。

这就解释了 Day 4 遇到的一个现实问题：**为什么模型偶尔还是会产出坏 JSON？**
因为约束解码只保证"语法合法"，不保证"符合你的 Schema"。
它可能给你一个合法的 JSON，但字段名对不上、类型错了。
**约束解码解决的是"能不能解析"，不是"对不对"。**

### 2.3 谁在决定模型调不调用工具？—— 描述

这是今天最值钱的一条经验：

> **模型完全靠 `description` 的自然语言来判断该不该用这个工具。**

它没有别的手段。不看代码、不看实现，只看那段文字。

所以会出现这两类典型故障：

| 描述的问题 | 后果 |
|---|---|
| 太笼统（"读取文件"） | 模型不知道它和 `glob` / `grep` 的区别，选错工具 |
| 没写限制 | 模型拿它去读二进制文件、读 10 万行的日志 |

**实践中，调优工具描述带来的成功率提升，往往比调优代码更大。**
所以写 `description()` 时要当成提示词工程来做，而不是随便写一句。

本项目 `read_file` 的描述里，每条限制都对应一个模型可能犯的错：

```
读取指定文件的文本内容，返回带行号的结果。
用于查看源码、配置文件、日志等文本文件。        ← 说清"什么时候用"
默认最多读取前 2000 行，可用 limit 参数调整。    ← 说明默认行为
注意：不能读取二进制文件；读取大文件时请配合 offset/limit 分段读取。  ← 写清限制
```

### 2.4 光给工具还不够：还需要提示词兜底

Day 4 实测发现一个现象：**只把工具定义发过去，模型经常不用它**。

比如问"这个项目用了哪些依赖"，模型可能直接开始编一段看起来合理的回答，
而不是去读 `pom.xml`。这不是模型笨，而是它**不知道"应该先查证再回答"**这条策略。

所以 system prompt 里补了一段：

```
工具使用规则：
- 当问题涉及真实的文件内容或项目结构时，主动调用工具去查看，不要凭猜测回答。
- 每次调用工具前，先用一句话说明你打算做什么。
- 如果工具返回错误，根据错误信息调整参数重试，而不是放弃。
```

> **【重要认知】工具定义解决"能不能用"，提示词解决"该不该用"。两者缺一不可。**
> 这是 Agent 开发里最容易忽视的一环 —— 以为给了工具就万事大吉。

实测中模型确实先在正文里说了一句 "I'll read the pom.xml file..."，然后才发出调用 ——
说明提示词里的第二条生效了。**这种"先说明意图再动手"的行为很重要**，
它让用户能跟上 Agent 的思路，而不是看着一堆工具调用发懵。

### 2.5 JSON Schema：把歧义从源头掐死

Schema 是**结构化的契约**。它的价值可以用一个例子说清：

想表达"按修改时间还是按名字排序"：

| 方式 | 模型可能产出 | 结果 |
|---|---|---|
| 自然语言描述 | `"time"` / `"mtime"` / `"modified"` / `"修改时间"` | 都要写兼容代码 |
| **枚举 Schema** | 只能是 `"mtime"` 或 `"name"` | 零歧义 |

```json
{
  "type": "object",
  "properties": {
    "sortBy": { "type": "string", "enum": ["mtime", "name"] }
  }
}
```

> **可背诵的经验：凡是取值有限的参数，一律用枚举而不是字符串。**

注意一个初学必踩的点：**`required` 是独立的数组，不是属性里的布尔值**。

```json
{
  "properties": { "path": {...}, "limit": {...} },
  "required": ["path"]          ← 在这里，不在 properties 里面
}
```

---

## 三、设计：三个关键决策

### 3.1 决策一：工具失败不抛异常，而是返回失败结果

这是今天最重要的设计决策。

```java
// 工具内部
if (!Files.exists(path)) {
    return ToolResult.error("文件不存在：" + path);   // ← 不是抛异常
}
```

**为什么？** 因为失败的处置权应该交给模型：

```
模型：调用 read_file("pom.xml")
我们：执行 → 文件不存在

方案 A（抛异常）：Agent 循环中断，用户看到报错，任务终止
方案 B（返回 error）：把"文件不存在"喂回模型
                      → 模型自己改成 read_file("pom.xml.bak")
                      或先调用 glob 找正确路径
```

**方案 B 才是 Agent 该有的样子。** 一个不会从错误中恢复的 Agent，
只能在理想路径上工作 —— 而真实任务里"第一次就猜对路径"的概率并不高。

所以错误处理的边界划在这里：

| 类型 | 例子 | 处理 |
|---|---|---|
| **可预期的失败** | 文件不存在、命令非零退出、参数不合法 | `ToolResult.error` |
| **程序缺陷** | 空指针、类型转换错误 | 抛异常（由 Registry 兜底） |

前者是"任务的一部分"，后者是"我们的 bug"。**混为一谈会让 Agent 要么太脆弱，要么把 bug 藏起来。**

### 3.2 决策二：不用反射自动生成 Schema

框架里常见的做法是在方法上打注解，扫描后自动生成 Schema：

```java
@Tool(description = "读取文件")
String readFile(@ToolParam(description = "路径") String path) { ... }
```

看起来更省事。我们选了**显式声明**（每个工具自己返回 `Map`）。
理由是四条实打实的代价：

**① 参数名依赖 `-parameters` 编译参数**

这是反射方案最经典的坑。`javax.lang.model` 之外，
**Java 在编译时默认会丢掉方法参数的真实名字**，反射拿到的会是 `arg0`、`arg1`。
必须显式加 `-parameters` 编译参数才能拿到真名。

也就是说，Schema 的正确性依赖一个**容易被遗忘的编译配置**。
一旦哪个模块漏了，模型收到的参数名就是 `arg0` —— 而且不会报错，只是模型从此调不对参数。
**这类"静默失败"是最贵的 bug。**

**② 表达力受限**

复杂的 JSON Schema 特性很难用注解优雅表达：
`oneOf` / `anyOf`、嵌套对象、条件必填（"当 type=file 时 path 必填"）……
注解方案要么做不了，要么需要发明一套复杂的元注解体系。

**③ Schema 与 Java 类型绑死**

同一个工具无法为不同场景提供不同的 Schema。
比如给能力弱的模型更简化的 Schema、给强模型更完整的 Schema —— 用反射就做不到了。

**④ 编译期看不见最终产出**

Schema 是个运行时才生成的东西，出问题时只能靠打日志。
显式声明则是一个**可以直接单元测试的纯函数**（我们今天就是这么做的）。

> **主流 Agent（Claude Code、MCP 生态）都用显式声明。**
> 这不是保守，而是因为工具描述本身就是需要反复调优的资产 ——
> 把它摊开写，比藏在注解里更好维护。

### 3.3 决策三：工具调用必须"可见"

每次工具调用都会打印出来：

```
  → read_file  path=pom.xml
  ✓ 返回 80 行 / 3041 字符  ·  1ms
```

这不只是好看。**Agent 在没人看见的情况下执行命令、修改文件，是无法接受的**：

- 用户不知道它在干什么 → 无法判断该不该打断
- 出了问题无法归因 → 是模型的决策错，还是工具实现错？
- 无法审计 → 这些日志是事后唯一的证据链

Day 9 加权限审批时，这个展示会成为审批界面的基础。

---

## 四、技术难点：流式下的 tool_calls 分片

**这是今天最技术性的一段，也是真实项目里必踩的坑。**

文本流可以"收到一段显示一段"。但工具调用的 `arguments` 是 JSON，**拼完之前根本无法解析**。

真实数据长这样（一次 `read_file` 调用被切成 3 片）：

```json
{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1",
             "function":{"name":"read_file","arguments":""}}]}}]}

{"choices":[{"delta":{"tool_calls":[{"index":0,
             "function":{"arguments":"{\"pa"}}]}}]}

{"choices":[{"delta":{"tool_calls":[{"index":0,
             "function":{"arguments":"th\":\"pom.xml\"}"}}]}}]}
```

**三条规则**：

| 规则 | 说明 |
|---|---|
| `index` 是**分组键** | 并行调用多个工具时，不同 index 的分片会**交错到达**，必须分开累积 |
| `id` 和 `name` **只出现在首片** | 后续分片里是**字段缺失**，不是空字符串 |
| `arguments` 要**字符串拼接** | 不是覆盖 —— 它们是同一个 JSON 的不同片段 |

第二条最容易写错。看这个判断：

```java
// ❌ 错：asText("") 在字段缺失时返回 ""，无法区分"没这个字段"和"字段是空串"
if (!delta.path("id").asText("").isEmpty()) { ... }

// ✅ 对：明确判断"存在且非 null"
if (delta.hasNonNull("id")) { ... }
```

用错会导致 `id` 被后续分片覆盖成空串 —— 然后工具结果回传时配对失败，
模型彻底懵掉，而且**不报任何错**。

还有一个细节：**累积器用 `TreeMap` 而不是 `HashMap`**。
因为并行工具的执行顺序会影响副作用结果（先写文件再读 vs 反过来），
`HashMap` 的遍历顺序在不同 JVM 版本下都可能不同。
**凡是顺序会影响结果的地方，必须用有序容器显式固定住。**

---

## 五、接口演化：两种手法

Day 4 需要给 `LlmProvider` 增加 `tools` 参数。**已发布的接口只能加不能改**，
这里演示了两种加的方法：

**手法一：加默认实现（Day 2 用过）**

```java
default ChatResponse chatStream(List<ChatMessage> messages, StreamCallback callback) {
    ChatResponse response = chat(messages);     // 降级：非流式 + 一次性回调
    callback.onToken(response.content());
    return response;
}
```
老实现类不用改一行代码就能继续工作，只是没有流式效果。

**手法二：新增重载，把老方法降级为委托（今天用的）**

```java
ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools);  // 新能力

default ChatResponse chat(List<ChatMessage> messages) {                     // 老入口
    return chat(messages, List.of());
}
```
老调用点语义完全不变，新功能通过新方法暴露。
比"直接给老方法加参数"好 —— 后者会让所有调用点编译失败，
而且对不需要工具的场景，多传一个 `List.of()` 是纯粹的噪音。

> **面试延伸**：JDK 里 `List.of()` 与 `Arrays.asList()` 并存、
> `String.repeat()` 而不是改构造函数，都是同一思路。
> **已发布的 API 是契约。**

---

## 六、如何验证今天的成果

验证分三层，**由浅入深，每层能发现的问题类型不同**。

### 第一层：自动化测试（秒级，无成本）

```bash
mvn test
```

期望：`Tests run: 11, Failures: 0, Errors: 0`

这 11 条守的是**协议契约**（序列化格式、`null` vs `""`、流式分片拼接、并行调用不串台）。
它们不测业务逻辑，只测"我们和服务端之间的约定有没有被破坏"。

**为什么这类测试最值得写？** 因为协议错了不会编译报错、不会抛异常 ——
只是行为悄悄不对。手工点几下很难发现，测试却能一眼锁定。

### 第二层：端到端手工验证（对照预期结果）

开 debug 模式运行：

```cmd
:: Windows
set CLICODING_DEBUG=1 && run.cmd
```

```bash
# Git Bash / macOS / Linux
CLICODING_DEBUG=1 ./run.sh
```

然后按这张表逐条验证：

| # | 输入 | 预期 | 验证的是 |
|---|---|---|---|
| 1 | `/tools` | 列出 `read_file` + `[只读]` 标记 | 注册中心、`isReadOnly` |
| 2 | `读取 pom.xml，告诉我用了哪些依赖` | `→ read_file  path=pom.xml` 后跟 `✓ 返回 80 行` | **主链路** |
| 3 | `读取 nowhere.txt 这个文件的内容` | `✗ 文件不存在：...` + 提示行，**程序不崩溃** | 错误路径 |
| 4 | `你好` | 直接回答，**没有 `→ ` 开头的行** | 不误触发工具 |
| 5 | `/context` | 消息数正确递增，结构正常 | 历史管理 |

第 3 条最重要 —— 它验证的是"工具失败不会让程序挂掉"。
第 4 条容易被忽略，但它证明"不是所有输入都会触发工具调用"。

### 第三层：看报文原文（唯一能证实"发出去的字节正确"的手段）

`CLICODING_DEBUG=1` 会把与服务端之间的**原始报文**打到 stderr，
每行带 `[debug]` 前缀，不污染正常界面输出。

因为输出很长，建议重定向到文件再慢慢看：

```bash
CLICODING_DEBUG=1 ./run.sh 2> debug.log
```

**要看三个东西**：

**① 请求体里有没有 `tools` 字段**

```json
{"model":"deepseek-chat","messages":[...],
 "tools":[{"type":"function","function":{"name":"read_file",...}}],
 "stream":true,"stream_options":{"include_usage":true}}
```
没有 `tools` → 模型根本不知道有工具可用，会一直纯聊天且不报错。

**② 消息里有没有混入多余字段**（今天真踩到了，见下）

**③ 流式响应的分片长什么样**

```json
{"delta":{"tool_calls":[{"index":0,"id":"call_00_zNn...","function":{"name":"read_file","arguments":""}}]}}
{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{"}}]}}
{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\""}}]}}
{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"path"}}]}}
...
```

实测数据里，`{"path": "nowhere.txt"}` 这个 24 字符的参数被切成了 **12 片**，
每片一个或几个 token —— 这就是"必须拼完才能解析"的直观证据。

### 实测中抓到的真实 bug

第三节的验证（看报文原文）**当场抓到一个我自己写的 bug**：

```json
{"role":"user","content":"你好","empty":false}
                                   ^^^^^^^^^^^^^ 协议里没有这个字段
```

**成因**：`ChatMessage` 里有一个便利方法

```java
public boolean isEmpty() { return content == null || content.isBlank(); }
```

它符合 **JavaBean 的 `isXxx()` getter 命名约定**，Jackson 据此认为
"这个类有一个叫 `empty` 的布尔属性"，于是把它序列化进了请求体。

**为什么能藏这么久？** 因为服务端会忽略未知字段 ——
**不报错、不警告、HTTP 200**。代价是每条消息每轮多付几个 token。

**修复**：加 `@JsonIgnore`，并补一条测试把它钉死：

```java
assertEquals(2, json.size(), "消息体只该有 role 和 content 两个字段");
assertFalse(json.has("empty"));
```

**这件事的三条启示**：

1. **"能编译通过"和"发出去的字节正确"是两回事** ——
   JavaBean 的隐式约定会悄悄扩大序列化范围
2. **序列化边界必须用报文验证，不能靠读代码推断** ——
   我写这个类的时候完全没意识到 `isEmpty()` 会被序列化
3. **抓不到的 bug 比抓得到的贵得多** —— 这个 bug 是我在"看原文"这一步才发现的，
   而它已经在前面几轮验证里静默发生过很多次了

> 顺便：这次也印证了 Day 3 的一个观察 ——
> 响应里出现了 `"prompt_tokens_details":{"cached_tokens":256}`，
> 说明**服务端确实在做 prompt 缓存**。这正是 Day 12 要优化的方向。

---

## 七、面试 Q&A

**Q1：函数调用的原理是什么？模型真的"调用"了函数吗？**

不。**模型只输出文本，从不执行任何东西。** 所谓工具调用，是模型输出了一段
特定格式的文本（`tool_calls` 结构），客户端识别后执行，再把结果作为新消息喂回去。

流程：
1. 请求里带上工具定义（名字、描述、参数 Schema）
2. 模型判断需要动手，输出 `tool_calls` 而不是普通文本
3. 客户端解析、执行工具
4. 结果以 `tool` 角色消息回传
5. 模型看到结果，继续决策

**关键推论**：Agent 的能力上限 = 工具集的设计。模型再强，
也只能在我们给的工具里选择。

**Q2：模型怎么知道该调用哪个工具？**

完全靠**自然语言描述**。它看不到工具的实现代码，只看 `description`。

所以工具描述是**提示词工程的一部分**，需要反复调优：

- 说清"做什么"和"什么时候用"，两者缺一不可
- 有重叠的工具要写明分工（"找文件用 glob，找内容用 grep"）
- 写明副作用（"会覆盖已有内容"）
- 适度精简 —— 每个工具的描述都是每轮都发的固定 token 开销

**Q3：为什么 `arguments` 是 JSON 字符串而不是 JSON 对象？**

协议如此。服务端**不解析参数的语义**，只当字符串搬运 ——
因为参数长什么样是客户端和模型之间的约定，服务端无需理解。

对我们的影响：**必须在工具层的边界处解析它**，而且必须防御性地解析 ——
模型产出的 JSON 偶尔不合法（多余逗号、单引号、双重编码）。

**Q4：约束解码（Constrained Decoding）是什么？**

模型输出工具调用时，服务端施加语法约束，逐 token 过滤掉会破坏 JSON 结构的候选词，
保证产出的 `arguments` 一定是合法 JSON。

**但它只保证"语法合法"，不保证"符合你的 Schema"** ——
字段名可能对不上、类型可能错。
所以参数校验仍然是客户端的责任。

**Q5：工具执行失败了，该抛异常还是返回错误？**

**可预期的失败返回错误结果，程序缺陷才抛异常。**

- 文件不存在、命令非零退出、参数不合法 → `ToolResult.error`
- 空指针、类型转换错误 → 抛异常

因为**失败的处置权应该交给模型**：把"文件不存在"喂回去，
模型会自己改用别的路径重试 —— 这就是 Agent 的自我纠错能力。
抛异常则直接中断循环，一个不会从错误中恢复的 Agent 只能在理想路径上工作。

**Q6：为什么不用反射自动生成 JSON Schema？**

四条理由：

1. **参数名依赖 `-parameters` 编译参数** —— Java 默认会丢掉方法参数真名，
   反射拿到的是 `arg0`。漏配就静默失效
2. **表达力受限** —— `oneOf`、嵌套对象、条件必填很难用注解表达
3. **Schema 与 Java 类型绑死** —— 无法为不同场景提供不同 Schema
4. **编译期看不见产出** —— 显式声明是个可测试的纯函数

（Java 里这些坑具体表现为：`Method.getParameters()` 返回的 `Parameter.getName()`
只有在编译时加了 `-parameters` 才是真名，否则是 `arg0`。）

**Q7：流式模式下工具调用有什么坑？**

`arguments` 是**分片到达**的，拼完才能解析。三条规则：

1. `index` 是分组键，并行调用时不同 index 分片**交错到达**
2. `id` 和 `name` **只在首片出现**，后续是字段缺失（不是空串）
3. `arguments` 要**字符串拼接**，不是覆盖

第 2 点最容易写错：用 `asText("")` 判空会把"字段缺失"和"空串"混为一谈，
导致 `id` 被覆盖成空串，后续结果配对失败且不报错。

**Q8：为什么工具定义每轮都要发？不能只在第一轮发吗？**

不能。**LLM API 是无状态的** —— 服务端不保存任何对话状态，
每次请求都是独立的。模型不会"记得"上一轮你告诉过它有哪些工具。

代价是：工具定义的 token 每轮都要付一次。
10 个工具的描述可能有 2000 token，哪怕这轮用不上。

**这就是 Day 12 prompt 缓存的优化点**：工具定义是固定前缀，
很适合被缓存命中，能显著降低成本。

---

## 八、今日设计决策复盘

| 决策 | 选择 | 理由 |
|---|---|---|
| 工具失败 | **返回错误结果**，不抛异常 | 处置权交给模型，让 Agent 能自我纠错 |
| `isReadOnly()` 默认值 | **`false`**（有副作用） | 忘了声明的工具会触发审批 —— 麻烦但安全 |
| Schema 生成 | **显式声明**，不用反射 | 表达力、可测试性、`-parameters` 陷阱 |
| 工具注册 | **显式 `register()`**，不扫描 classpath | 启动快、顺序确定、依赖显式 |
| 存储容器 | `LinkedHashMap` | 注册顺序稳定 → prompt 缓存友好 |
| 流式累积器 | `TreeMap` | 并行调用顺序稳定可预测 |
| 同名工具 | **抛异常**，不静默覆盖 | 启动时失败好过运行时困惑 |
| `content=null` vs `""` | **保留 null** | null 表示"没说话"，语义不同 |
| `parseSse` 可见性 | **放宽到包级** | 为了可测试性，值得的取舍 |

---

## 九、明日预告（Day 5）—— 里程碑

今天的最后一块拼图还差一步：**模型看不到自己动作的后果**。

```
今天：用户 → 模型 → [工具调用] → 执行 → 展示 → 结束 ❌ 模型不知道结果
明天：用户 → 模型 → [工具调用] → 执行 → 结果喂回 → 模型 → [可能再调用] → ... → 最终答复 ✅
```

这就是 **Agent Loop（ReAct 循环）**，整个项目的里程碑。

明天要解决的核心问题：

- **循环终止条件**：什么时候该停？（最大轮数？模型不再请求工具？）
- **消息序列的构造**：带 tool_calls 的 assistant 消息**必须保留**，
  否则 tool 结果无法配对
- **死循环防护**：模型可能反复调用同一个工具、参数都不变
- **预算控制**：一次任务可能烧掉几十万 token，怎么止损

验收标准（M2）：说"读一下 pom.xml 并告诉我用了哪些依赖"，
模型自主完成整个流程并给出**基于真实内容**的回答。
