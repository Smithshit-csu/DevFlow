# Day 2 —— SSE 流式输出与打字机效果

> 目标：把"等模型全部生成完再显示"改成"边生成边显示"。
> 这是整个项目里**投入产出比最高**的一个改动。

---

## 一、今天做了什么

| 改动 | 文件 |
|---|---|
| 新增流式回调接口 | [llm/StreamCallback.java](../src/main/java/com/clicoding/llm/StreamCallback.java) |
| 接口增加流式方法（带降级实现） | [llm/LlmProvider.java](../src/main/java/com/clicoding/llm/LlmProvider.java) |
| 请求体支持 `stream_options` | [llm/ChatRequest.java](../src/main/java/com/clicoding/llm/ChatRequest.java) |
| **实现 SSE 协议解析** | [llm/openai/OpenAiCompatibleProvider.java](../src/main/java/com/clicoding/llm/openai/OpenAiCompatibleProvider.java) |
| 流式渲染（打字机 + 行首前缀） | [cli/Output.java](../src/main/java/com/clicoding/cli/Output.java) |
| 接入流式 + 非流式开关 | [cli/Repl.java](../src/main/java/com/clicoding/cli/Repl.java) |
| 新增 `stream` 配置项 | [config/AppConfig.java](../src/main/java/com/clicoding/config/AppConfig.java) |

**验证结果**（时间戳证明流式生效）：

```
1.43s | 你 ›
2.59s | │ 我是运行在终端里的编程助手，可以帮你写代码、查 bug、解释技术概念。
2.66s | │ 我回答简洁直接，涉及代码时会用 Markdown 代码块并标注语言。
2.72s | │ 如果问题信息不足，我会先追问而不是猜测。

  tokens: 54 in / 51 out  ·  1.3s
```

三行内容在**三个不同时刻**到达 —— 非流式的话它们会同时出现。

---

## 二、核心原理

### 2.1 为什么需要流式：感知延迟 vs 实际延迟

| | 非流式 | 流式 |
|---|---|---|
| 首字显示 | 等 **全部** 生成完（可能 10s+） | **首 token** 到达即显示（约 0.3s） |
| 总耗时 | 10s | 10s |
| 用户感受 | 卡死了？是不是崩了？ | 流畅，正在思考 |

**总耗时完全相同，但体感天差地别。** 这是个重要的产品认知：

> **用户感知的不是"总时长"，而是"到第一次反馈的时长"。**

这就是为什么所有主流 AI 产品都默认流式。

### 2.2 SSE（Server-Sent Events）协议

流式的传输协议是 SSE。它的报文长这样：

```
data: {"choices":[{"index":0,"delta":{"content":"你"}}]}

data: {"choices":[{"index":0,"delta":{"content":"好"}}]}

data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{...}}

data: [DONE]

```

**四条解析规则**：

| 规则 | 说明 |
|---|---|
| 以 `data:` 开头 | 还有 `event:` / `id:` / `retry:` 字段，本项目用不到 |
| **空行 = 一个事件结束** | 所以逐行读时，空行直接跳过 |
| `[DONE]` 是结束标记 | ⚠️ **它不是 JSON**，必须先判断再解析，否则 Jackson 会抛异常 |
| 增量在 `delta.content` | 非流式是 `message.content`，字段名不同 |

对应的 HTTP 响应头（服务端返回）：

```http
Content-Type: text/event-stream
Cache-Control: no-cache
Connection: keep-alive
Transfer-Encoding: chunked          ← 关键：分块传输
```

### 2.3 ★ 最关键的一行：`ofInputStream()` 而不是 `ofString()`

```java
// 非流式
httpClient.send(request, HttpResponse.BodyHandlers.ofString())

// 流式
httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream())
```

**这是整个流式功能的命门。**

| Handler | 何时返回 | 后果 |
|---|---|---|
| `ofString()` | **整个响应体接收完毕**才返回 | 模型早就说完了，流式毫无意义 |
| `ofInputStream()` | **响应头到达**就返回，body 是流 | 可以边读边显示 ✅ |

HTTP 响应的结构是：

