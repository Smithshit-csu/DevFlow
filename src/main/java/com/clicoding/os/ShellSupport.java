package com.clicoding.os;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 子进程执行的共享基础设施 —— "怎么把一条命令交给操作系统"这一层的脏活。
 *
 * <p><b>为什么需要它（Day 14）？</b>
 * Day 7 的 {@code BashTool} 已经把这些问题各解决了一遍：平台 shell 的差异、
 * 子进程输出的解码字符集、超时后杀整棵进程树、敏感环境变量清理。
 * Day 14 的 Hook 系统要在<b>另一个进程</b>里跑用户配置的命令，撞上的是同一堆问题。
 * 两处各写一份的话，将来修 bug（比如进程树漏杀）就会只修一边 ——
 * 而这类问题本来就"看不见但会出错"，重复实现几乎必然漂移。
 *
 * <p>所以按 {@code FileSupport} / {@code ScanRules} 的先例沉淀下来：
 * <b>被多个工具共享的"脏活"抽成基础设施类，业务工具只留自己的语义。</b>
 *
 * <p><b>但它不在 {@code tool} 包里，而是自立 {@code os} 包</b> ——
 * 这是它和 FileSupport/ScanRules 的唯一区别，也是必须的：
 * 它的两个使用方是 {@code tool}（BashTool）和 {@code hook}（CommandHook），
 * 放进 tool 会让 hook→tool、tool→hook 成<b>包级双向依赖</b>。
 * 现在的箭头是 tool→os、hook→os，共同指向底层，没有环。
 *
 * <p>它只覆盖"命令式子进程"的公共部分（启动参数、编码、杀树、环境清理）。
 * Bash 特有的东西（输出截断给模型看、风险提示、交互式禁令）留在 {@code BashTool} ——
 * <b>共享的是机制，不是策略</b>。
 */
public final class ShellSupport {

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase().contains("win");

    /**
     * 子进程输出的解码字符集。
     *
     * <p><b>【实测踩坑】</b>最初的做法是在命令前加 {@code chcp 65001}
     * 把 cmd 切到 UTF-8，然后按 UTF-8 解码。实测发现<b>不可靠</b> ——
     * 命令本身的输出确实变成 UTF-8 了，但 <b>cmd.exe 自己的错误信息没有跟着变</b>：
     * <pre>
     *   'powershell' 不是内部或外部命令，也不是可运行的程序
     * </pre>
     * （上面是正常显示的样子；实测输出是乱码，因为 cmd 的内置消息用的仍是
     * 系统 ANSI 代码页，而输出被重定向到管道时控制台代码页的设置不一定生效。）
     *
     * <p>所以改成<b>按系统本地编码解码</b>：Windows 上绝大多数命令
     * （cmd 内置命令、dir、findstr、以及读取中文路径的程序）
     * 都按系统代码页输出，这样覆盖面最广。
     *
     * <p>{@code native.encoding} 是 Java 18+ 提供的系统属性，
     * 中文 Windows 上通常是 GBK/MS936。用它比硬编码 "GBK" 更通用 ——
     * 俄语 Windows 是 CP1251，日语是 Shift_JIS，都会自动适配。
     *
     * <p><b>残留局限</b>：如果有程序执意输出 UTF-8（比如某些 Java 工具），
     * 在中文 Windows 上仍会乱码。彻底解决需要让用户显式指定编码，
     * 那属于配置项，本项目暂不引入。
     */
    public static final Charset OUTPUT_CHARSET = Charsets.nativeCharset();

    /** 强杀之后给进程收尾的时间（秒） */
    public static final int KILL_GRACE_SECONDS = 2;

    /** taskkill 自身的执行超时（秒），防止它自己卡住 */
    private static final int TASKKILL_TIMEOUT_SECONDS = 3;

    /**
     * 我们自己注入的密钥类环境变量，必须从子进程环境里移除。
     *
     * <p>不清理的话，子进程只要执行一条 {@code env} 就能读到 API Key。
     * <b>这是 Agent 工具集里一个真实且容易被忽略的凭据泄露面。</b>
     *
     * <p>只清理我们自己引入的这些，不动用户原有的环境变量 ——
     * 用户环境里的 token 是给别的命令用的（比如 {@code GITHUB_TOKEN} 给 gh CLI），
     * 我们无权替用户决定要不要传下去。
     */
    private static final List<String> SENSITIVE_ENV_KEYS = List.of(
            "CLICODING_API_KEY", "CLICODING_BASE_URL", "CLICODING_MODEL",
            "OPENAI_API_KEY", "OPENAI_BASE_URL", "OPENAI_MODEL");

    private ShellSupport() {
    }

    /**
     * 组装 shell 调用命令。
     *
     * <p>通过 shell 执行（而不是直接拆参数执行），是因为调用方需要
     * 管道、重定向、变量展开这些能力 —— 不能用 {@code grep} 过滤的命令
     * 在真实任务里几乎没法用；hook 脚本里同样会出现 {@code &&}、{@code >}。
     *
     * <p>包级可见（而非 private）是刻意的：这个方法有平台分支，
     * 是"看不见但会出错"的地方，必须能脱离真实进程单独测试。
     */
    public static List<String> shellCommand(String command) {
        if (IS_WINDOWS) {
            return List.of("cmd.exe", "/c", command);
        }
        return List.of("/bin/sh", "-c", command);
    }

    /** 是否运行在 Windows 上 */
    public static boolean isWindows() {
        return IS_WINDOWS;
    }

    /** 空设备：子进程的 stdin 不需要输入时接到这里，读 stdin 的命令会立刻拿到 EOF */
    public static File nullDevice() {
        return new File(IS_WINDOWS ? "NUL" : "/dev/null");
    }

