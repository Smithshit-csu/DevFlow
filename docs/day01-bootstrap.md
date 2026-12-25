# Day 1 —— 项目骨架与首次真实对话

> 目标：搭好工程骨架，打通"终端输入 → HTTP 请求 → 模型 → 终端输出"的完整链路。

---

## 一、今天做了什么

从零建起一个可运行的 Java 项目，实现了一个最简 CLI 对话程序：
输入一句话 → 发给大模型 → 打印回复。这是后续所有功能的地基。

**验证结果**：用假 Key 发真实请求，正确收到并展示了服务端返回的 401 错误，
证明配置加载、JSON 序列化、HTTP 通信、响应解析、错误处理五层全部贯通。

## 二、文件清单与职责

| 文件 | 职责 | 关键点 |
|---|---|---|
| [pom.xml](../pom.xml) | 依赖与构建配置 | 锁定插件版本；`maven.compiler.release=21` |
| [Main.java](../src/main/java/com/clicoding/Main.java) | 程序入口 | 只做"组装依赖 + 启动"，无业务逻辑 |
| [config/AppConfig.java](../src/main/java/com/clicoding/config/AppConfig.java) | 配置数据模型 | `record` 不可变；紧凑构造器做归一化 |
| [config/ConfigLoader.java](../src/main/java/com/clicoding/config/ConfigLoader.java) | 多来源配置合并 | 优先级：默认值 < 文件 < 环境变量 < 命令行 |
| [llm/Role.java](../src/main/java/com/clicoding/llm/Role.java) | 对话角色枚举 | `@JsonValue` 解耦 Java 命名与协议命名 |
| [llm/ChatMessage.java](../src/main/java/com/clicoding/llm/ChatMessage.java) | 单条消息 | 不可变；静态工厂方法 |
| [llm/ChatRequest.java](../src/main/java/com/clicoding/llm/ChatRequest.java) | 请求体 | `@JsonProperty` 处理 snake_case |
| [llm/ChatResponse.java](../src/main/java/com/clicoding/llm/ChatResponse.java) | 响应模型 | 协议细节不外泄（防腐层） |
| [llm/LlmProvider.java](../src/main/java/com/clicoding/llm/LlmProvider.java) | ★ 模型抽象接口 | 依赖倒置的核心 |
| [llm/LlmException.java](../src/main/java/com/clicoding/llm/LlmException.java) | 统一异常 | 继承 RuntimeException；带 `isRetryable()` |
| [llm/openai/OpenAiCompatibleProvider.java](../src/main/java/com/clicoding/llm/openai/OpenAiCompatibleProvider.java) | OpenAI 协议实现 | HttpClient 复用；树模型解析响应 |
| [cli/Output.java](../src/main/java/com/clicoding/cli/Output.java) | 输出封装 | ANSI 颜色；语义化方法 |
| [cli/Repl.java](../src/main/java/com/clicoding/cli/Repl.java) | 交互主循环 | JLine3；失败时回滚历史 |

## 三、核心原理

### 3.1 【最重要】大模型 API 是无状态的

服务端**不保存任何对话历史**。所谓"多轮对话"，完全是客户端行为：

```java
history.add(ChatMessage.user(input));
ChatResponse resp = provider.chat(history);   // 全量重发整个 history
history.add(ChatMessage.assistant(resp.content()));
```

这带来三个必然推论，是后续所有设计的根源：

1. **成本随轮次平方增长**：第 N 轮要发 N 条消息，总 token 开销 ≈ O(N²)
2. **必然撞上上下文窗口**：历史无限增长，迟早超过模型上限 → Day 11 上下文压缩
3. **客户端必须自己维护状态**：进程一挂，对话就没了 → Day 10 会话持久化

理解了"无状态"这三个字，就理解了 Agent 工程一半的复杂度来源。

### 3.2 依赖倒置与适配器模式

```
AgentLoop ──依赖──▶ LlmProvider（接口）
                          ▲
              ┌───────────┴───────────┐
    OpenAiCompatibleProvider    (未来) AnthropicProvider
```

- **依赖倒置原则（DIP）**：高层模块不依赖低层模块，两者都依赖抽象。
  好处：核心逻辑可以脱离网络做单元测试（塞一个假 Provider 即可）。