```
┌─────────────────────┐
│  Status Line        │  ← ofInputStream() 到这里就返回
│  Response Headers   │
├─────────────────────┤
│                     │
│   Body (chunked)    │  ← 这部分边到边读
│                     │
└─────────────────────┘
```

**面试点**：这就是 HTTP/1.1 的 **`Transfer-Encoding: chunked`**（分块传输编码）。
服务端不需要知道总长度就能开始发送，每块前面带十六进制长度前缀。
没有它，HTTP 必须靠 `Content-Length` 或关闭连接来表示结束，就不可能实现流式。

### 2.4 请求侧：`stream: true` 与 `stream_options`

```json
{
  "model": "deepseek-chat",
  "messages": [...],
  "stream": true,
  "stream_options": { "include_usage": true }
}
```

**为什么需要 `stream_options`？**

默认情况下，**流式响应不返回 usage**（token 用量）——因为用量要等整段生成完才知道，而流式的意义就是"不等"。

显式打开后，服务端会在最后**额外发一个数据块**，它的 `choices` 是**空数组**、只带 `usage`：

```
data: {"choices":[],"usage":{"prompt_tokens":54,"completion_tokens":51,"total_tokens":105}}
```

**这带来一个解析顺序上的坑**：必须先处理 `usage`，再判断 `choices` 是否为空。如果先判断 `choices` 为空就 `continue`，usage 就永远拿不到。

```java
// 先取 usage
JsonNode usageNode = chunk.path("usage");
if (!usageNode.isMissingNode() && !usageNode.isNull()) {
    usage = parseUsage(usageNode);
}
// 再判断 choices
JsonNode choices = chunk.path("choices");
if (!choices.isArray() || choices.isEmpty()) {
    continue;                          // 这个块只带 usage，没有内容
}
```

### 2.5 接口演化：`default` 方法的价值

```java
public interface LlmProvider extends AutoCloseable {
    ChatResponse chat(List<ChatMessage> messages);

    // 直接加抽象方法 → 所有实现类立刻编译失败
    // 给个 default 降级实现 → 老的实现类一行都不用改
    default ChatResponse chatStream(List<ChatMessage> messages, StreamCallback callback) {
        ChatResponse response = chat(messages);
        callback.onToken(response.content());   // 一次性吐全部
        return response;
    }
}
```

**这是 JDK 8 引入 `default` 方法的初衷**：让接口能加方法而不破坏已有实现。

JDK 自己就是这么干的：`Collection.stream()`、`Map.getOrDefault()`、`Iterable.forEach()` 都是后来加的 `default` 方法，否则全世界所有集合实现类都要重写。

**面试追问：`default` 方法会不会破坏"接口无状态"的约定？**
不会——`default` 方法不能访问实例字段（接口没有字段），只能调用其他接口方法。它提供的是"默认行为"，不是状态。

### 2.6 打字机效果的实现要点

```java
public void assistantChunk(String delta) {
    StringBuilder sb = new StringBuilder(delta.length() + 16);
    for (int i = 0; i < delta.length(); i++) {
        char c = delta.charAt(i);
        if (atLineStart) {
            sb.append(colorEnabled ? DIM + "│ " + RESET : "│ ");
            atLineStart = false;          // ← 跨 chunk 的状态
        }
        sb.append(c);
        if (c == '\n') atLineStart = true;
    }
    writer.print(sb);
    writer.flush();                       // ★ 必须 flush，否则缓冲住了看不到效果
}
```

两个关键点：

**① `flush()` 不能省**
`PrintWriter` 默认带缓冲。不 flush 的话，内容会攒在缓冲区里，等缓冲区满或程序结束才吐出来 —— 那就完全不是"流式"了。

**② `atLineStart` 必须跨 chunk 保存**
增量片段的切分是**任意的**，可能这样切：

```
chunk1: "第一行\n第二"
chunk2: "行\n第三行"
```

`chunk1` 以 `\n` 结尾 → 下一段是新行开头，需要补前缀。
但这个信息在 `chunk2` 处理时才知道，所以必须用**成员变量**记住。

> 这也是 `Output` 从"无状态工具类"变成"有状态对象"的原因。Day 13 引入并发输出时要重新考虑这一点。

---

## 三、面试 Q&A

**Q1：SSE、WebSocket、长轮询，怎么选？**