    /** 从子进程环境里移除我们自己注入的密钥类变量 */
    public static void sanitizeEnvironment(Map<String, String> environment) {
        for (String key : SENSITIVE_ENV_KEYS) {
            environment.remove(key);
        }
    }

    /**
     * 终止<b>整棵进程树</b>。
     *
     * <p><b>【P1 缺陷修复】{@code destroyForcibly()} 只杀得掉 shell 自己。</b>
     *
     * <p>Windows 上 {@code cmd.exe /c ping ...} 里真正的 {@code ping} 是<b>孙进程</b>。
     * 实测：超时返回后立即查进程表，{@code PING.EXE} 仍然活着 ——
     * 工具对模型和用户都声称"已被强制终止"，实际有进程继续跑、
     * 继续占资源、继续产生副作用（{@code mvn}、{@code npm run dev}、
     * 写文件的脚本……）。这类"以为停了其实没停"的落差在长任务里会累积。
     *
     * <p><b>三步，顺序不能变</b>：
     * <ol>
     *   <li>先杀子孙 —— 父进程一死，它的子进程会被系统"过继"，
     *       那时就再也查不到它们了</li>
     *   <li>Windows 上补一刀 {@code taskkill /T} —— 它由系统内核枚举进程树，
     *       不依赖 Java 侧的进程父子关系元数据</li>
     *   <li>最后杀自己</li>
     * </ol>
     *
     * <p><b>【必须先把子孙收成 List 再动手】</b> 这一点踩过坑：
     * 原本写的是 {@code process.descendants().forEach(ProcessHandle::destroyForcibly)}
     * —— 看着一样，但 {@code descendants()} 返回的是<b>分批惰性枚举</b>的流
     * （JDK 内部每次取一批）。一边遍历一边杀进程，会把后续批次的枚举搞乱：
     * 有时杀得干净，有时漏掉几个。表现为<b>测试间歇性失败</b>，
     * 耗时在 1 秒和 8 秒之间跳 —— 典型的时序竞争特征。
     *
     * <p>先 {@code toList()} 拿到完整快照，再统一动手，行为就确定了。
     * <b>凡是要一边遍历一边修改的数据结构，先做快照。</b>
     */
    public static void killProcessTree(Process process) {
        List<ProcessHandle> descendants = process.descendants().toList();

        descendants.forEach(ProcessHandle::destroyForcibly);
        if (IS_WINDOWS) {
            taskkillTree(process.pid());
        }
        process.destroyForcibly();

        // 补刀：确认每个子孙都真的收到终止信号。
        // destroyForcibly 是异步的，个别进程可能在第一批里被漏掉
        descendants.stream()
                .filter(ProcessHandle::isAlive)
                .forEach(ProcessHandle::destroyForcibly);
    }

    /**
     * 尽力杀掉进程树，<b>不抛 InterruptedException</b>（中断时恢复标志位）。
     *
     * <p>用于"我们自己已经被中断"的路径：这时调用方正在收尾，
     * 再把中断异常抛出去只会把收尾逻辑本身打断。
     */
    public static void killQuietly(Process process) {
        killProcessTree(process);
        try {
            process.waitFor(KILL_GRACE_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 超时后的标准收尾：杀树 → 等真正结束 → 等读线程放手。
     *
     * <p>抽成方法是因为调用方（BashTool / CommandHook）的收尾步骤完全一致，
     * 而"漏掉其中一步"的后果都是资源泄漏这类不立刻报错的问题。
     *
     * @param reader 在读子进程输出的线程，可为 null（调用方没起读线程时）
     */
    public static void killAndAwait(Process process, Thread reader) throws InterruptedException {
        killProcessTree(process);
        // destroyForcibly() 之后必须再 waitFor 一次 —— 否则进程可能变成僵尸进程。
        // 这是"发信号"和"进程真正结束"之间的区别
        process.waitFor(KILL_GRACE_SECONDS, TimeUnit.SECONDS);
        // 等读线程收尾：它会关闭进程的输出流，释放文件描述符。
        // 不等的话，线程可能在后台继续持有资源 —— 在 Windows 上这会
        // 导致进程的工作目录无法被删除（测试环境的 @TempDir 清理就栽在这上面）
        if (reader != null) {
            reader.join(TimeUnit.SECONDS.toMillis(KILL_GRACE_SECONDS));
        }
    }

    /**
     * 用 Windows 自带的 taskkill 终止整棵树。
     *
     * <p><b>用绝对路径而不是裸命令名</b>：{@code taskkill.exe} 位于 System32，
     * 通常能通过 PATH 找到，但 PATH 是<b>可以被父进程改写</b>的 ——
     * 实测中从 Git Bash 启动 Maven 时，PATH 被设成了 Unix 格式
     * （冒号分隔、{@code /c/...} 路径），Windows 的进程创建解析不了，
     * taskkill 直接找不到，超时收尾白白多花 3 秒。
     *
     * <p>用 {@code %SystemRoot%\System32\taskkill.exe} 这样定位，
     * 不依赖调用方的 PATH 是否干净 —— 对"最后的兜底手段"来说，
     * 少一个环境依赖就少一个失效场景。
     */
    private static void taskkillTree(long pid) {
        try {
            Process killer = new ProcessBuilder(
                    taskkillPath(), "/F", "/T", "/PID", String.valueOf(pid))
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            killer.waitFor(TASKKILL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // taskkill 不可用（精简系统、权限不足）时静默跳过 ——
            // 前面两步已经尽力了，这里失败不该阻塞主流程
        }
    }

    private static String taskkillPath() {
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot == null || systemRoot.isBlank()) {
            systemRoot = "C:\\Windows";
        }
        return systemRoot + "\\System32\\taskkill.exe";
    }
}