- **适配器模式**：把各家不同的 HTTP 协议适配成统一的 Java 方法调用。
  DeepSeek / Kimi / 通义 / Ollama 协议完全一致，只差 baseUrl 和 model ——
  所以一个实现类就够；换成 Anthropic 的原生协议才需要写第二个适配器。

### 3.3 配置分层的优先级设计

```
内置默认值  <  配置文件(~/.clicoding/config.json)  <  环境变量  <  命令行参数
```

设计意图：
- **配置文件**放长期稳定的个人偏好（模型名、baseUrl）
- **环境变量**放敏感信息（API Key），避免密钥写进文件被误提交 Git
- **命令行参数**用于临时覆盖，优先级最高

这就是 12-Factor App 的第三条（Config），Spring Boot 的 `application.yml` +
环境变量 + `--spring.profiles.active` 也是同一套思路。

### 3.4 边界层的命名转换

| 层 | 命名风格 | 例子 |
|---|---|---|
| 协议（JSON） | snake_case | `max_tokens`、`finish_reason` |
| Java 代码 | camelCase | `maxTokens`、`finishReason` |

转换只发生在**协议边界**（`@JsonProperty` 注解 + 解析时手工映射），
业务代码完全不需要知道协议字段叫什么。这样将来协议改字段名，
只需改边界层一个地方。

### 3.5 异常设计：为什么继承 RuntimeException

`LlmException extends RuntimeException` 而非 `Exception`：

- 模型调用失败属于**基础设施故障**，几乎每一层都处理不了
- 强制每层 try-catch 只会污染方法签名（异常穿透问题）
- 真正需要处理的只有最上层的交互循环，在那里统一兜底即可

这和 Spring 把 `SQLException` 包装成 `DataAccessException` 是同一思路。

另外提供了 `isRetryable()`：429（限流）和 5xx（服务端故障）重试有意义，
其他 4xx 是参数错误，重试纯属浪费。

## 四、面试 Q&A

**Q1：Java 的 record 和普通类有什么区别？什么时候用？**

`record` 是 Java 16 正式引入的透明数据载体。编译器自动生成：
全参构造器、访问器（注意是 `role()` 不是 `getRole()`）、
`equals`/`hashCode`/`toString`，字段隐式 `final`。

适用场景：DTO、值对象、消息模型、多返回值。
本项目里 `ChatMessage`、`ChatRequest`、`AppConfig` 都是典型的值对象 ——
一旦创建就不该修改。

不适用：需要继承、需要可变状态、字段需要懒加载的场景。

补充考点：**紧凑构造器（compact constructor）**，不写参数列表，
可直接对参数重新赋值，用于归一化和校验：

```java
public AppConfig {
    if (baseUrl == null || baseUrl.isBlank()) baseUrl = DEFAULT_BASE_URL;
    baseUrl = baseUrl.replaceAll("/+$", "");   // 去掉末尾斜杠
}
```

**Q2：HttpClient 为什么必须复用？**

`java.net.http.HttpClient` 内部持有**连接池**，是线程安全的。
每次请求都 `new` 一个的后果：
1. 连接无法复用，失去 HTTP keep-alive 优势，每次都要重新 TCP 握手 + TLS 握手
2. 大量对象堆积，加重 GC 负担

所以本项目在 Provider 构造器里创建一次，随 Provider 存活。
同理，`OkHttpClient`、`RestTemplate`、`WebClient` 都应该复用。

**Q3：捕获 InterruptedException 后为什么要 `Thread.currentThread().interrupt()`？**

`InterruptedException` 抛出时，JVM 会**清除线程的中断标志位**。
如果不恢复，上层代码（比如线程池的关闭逻辑）就感知不到"有人要求取消"，
导致任务无法被正确终止 —— 这是经典并发 bug。

正确姿势：要么向上抛出让调用方处理，要么恢复标志位后再做自己的处理。
本项目的写法：

```java
catch (InterruptedException e) {
    Thread.currentThread().interrupt();   // 先恢复标志位
    throw new LlmException("请求被中断", e);
}
```

**Q4：受检异常和非受检异常怎么选？**