| 方案 | 方向 | 协议 | 适用场景 |
|---|---|---|---|
| **轮询** | 客户端反复问 | HTTP | 简单但浪费，实时性差 |
| **长轮询** | 客户端问，服务端 hold 住 | HTTP | 兼容性最好，但每轮都要重连 |
| **SSE** | **服务端单向推送** | HTTP | ✅ **LLM 流式输出**、进度通知 |
| **WebSocket** | **双向** | 独立协议（ws://） | 聊天室、协同编辑、游戏 |

**LLM 场景选 SSE 的理由**：
1. 只需要**服务端 → 客户端单向**推数据，用不上 WebSocket 的双向能力
2. SSE 就是普通 HTTP，**没有协议升级**，穿透代理/防火墙无压力
3. 浏览器 `EventSource` 原生支持，服务端实现也简单
4. WebSocket 要维护连接状态，成本和复杂度都更高

**Q2：什么是 `Transfer-Encoding: chunked`？为什么流式必须要它？**

HTTP/1.1 的响应体长度有两种确定方式：
- `Content-Length: 1234` —— 事先知道总长度
- `Transfer-Encoding: chunked` —— 不知道总长度，分块发送，每块前带十六进制长度，最后一块长度为 0

LLM 生成时**根本不知道最终会输出多少字**，所以只能用 chunked。这是流式的传输层基础。

**Q3：`default` 方法解决了什么问题？**

**接口演化（Interface Evolution）**。Java 8 之前，给接口加方法会导致所有实现类编译失败——这让发布多年的公共接口几乎无法演进。

`default` 方法让接口能加新方法并给出默认实现，老实现类无需改动。JDK 8 正是靠它给 `Collection` 加了 `stream()`，从而引入 Stream API 而没有引发生态地震。

**风险**：如果一个类实现了两个接口，而两个接口有同签名的 `default` 方法，编译器会强制要求子类覆盖（否则报"继承冲突"）。这叫**菱形继承问题**，是 Java 用"必须显式覆盖"来回避的方案。

**Q4：函数式接口 + 方法引用**

```java
@FunctionalInterface
public interface StreamCallback {
    void onToken(String delta);
}

// 三种写法等价
provider.chatStream(history, delta -> out.assistantChunk(delta));  // Lambda
provider.chatStream(history, out::assistantChunk);                 // 方法引用 ✅
provider.chatStream(history, new StreamCallback() { ... });        // 匿名类
```

`@FunctionalInterface` 只是编译期检查（保证有且仅有一个抽象方法），不是必需的，但**强烈建议加**——它能在你手滑加了第二个抽象方法时立刻报错，而不是等到 Lambda 全部编译失败才发现。

**Q5：流式能否中断？怎么做？**

当前实现**不能**中断——这是**回调（push）模型**的固有缺陷：调用方只能被动接收，无法拒绝下一个数据。

要做到"按 Esc 停止生成"，有两条路：

1. **换成拉取模型**：`Stream<String> chatStream(...)`，调用方用 `for` 循环消费，想停就 `break`（流会被关闭，连接释放）。这是**背压（backpressure）**的自然表达
2. **保留回调，加取消信号**：callback 抛出特定异常或返回 boolean 表示"停止"

方案 1 更优雅。这也是**响应式编程（Reactive Streams）**用拉取模型的原因：`Publisher` + `Subscriber.request(n)` 让消费方控制速率，防止生产者压垮消费者。

> 本项目 Day 2 先用回调，因为它更简单直接。等要做"中断生成"时再重构 —— **不要为还没出现的需求过度设计**。

**Q6：流式下 token 统计怎么办？**

默认拿不到，必须开 `stream_options.include_usage`。服务端会在最后额外发一个 `choices` 为空的数据块专门带 usage。

这也是一个通用模式：**流式场景下，"汇总信息"总要在流的末尾单独发送一次**。

---

## 四、三道深度面试题详解

### 深度题 1：为什么非流式做不到边生成边显示？

#### 核心答案（可直接背）

