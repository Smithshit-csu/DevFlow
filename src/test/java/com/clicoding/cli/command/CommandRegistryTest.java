package com.clicoding.cli.command;

import com.clicoding.cli.Repl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 命令注册表的测试。
 *
 * <p>测的是"登记处与分发台"本身的规则：注册、冲突、查找、参数拆分、
 * 帮助生成、未知命令建议。<b>命令对象的行为不在这测</b> ——
 * 那些要活的 {@code Repl}（要开终端），而这里关心的全部是纯数据运算，
 * 假命令（fake）就够用了。
 */
class CommandRegistryTest {

    /** 记录自己被怎么调用的假命令 */
    private static final class FakeCommand implements Command {
        private final String name;
        private final String usage;
        private final String description;
        private final List<String> aliases;
        String lastArgs;
        int calls;

        FakeCommand(String name, String description) {
            this(name, name, description, List.of());
        }

        FakeCommand(String name, String description, List<String> aliases) {
            this(name, name, description, aliases);
        }

        FakeCommand(String name, String usage, String description, List<String> aliases) {
            this.name = name;
            this.usage = usage;
            this.description = description;
            this.aliases = aliases;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String usage() {
            return usage;
        }

        @Override
        public String description() {
            return description;
        }

        @Override
        public List<String> aliases() {
            return aliases;
        }

        @Override
        public void execute(String args, Repl repl) {
            this.lastArgs = args;
            this.calls++;
        }
    }

    // execute 需要一个 Repl 参数，但假命令不碰它 —— 传 null 即可。
    // 真命令的输出行为属于界面层，本就不该在这层测
    private static final Repl NOT_USED = null;

    @Test
    @DisplayName("注册后按正名和别名都能找到")
    void findsByNameAndAlias() {
        CommandRegistry registry = new CommandRegistry();
        FakeCommand exit = new FakeCommand("/exit", "退出程序", List.of("/quit"));
        registry.register(exit);

        assertEquals(exit, registry.find("/exit").orElseThrow());
        assertEquals(exit, registry.find("/EXIT").orElseThrow()); // 大小写不敏感
        assertEquals(exit, registry.find("/quit").orElseThrow());
        assertTrue(registry.find("/qu").isEmpty());
    }

    @Test
    @DisplayName("同名冲突在注册时抛异常 —— 启动时失败好过运行时困惑")
    void rejectsDuplicateName() {
        CommandRegistry registry = new CommandRegistry();
        registry.register(new FakeCommand("/help", "a"));

        assertThrows(IllegalStateException.class,
                () -> registry.register(new FakeCommand("/help", "b")));
        // 别名撞正名也算冲突
        assertThrows(IllegalStateException.class,
                () -> registry.register(new FakeCommand("/other", "c", "d", List.of("/help"))));
    }

    @Test
    @DisplayName("参数拆分：命令名一段、剩余原文整段交给命令")
    void splitsNameAndRestArgs() {
        CommandRegistry registry = new CommandRegistry();
        FakeCommand resume = new FakeCommand("/resume", "恢复会话");
        registry.register(resume);

        registry.execute("/resume   2   --force", NOT_USED);
        assertEquals("2   --force", resume.lastArgs);

        registry.execute("/resume", NOT_USED);
        assertEquals("", resume.lastArgs);
        assertEquals(2, resume.calls);
    }

    @Test
    @DisplayName("别名分发到同一个命令对象")
    void dispatchesAliasToSameObject() {
        CommandRegistry registry = new CommandRegistry();
        FakeCommand exit = new FakeCommand("/exit", "退出", List.of("/quit"));
        registry.register(exit);

        registry.execute("/quit now", NOT_USED);
        assertEquals(1, exit.calls);
        assertEquals("now", exit.lastArgs);
    }

    @Test
    @DisplayName("帮助清单自动生成，顺序即注册顺序")
    void generatesHelpLinesInRegistrationOrder() {
        CommandRegistry registry = new CommandRegistry();
        registry.register(new FakeCommand("/help", "显示本帮助"));
        registry.register(new FakeCommand("/resume", "/resume [序号或id]", "恢复会话", List.of()));

        List<CommandRegistry.HelpLine> lines = registry.helpLines();
        assertEquals(2, lines.size());
        // 别名不单独成行 —— 帮助里 /quit 不该和 /exit 并排出现
        assertEquals(new CommandRegistry.HelpLine("/help", "显示本帮助"), lines.get(0));
        assertEquals(new CommandRegistry.HelpLine("/resume [序号或id]", "恢复会话"), lines.get(1));
    }

    @Test
    @DisplayName("未知命令给出相近建议；完全不沾边时引导到 /help")
    void suggestsNearCommands() {
        CommandRegistry registry = new CommandRegistry();
        registry.register(new FakeCommand("/sessions", "列出会话"));
        registry.register(new FakeCommand("/help", "帮助"));

        // 前缀/包含匹配 —— /sessio 应该指向 /sessions
        assertTrue(registry.unknownMessage("/sessio").contains("/sessions"),
                registry.unknownMessage("/sessio"));
        // 完全不沾边 —— 转而引导去 /help
        String far = registry.unknownMessage("/zzzz");
        assertTrue(far.contains("/help"), far);
    }
}