- **受检异常**（`Exception` 子类）：调用方**有能力且应该**采取不同措施时。
  比如 `IOException` —— 文件读不到，可以换个文件重试。
- **非受检异常**（`RuntimeException` 子类）：调用方无能为力，
  或属于编程错误时。比如 `NullPointerException`、`IllegalArgumentException`。

经验法则：**能恢复用受检，不能恢复用非受检**。
本项目 `LlmException` 属于后者 —— 网络断了，中间层能做什么呢？

**Q5：try-with-resources 的关闭顺序？**

按**声明顺序的逆序**关闭。所以：

```java
try (LlmProvider provider = new OpenAiCompatibleProvider(config);
     Repl repl = new Repl(config, provider)) { ... }
```

先关 `repl`（恢复终端模式），再关 `provider`（释放连接池）。
顺序很重要：必须在终端恢复之后才能安全地打印收尾信息。

补充：`AutoCloseable` 的 `close()` 声明了 `throws Exception`，
本项目在接口里用 `default` 方法把它收窄为不抛异常，子类实现更轻松。

**Q6：什么是 REPL？**

Read-Eval-Print Loop（读取-求值-打印 循环），
Python、Node.js、Lisp 的交互式解释器都是这个模式。

本项目的主循环：
```
读一行 → 判断是命令还是对话 → 处理 → 打印 → 回到读一行
```

**Q7：ANSI 转义序列是什么？**

以 ESC 字符（ASCII 27，即 `\u001B`）开头、形如 `ESC[31m` 的控制序列。
终端收到后不打印它，而是切换文字颜色，直到遇到 `ESC[0m` 复位。