> 关键在于两点：**响应体长度是否预先可知**，以及**客户端的 API 何时返回**。
>
> **非流式的链路**：服务端必须先把完整回复生成完，才能算出 `Content-Length`，
> 然后一次性把整个响应体发出去。客户端用的 `BodyHandlers.ofString()`
> 语义是「把整个 body 读完再返回」，所以程序一直阻塞到全部接收完毕。
>
> **流式改了两处**：服务端改用 `Transfer-Encoding: chunked`，不声明总长度，
> 生成一块发一块，每块前带十六进制长度前缀，最后以长度 0 的块结束。
> 客户端改用 `BodyHandlers.ofInputStream()`，它在**响应头到达时**就返回，
> body 是边到边读的字节流，所以每读到一个 chunk 就能立刻解析、立刻显示。
>
> 所以流式需要两个条件**同时**满足：服务端支持分块传输，客户端用流式 API 消费。

#### 原理展开：一个常被忽略的认知

**TCP 层面数据本来就是一段段到达的。**

HTTP 建立在 TCP 之上，TCP 是字节流协议，数据本来就是分片传输的。
所以「等待」**不是网络的物理限制，而是应用层 API 的选择**。

`ofString()` 内部同样是循环 `read()`，只不过它把所有数据攒在内存里，**读完才返回**。

> **流式不是发明了新的传输方式，而是"不在应用层把流攒起来"。**

理解这一点，深度题 2 和 3 都会变得顺理成章。

#### HTTP 报文对照

```http
# 非流式
HTTP/1.1 200 OK
Content-Type: application/json
Content-Length: 1847          ← 事先知道总长度

{"choices":[{"message":{"content":"完整的回复..."}}]}


# 流式
HTTP/1.1 200 OK
Content-Type: text/event-stream
Cache-Control: no-cache
Connection: keep-alive
Transfer-Encoding: chunked    ← 不知道总长度，分块发

1a\r\n
data: {"delta":{"content":"你"}}\r\n
\r\n
1a\r\n
data: {"delta":{"content":"好"}}\r\n
\r\n
0\r\n                          ← 长度为 0 表示结束
\r\n
```

#### 可能的追问

**Q：`Content-Length` 和 `Transfer-Encoding: chunked` 能同时存在吗？**

不能，二者互斥。前者表示"我知道总长度"，后者表示"我不知道"。
同时出现会造成歧义，RFC 规定 `Transfer-Encoding` 优先级更高且忽略 `Content-Length`
——这曾经是 **HTTP 请求走私（Request Smuggling）** 攻击的入口。

**Q：为什么 HTTP/1.0 不支持流式？**

`chunked` 是 HTTP/1.1 引入的。HTTP/1.0 里响应体的结束只能靠 `Content-Length`
或**关闭连接**来表示，后者意味着每次请求都要新建 TCP 连接，不可能做流式推送。

**Q：客户端的 `flush()` 是必须的吗？**

是，但作用不同。服务端的 chunked 保证**网络层**及时送达；
客户端的 `flush()` 保证**应用层缓冲区**及时输出到屏幕。
`PrintWriter` 自带缓冲，不 flush 内容会攒在内存里，看起来就像"没有流式"。

---

### 深度题 2：回调模型能支持"按 Esc 中断"吗？

#### 核心答案（可直接背）

> **回调模型做不到优雅中断。**
>
> 因为回调是**推送模型（push）**，控制权在生产端。调用方只能被动接收 `onToken`，
> 没有"拒绝下一个"的机制——你无法从外部打断一个正在跑的循环。
>
> **改造方案是换成拉取模型（pull）**，让 `chatStream` 返回 `Stream<String>`：
>
> ```java
> try (Stream<String> stream = provider.chatStream(history)) {
>     Iterator<String> it = stream.iterator();
>     while (it.hasNext()) {
>         out.assistantChunk(it.next());
>         if (userPressedEsc()) break;        // ← 想停就停
>     }
> }
> ```
>
> **关键在 `break` 之后发生了什么**：`try-with-resources` 关闭流
> → 关闭底层 `InputStream` → 关闭 HTTP 连接。
> 服务端检测到连接断开就停止生成，**计费也就停了**。
>
> 这就是**背压（backpressure）**：消费方控制拉取节奏，生产方无法强推。

#### 两种模型的对比

