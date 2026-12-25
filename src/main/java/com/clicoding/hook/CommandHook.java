package com.clicoding.hook;

import com.clicoding.os.ShellSupport;

import java.io.IOException;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * 外部命令 Hook —— 把"用户自己的动作"跑在一个独立进程里。
 *
 * <p><b>为什么用外部进程，而不是要求用户写 Java 实现类？</b>
 * hook 的典型用途是"改完文件自动跑格式化器 / 跑测试 / 发个通知" ——
 * 这些东西用户手边已经有了（prettier、mvn、curl），要的是<b>挂上去</b>，
 * 不是"为它学一遍本项目的类结构、再重新编译一遍"。
 * <b>配置驱动的扩展，受众是用户；代码驱动的扩展，受众是开发者。</b>
 * hook 的场景里，用户才是作者。
 *
 * <h3>与外部进程的协议（三个约定，故意做到最小）</h3>
 *
 * <table border="1">
 *   <tr><th>通道</th><th>内容</th></tr>
 *   <tr><td>stdin</td><td>一行 JSON：{@link HookContext#toJson()}</td></tr>
 *   <tr><td>退出码 0</td><td>放行；stdout 作为给用户看的附注</td></tr>
 *   <tr><td>退出码 2</td><td>拦截；stderr 作为拦截原因（会回传给模型）</td></tr>
 *   <tr><td>其他退出码 / 超时 / 起不来</td><td>hook <b>自身故障</b>，
 *       由 {@link HookRunner} 按事件语义裁定失败方向</td></tr>
 * </table>
 *
 * <p><b>为什么故障要单独一档？</b> 见 {@link HookDecision#fault}：
 * "hook 说不行"和"hook 坏了"必须能被调度层区分开，
 * 否则 PreToolUse 的 fail-closed 和 PostToolUse 的 fail-open 就无从谈起。
 *
 * <p><b>退出码 2 选得不随意</b>：0 是通用的成功码；1 在 shell 世界里
 * 常被用作"否定结果"（grep 没找到、diff 有差异）；2 留给"有话要说的拒绝"，
 * 三者互不干扰。这和 {@code BashTool} 对非零退出码的宽容（照常返回 ok）
 * 形成对照 —— <b>协议的含义由协议定，不由 shell 的习惯定。</b>
 */
public final class CommandHook implements Hook {

    /** 默认超时。hook 是"顺手做一件事"，不该是长任务 */
    public static final int DEFAULT_TIMEOUT_SECONDS = 10;

    /** 超时上限，防止配置里写出一个把会话挂死的值 */
    public static final int MAX_TIMEOUT_SECONDS = 120;

    /** 表示"匹配一切"的 matcher */
    public static final String MATCH_ALL = "*";

    private final HookEvent event;
    private final String matcher;
    private final Pattern pattern;
    private final String command;
    private final int timeoutSeconds;
    private final Path workDir;

    /**
     * @param event         触发事件
     * @param matcher       工具名正则（{@code *} = 全部；省略时按 {@code *} 处理）
     * @param command       要执行的 shell 命令（经由 {@link ShellSupport#shellCommand}）
     * @param timeoutSeconds 超时秒数，越界时收敛到合法范围
     * @param workDir       子进程的工作目录（通常是工作区根目录，让相对路径有意义）
     */
    public CommandHook(HookEvent event, String matcher, String command,
                       int timeoutSeconds, Path workDir) {
        if (command == null || command.isBlank()) {
            throw new IllegalArgumentException("hook 的 command 不能为空");
        }
        this.event = event;
        this.matcher = (matcher == null || matcher.isBlank()) ? MATCH_ALL : matcher.trim();
        // "*" 不是合法正则语义上的"一切"（它是量词），单独走 MATCH_ALL 分支，
        // 这里只为普通 matcher 预编译 —— 加载期编译，坏正则当场暴露而不是等到触发时
        this.pattern = MATCH_ALL.equals(this.matcher) ? null : Pattern.compile(this.matcher);
        this.command = command;
        this.timeoutSeconds = Math.max(1, Math.min(timeoutSeconds, MAX_TIMEOUT_SECONDS));
        this.workDir = workDir;
    }

    @Override
    public HookEvent event() {
        return event;
    }

    public String command() {
        return command;
    }

    public String matcher() {
        return matcher;
    }

    /**
     * matcher 判定。
     *
     * <p>{@code USER_PROMPT_SUBMIT} 没有工具名可匹配 —— 约定只有 {@code *}
     * （或省略）的 hook 才在它上面触发。写了具体工具名的 hook 装在该事件上
     * 属于配置错误，加载时就会警告（{@link HookLoader} 负责）。
     */
    @Override
    public boolean matches(HookContext context) {
        if (pattern == null) {
            return true;
        }
        if (context.matchSubject() == null) {
            return false;
        }
        return pattern.matcher(context.matchSubject()).matches();
    }

    @Override
    public HookDecision run(HookContext context) {
        ProcessBuilder builder = new ProcessBuilder(ShellSupport.shellCommand(command));
        builder.directory(workDir.toFile());
        ShellSupport.sanitizeEnvironment(builder.environment());
        try {
            var result = com.clicoding.os.ProcessIO.run(builder, context.toJson(),
                    java.time.Duration.ofSeconds(timeoutSeconds), 16_384);
            if (result.timedOut()) return HookDecision.fault("hook 超时，输入或输出超过 "
                    + timeoutSeconds + " 秒未完成，已终止命令与管道");
            String out = result.stdout().strip();
            String err = result.stderr().strip();
            if (result.exitCode() == 0) return out.isEmpty() ? HookDecision.allow() : HookDecision.allowWithNote(out);
            if (result.exitCode() == 2) return HookDecision.block(!err.isEmpty() ? err
                    : !out.isEmpty() ? out : "命令拒绝了本次操作（退出码 2，未给出原因）");
            return HookDecision.fault("命令异常退出（退出码 " + result.exitCode() + "）：" + err);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return HookDecision.fault("hook 被中断");
        } catch (IOException e) {
            return HookDecision.fault("无法执行命令：" + e.getMessage());
        }
    }

    @Override
    public String toString() {
        return event.wireName() + "[" + matcher + "] -> " + command;
    }
}
