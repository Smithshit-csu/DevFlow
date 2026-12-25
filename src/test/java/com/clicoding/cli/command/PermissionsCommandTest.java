package com.clicoding.cli.command;

import com.clicoding.tool.PermissionMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code /permissions} 参数解析的测试。
 *
 * <p>只测 {@code parseArgs} 纯函数（算印分离，同 CommandRegistryTest 的理由）。
 * <b>核心不变量：auto 绝不能不带 --yes 就直接 SWITCH</b> ——
 * 一个拼写错误就静默开启全放行是不可接受的。
 */
class PermissionsCommandTest {

    @Test
    @DisplayName("空参数 → 查看模式")
    void blankArgsMeansView() {
        PermissionsCommand.ParseResult r = PermissionsCommand.parseArgs(null);
        assertEquals(PermissionsCommand.Kind.VIEW, r.kind());
        r = PermissionsCommand.parseArgs("  ");
        assertEquals(PermissionsCommand.Kind.VIEW, r.kind());
    }

    @Test
    @DisplayName("auto 不带 --yes → NEEDS_CONFIRM，绝不直接 SWITCH")
    void autoWithoutYesIsNeverSwitch() {
        PermissionsCommand.ParseResult r = PermissionsCommand.parseArgs("auto");
        assertEquals(PermissionsCommand.Kind.NEEDS_CONFIRM, r.kind());
        assertNotEquals(PermissionsCommand.Kind.SWITCH, r.kind(),
                "auto 不带 --yes 绝不能直接切换");
        assertEquals(PermissionMode.AUTO, r.mode());
    }

    @Test
    @DisplayName("auto --yes → SWITCH + AUTO")
    void autoWithYesIsSwitch() {
        PermissionsCommand.ParseResult r = PermissionsCommand.parseArgs("auto --yes");
        assertEquals(PermissionsCommand.Kind.SWITCH, r.kind());
        assertEquals(PermissionMode.AUTO, r.mode());
    }

    @Test
    @DisplayName("auto 别名（yolo/bypass/all）也要 --yes")
    void autoAliasesAlsoNeedYes() {
        for (String alias : new String[]{"yolo", "bypass", "all"}) {
            PermissionsCommand.ParseResult r = PermissionsCommand.parseArgs(alias);
            assertEquals(PermissionsCommand.Kind.NEEDS_CONFIRM, r.kind(),
                    alias + " 不带 --yes 应 NEEDS_CONFIRM");
            r = PermissionsCommand.parseArgs(alias + " --yes");
            assertEquals(PermissionsCommand.Kind.SWITCH, r.kind(),
                    alias + " --yes 应 SWITCH");
        }
    }

    @Test
    @DisplayName("read-only 不需 --yes，直接 SWITCH")
    void readOnlyIsImmediateSwitch() {
        PermissionsCommand.ParseResult r = PermissionsCommand.parseArgs("read-only");
        assertEquals(PermissionsCommand.Kind.SWITCH, r.kind());
        assertEquals(PermissionMode.READ_ONLY, r.mode());
    }

    @Test
    @DisplayName("ask 不需 --yes，直接 SWITCH")
    void askIsImmediateSwitch() {
        PermissionsCommand.ParseResult r = PermissionsCommand.parseArgs("ask");
        assertEquals(PermissionsCommand.Kind.SWITCH, r.kind());
        assertEquals(PermissionMode.ASK, r.mode());
    }

    @Test
    @DisplayName("未知模式 → ERROR + 模式不变提示")
    void unknownModeIsError() {
        PermissionsCommand.ParseResult r = PermissionsCommand.parseArgs("deny-all");
        assertEquals(PermissionsCommand.Kind.ERROR, r.kind());
        assertNull(r.mode(), "ERROR 时不应有目标模式");
        assertTrue(r.detail().contains("ask / auto / read-only"), "应列出可选值");
        assertTrue(r.detail().contains("模式未改变"), "应明确说模式不变");
    }

    @Test
    @DisplayName("--yes 单独出现 → ERROR（没有模式名）")
    void yesAloneIsError() {
        PermissionsCommand.ParseResult r = PermissionsCommand.parseArgs("--yes");
        assertEquals(PermissionsCommand.Kind.ERROR, r.kind());
        assertTrue(r.detail().contains("用法"), "应给出用法提示");
    }

    @Test
    @DisplayName("多余 token → ERROR")
    void extraTokenIsError() {
        PermissionsCommand.ParseResult r = PermissionsCommand.parseArgs("auto extra");
        assertEquals(PermissionsCommand.Kind.ERROR, r.kind());
        r = PermissionsCommand.parseArgs("auto --nope");
        assertEquals(PermissionsCommand.Kind.ERROR, r.kind());
    }
}