| 能力 | 回调（push） | 拉取（pull） |
|---|---|---|
| 中断 | ❌ 做不到 | ✅ `break` 即可 |
| 背压 | ❌ 生产方说了算 | ✅ 消费方控制速率 |
| 超时 | ❌ 只能干等 | ✅ 拉取可被时间驱动 |
| 组合 | ❌ 无 | ✅ `map` / `filter` / `limit` |
| 短路 | ❌ 必须收完 | ✅ 提前结束 |

#### Java 9 的 Flow API：标准化的背压

如果需求更复杂（多级处理、异步），Java 9 内置了 `java.util.concurrent.Flow`：

```java
Publisher / Subscriber / Subscription / Processor

subscription.request(n);   // ★ 背压核心：消费方声明"我还能处理 n 个"
```

这是 **Reactive Streams 规范**的 Java 标准实现，RxJava、Project Reactor 都遵循它。

#### 答题时一定要补的一句（加分项）

> 「不过我在 Day 2 先用回调，是因为**当时还没有中断需求**。
> 接口用 `default` 方法留了演进空间，但没有过早引入 `Stream` 的复杂度。」

这句话同时展现了两种判断力：

- **不要为还没出现的需求过度设计**（YAGNI）
- **但设计要留出演进余地**（`default` 方法）

面试官听到这种"知道什么时候该简单"的判断力，比听你堆砌设计模式更有好感。

#### 可能的追问

**Q：为什么不用 `Thread.interrupt()`？**

两个原因：

1. 阻塞在 IO 上的线程对中断的响应**依赖具体实现**，不可靠。
   `HttpClient.send()` 等待响应时能响应中断，但**流读取阶段**的 `read()`
   是否响应，JDK 未做保证。
2. 更根本的是——**中断线程不保证连接被关闭**。
   而只有连接关闭，服务端才会停止生成、停止计费。
   所以在网络编程里，**关流才是真正的取消**。

**Q：关流一定能让服务端停止计费吗？**

主流厂商都支持（服务端检测到 TCP 断开就停止生成），但这依赖服务端实现，
不是协议保证的。工程上应该假设"关闭连接 ≈ 停止计费"，
同时用「生成长度上限」做兜底。

---

### 深度题 3：为什么选 SSE 而不是 WebSocket？

#### 核心答案（可直接背）

> **判断依据是通信方向。** LLM 流式输出只需要「服务端 → 客户端」单向推送，
> 客户端在生成过程中不需要往服务端发数据。SSE 就是为单向推送设计的，天然匹配。
>
> **SSE 的优势**：
>
> 1. **就是普通 HTTP**，不需要协议升级握手，穿透代理、防火墙、CDN 无压力
> 2. 浏览器 `EventSource` 原生支持，**自带断线重连**和 `Last-Event-ID` 续传
> 3. 服务端实现极简：就是一个普通 HTTP 响应，持续往里写数据
> 4. 纯文本协议，**`curl` 就能调试**
>
> **WebSocket 在这个场景的代价**：
>
> 1. 需要 `101 Switching Protocols` 握手升级，多一次往返
> 2. **全双工能力被浪费**——我们根本不需要客户端推数据
> 3. 长连接状态管理复杂：心跳、重连、会话保持全要自己实现
> 4. 二进制帧协议，调试不如文本直观
> 5. 部分代理/网关不支持，企业环境容易踩坑

#### 四种方案对比

| 维度 | 长轮询 | SSE | WebSocket |
|---|---|---|---|
| 方向 | 单向 | **单向** | **双向** |
| 协议 | HTTP | **HTTP** | ws://（需升级） |
| 实现复杂度 | 低 | **低** | 高 |
| 断线重连 | 天然（每次新请求） | **内置** | 自己实现 |
| 代理穿透 | 好 | **好** | 可能受阻 |
| 二进制数据 | 支持 | 需 Base64 | 原生支持 |
| 实时性 | 差 | 好 | 最好 |

#### 什么时候该用 WebSocket

需要**真正的双向实时通信**时：

- 聊天室（双方都在发消息）
- 协同编辑（多人同时改文档）
- 多人游戏（高频双向状态同步）
- 实时协作白板

**一句话**：单向用 SSE，双向用 WebSocket。

#### 可能的追问

**Q：SSE 有什么缺点？**

