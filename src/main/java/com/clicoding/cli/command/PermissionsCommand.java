package com.clicoding.cli.command;

import com.clicoding.cli.Repl;
import com.clicoding.tool.PermissionMode;

import java.util.List;
import java.util.Set;

/**
 * {@code /permissions} —— 查看或切换权限模式。
 *
 * <p><b>为什么查看和切换放同一条命令？</b> 它们是同一状态的两面：
 * 用户想"看看现在是什么模式"之后紧接着就想"换个模式"。
 * 拆成两条命令徒增记忆负担（{@code /resume [序号]} 已有同款先例）。
 *
 * <p><b>为什么切到 auto 要两步确认？</b> AUTO 让所有写/执行静默放行，
 * 一条命令就生效太危险。参照 {@code SessionsCommand} 的取舍：
 * 危险操作显式确认（呼应权限系统的"空回车 = 拒绝"），且命令不必读终端输入
 * —— 命令对象保持无状态、可单测。
 *
 * <p><b>未知输入拒绝切换，不回落 ASK。</b> 启动期回落 ASK 是安全默认；
 * 但运行期回落是 {@code READ_ONLY → ASK} 这种<b>放松</b>，不是用户要的。
 * 静默降级不该存在。
 */
public final class PermissionsCommand implements Command {

    @Override
    public String name() {
        return "/permissions";
    }

    @Override
    public List<String> aliases() {
        return List.of("/perm");
    }

    @Override
    public String usage() {
        return "/permissions [ask|auto|read-only] [--yes]";
    }

    @Override
    public String description() {
        return "查看或切换权限模式（切到 auto 需 --yes 确认）";
    }

    @Override
    public void execute(String args, Repl repl) {
        ParseResult result = parseArgs(args);
        switch (result.kind()) {
            case VIEW -> repl.out().permissions(
                    repl.permissions().mode().wireName(),
                    repl.permissions().sessionAllowedTools(),
                    repl.tools().size());
            case ERROR -> repl.out().warn(result.detail());
            case NEEDS_CONFIRM -> repl.out().permissionSwitchRisk(result.mode().wireName());
            case SWITCH -> {
                PermissionMode from = repl.permissions().mode();
                PermissionMode to = result.mode();
                if (from == to) {
                    repl.out().info("已是 " + to.wireName() + "，无需切换");
                    return;
                }
                Set<String> cleared = repl.permissions().sessionAllowedTools();
                repl.permissions().setMode(to);
                repl.out().permissionModeChanged(from.wireName(), to.wireName(), cleared);
            }
        }
    }

    /** 解析结果的类别 —— 纯数据，让"算"和"印"分开 */
    enum Kind {
        /** 无参数：查看当前状态 */
        VIEW,
        /** 已确认：立即切换 */
        SWITCH,
        /** 切到 auto：需要 --yes */
        NEEDS_CONFIRM,
        /** 输入有误：打印用法，模式不变 */
        ERROR
    }

    /** 解析结果 —— kind + 目标模式 + 错误提示（仅 ERROR 时非 null） */
    record ParseResult(Kind kind, PermissionMode mode, String detail) {}

    /**
     * 纯函数解析参数 —— 不碰 Repl/终端，可脱离 UI 测试。
     *
     * <p>先 {@link PermissionMode#isKnown} 校验再 {@code fromString}：
     * {@code fromString} 对未知值回落 ASK，那在运行期是静默放松，必须拦住。
     */
    static ParseResult parseArgs(String args) {
        if (args == null || args.isBlank()) {
            return new ParseResult(Kind.VIEW, null, null);
        }

        String[] tokens = args.trim().split("\\s+");
        String modeToken = null;
        boolean yesFlag = false;

        for (String token : tokens) {
            if ("--yes".equals(token) || "-y".equals(token)) {
                yesFlag = true;
            } else if (token.startsWith("--") || token.startsWith("-")) {
                return new ParseResult(Kind.ERROR, null,
                        "用法：/permissions [ask|auto|read-only] [--yes]");
            } else if (modeToken == null) {
                modeToken = token;
            } else {
                // 第二个非 flag token —— 多余的
                return new ParseResult(Kind.ERROR, null,
                        "用法：/permissions [ask|auto|read-only] [--yes]");
            }
        }

        if (modeToken == null) {
            // 只有 --yes，没有模式名
            return new ParseResult(Kind.ERROR, null,
                    "用法：/permissions [ask|auto|read-only] [--yes]");
        }

        if (!PermissionMode.isKnown(modeToken)) {
            return new ParseResult(Kind.ERROR, null,
                    "未识别的权限模式 \"" + modeToken + "\"，可选值："
                            + PermissionMode.knownValues() + "。模式未改变。");
        }

        PermissionMode mode = PermissionMode.fromString(modeToken);
        if (mode == PermissionMode.AUTO && !yesFlag) {
            return new ParseResult(Kind.NEEDS_CONFIRM, mode, null);
        }
        return new ParseResult(Kind.SWITCH, mode, null);
    }
}