工程实践：遵循 [NO_COLOR](https://no-color.org) 约定 ——
只要该环境变量存在就禁用颜色，因为用户把输出重定向到文件时不想看到乱码。

## 五、踩坑记录

**1. Maven 编译器插件版本陷阱**

`maven.compiler.release=21` 属性在 Maven 自带的 `maven-compiler-plugin:3.1` 上
不生效，会退化成 `source/target=1.5` 并报错"不再支持源选项 5"。

解决：显式锁定插件版本（本项目用 3.13.0）。
**结论：Maven 项目应该锁定所有插件版本，避免构建结果随环境漂移（可重现构建）。**

**2. JLine 在管道输入下的警告**

`echo "hi" | java ...` 时 JLine 检测不到真终端，会打印
"Unable to create a system terminal, creating a dumb terminal" 警告。
这是**预期行为**（自动化测试场景），实际交互使用不会出现。

**3. 源码里的裸 ESC 字符**

写 ANSI 颜色时如果在源码里直接敲 ESC 字符，它在编辑器里是**不可见**的，
极易被误删。正确做法是写成 `\u001B` 转义 —— 显式、可读、可维护。

## 六、Windows 中文乱码排查（重点案例）

### 现象

在 cmd.exe 里运行 `mvn -q exec:java`，中文变成：

```
鉁?鏈壘鍒?API Key锛屾棤娉曞惎鍔ㄣ€?
```

而同一个程序在 VSCode 终端 / Git Bash 里显示正常。

### 排查过程：对比实验定位

不猜，直接测。写一个探测类打印编码属性，用两种方式运行并**捕获原始字节**：

| 运行方式 | `stdout.encoding` | 中文实际字节 | cmd.exe (GBK) 下 |
|---|---|---|---|
| `java -cp target/classes ...` | GBK | `\xd6\xd0` (GBK) | ✅ 正常 |
| `mvn exec:java` | — | `\xe6\x9c\xaa` (UTF-8) | ❌ 乱码 |

诊断命令：

```bash
java -XshowSettings:properties -version 2>&1 | findstr encoding
```

### 根因

`mvn exec:java` 默认 `fork=false`，**在 Maven 自己的 JVM 内执行**（不新起进程）。
Maven 把 `System.out` / `System.err` 替换成了 UTF-8 编码的 `PrintStream`，
于是程序输出 UTF-8 字节，而 cmd.exe 用 GBK 解码 → 乱码。

**注意**：这不是我们代码的 bug，而是"Maven 这个运行方式"与"终端编码"不匹配。
`java -jar` 直接运行时不会有这个问题。

### 解决方案

| 方案 | 做法 | 适用 |
|---|---|---|
| **切代码页** | `chcp 65001` 后再运行 | cmd.exe，已封装进 [run.cmd](../run.cmd) |
| **换终端** | 用 VSCode 集成终端 / Windows Terminal | 推荐，默认 UTF-8 |
| **换运行方式** | 打包后 `java -jar clicoding.jar` | Day 15 打包后 |

本项目已提供启动脚本：

```cmd
run.cmd          # Windows: 自动切 UTF-8 代码页 -> Maven 运行 -> 恢复原代码页
./run.sh         # Git Bash / macOS / Linux
```

### 原理：Java 的编码属性体系（面试高频）

| 属性 | 含义 | 本机实测值 |
|---|---|---|
| `file.encoding` | 文件读写的默认字符集 | `UTF-8` |
| `native.encoding` | 操作系统本地编码 | `GBK` |
| `stdout.encoding` | 标准输出编码 | `GBK` |
| `stderr.encoding` | 标准错误编码 | `GBK` |
| `sun.jnu.encoding` | 文件名/路径编码 | `GBK` |

**JEP 400（JDK 18）** 是关键分水岭：

- **JDK 18 之前**：`file.encoding` 跟随系统区域设置。
  中文 Windows 上是 GBK，Linux 上是 UTF-8 —— 同一份代码跨平台行为不一致，
  这是无数乱码 bug 的根源。
- **JDK 18 起**：`file.encoding` 默认统一为 **UTF-8**。
  但 `stdout.encoding` 仍跟随控制台代码页（因为要保证终端能正确显示）。

### 面试 Q&A

**Q：Java 中乱码问题的本质是什么？**

**字节序列与字符集不匹配**。字符在内存里是 Unicode 码点，
落成字节需要指定字符集编码；读回来时如果用了不同的字符集解码，就产生乱码。

一个汉字在 UTF-8 下占 3 字节，GBK 下占 2 字节 ——
用 GBK 解 UTF-8 的字节流，就会把 3 字节重新切成 2+1，得到完全不同的字符。
（例：`未` 的 UTF-8 是 `E6 9C AA`，GBK 解成 `鏈` + 半个字符）

**Q：如何从根本上避免乱码？**

1. **全链路统一 UTF-8**：源码、编译、文件读写、HTTP 传输、数据库连接
2. **任何"字节 ↔ 字符"的转换都显式指定字符集**
3. **不要依赖平台默认编码**

**Q：为什么 `new String(bytes)` 和 `str.getBytes()` 不带参数是危险的？**

它们使用平台默认字符集，同一份代码在 Windows 和 Linux 上结果可能不同 ——
典型的"在我机器上是好的"问题。正确写法：

```java
// 错误：依赖平台默认编码
byte[] b = str.getBytes();
String s = new String(b);

// 正确：显式指定
byte[] b = str.getBytes(StandardCharsets.UTF_8);
String s = new String(b, StandardCharsets.UTF_8);
```

本项目在 [OpenAiCompatibleProvider.java](../src/main/java/com/clicoding/llm/openai/OpenAiCompatibleProvider.java)
中构造 HTTP 请求体时，显式使用了 `StandardCharsets.UTF_8`，
而不是依赖 `HttpRequest.BodyPublishers.ofString(body)` 的单参重载。

**Q：Maven 中如何统一源码编码？**

在 `pom.xml` 里设置：

```xml
<properties>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    <project.reporting.outputEncoding>UTF-8</project.reporting.outputEncoding>
</properties>
```

本项目已配置。不配置的话，`maven-compiler-plugin` 会用平台默认编码读源码，
在 GBK 机器上编译含中文注释的 UTF-8 源文件就会报错或产生乱码。

## 七、明日预告（Day 2）

现在的问题是：模型回复要**全部生成完**才显示，长回复要等十几秒。

明天实现 **SSE 流式输出**，做成打字机效果：
- SSE（Server-Sent Events）协议原理
- `HttpResponse.BodyHandlers.ofLines()` 逐行读取
- 流式 vs 非流式的取舍
- 为什么流式能显著改善"感知延迟"