1. **单向**——客户端要发数据得另开请求
2. **只支持文本**——二进制要 Base64，约 33% 体积膨胀
3. **HTTP/1.1 下有连接数限制**——浏览器同域名限制 6 个连接，多条 SSE 会占满
4. **重连要处理重复**——用 `Last-Event-ID` 去重

**Q：HTTP/2 对 SSE 有什么改善？**

HTTP/2 的**多路复用**解决了连接数限制——多条 SSE 流共享同一条 TCP 连接，
不再受 6 个的限制。加上头部压缩和二进制分帧，SSE 在 HTTP/2 下更高效。

**Q：为什么不用长轮询？**

长轮询是「客户端发请求 → 服务端 hold 住 → 有数据才返回」。
问题是**每推一次数据就要重新建一次连接**，开销大、延迟高。
对 LLM 这种"一秒内推几十次"的场景完全不适用。

---

### 本日答题技巧总结

这三道题有共同的**答题公式**：

```
① 先给结论（一句话）
② 再讲原理（协议层 / 机制层）
③ 主动说代价或边界（"但要注意…"）
④ 面试官追问时再展开细节
```

**第 ③ 步是拉开差距的地方。** 绝大多数候选人只会答 ①②，
能主动说出「这个方案在什么情况下不适用」的人，
面试官会认为你有真实的工程判断力。

---

## 五、踩坑记录

**1. `[DONE]` 不是 JSON**

```
data: [DONE]
```

如果把它丢给 `MAPPER.readTree()`，直接抛 `JsonProcessingException`。必须先判断：

```java
if (DONE_MARKER.equals(payload)) break;
```

这是 SSE 协议里最容易踩的坑——**它的结束标记和前面所有数据长得一模一样，但内容类型完全不同**。

**2. usage 被 `continue` 吃掉了**

第一版写成先判断 `choices` 是否为空，结果 usage（在 `choices: []` 的块里）永远拿不到，token 统计恒为 0。

**修正**：先处理 usage，再判断 choices。

**3. `ofString()` 会让流式完全失效**

最初想当然地沿用了非流式的 `BodyHandlers.ofString()`。它不报错、不提示，只是**默默地等整个响应收完** —— 现象是"程序正常，但没有打字机效果"。

这类"**不报错的错误**"最难查。判断依据其实很直接：**流式的前提是 body 要能边到边读，凡是会"等收完"的 API 都不可能是流式的**。

**4. Windows 下测试脚本的编码**

用 Python 捕获程序输出做验证时，`print` 中文报 `UnicodeEncodeError: 'gbk' codec can't encode`。
原因是 Python 在 Windows 上 stdout 默认 GBK。解决：

```python
sys.stdout.reconfigure(encoding='utf-8', errors='replace')
```

（这是**测试脚本**的问题，不是被测程序的问题。区分清楚很重要，否则会去改错地方。）

---

## 六、今日设计决策复盘

| 决策 | 选择 | 理由 |
|---|---|---|
| 流式 API 形态 | **回调**，不用 `Stream<String>` | 实现简单；暂时不需要背压和中断。将来要中断再换拉取模型 |
| `chatStream` 是否抽象方法 | **`default` 降级实现** | 接口演化：不破坏已有实现类，同时演示 default 的正确用法 |
| 非流式路径的渲染 | **复用 `assistantChunk`** | 两条路径共用渲染逻辑，避免样式分叉 |
| 流式开关 | **配置化**（默认开） | 便于对比测试，也为不支持流式的环境留退路 |

---

## 七、明日预告（Day 3）

现在 `history` 是一个只增不减的 `List`，而且**每轮全量发送**。三个问题会逐渐暴露：

1. **成本**：第 N 轮要发前 N 轮的总和，累计 O(N²)
2. **窗口**：迟早撞上模型上下文上限
3. **一致性**：失败回滚、`/clear`、历史成对性，目前都是手工维护的

明天做 **消息模型与上下文管理的基础设施**：

- Token 估算（不调用 API 也能知道大概用了多少）
- 会话状态封装成独立对象（`Conversation`），把散落在 `Repl` 里的历史操作收拢
- 为 Day 11 的压缩打基础

同时会讲 **上下文窗口、Token 计费、消息角色约束** 这些面试高频点。
