package com.clicoding.cli.command;

import com.clicoding.cli.Repl;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 命令注册表 —— 斜杠命令的登记处与分发台。
 *
 * <p>和 {@code ToolRegistry} 是同一对孪生兄弟：
 * <b>登记（register）→ 查找（find）→ 分发（execute）→ 自动生成帮助。</b>
 * "加一个 X = 注册一行" 的对称性是刻意维持的 ——
 * 用户扩展点（hook、技能、命令、工具）在接入方式上长得越像，
 * 越容易讲清楚"扩展一个 Agent 需要动哪里"。
 *
 * <p><b>用 {@code LinkedHashMap} 保持注册顺序</b>：/help 里的命令顺序
 * 就是注册顺序（Main 里先内置、后技能），每次打开都一样。
 * 顺序稳定看着是小事，但它决定了帮助页能不能被截图放进文档。
 */
public final class CommandRegistry {

    /** 主名和别名都指向这里。用两层 Map 而不是每个名字复制一份命令对象 */
    private final Map<String, Command> commands = new LinkedHashMap<>();
    private final List<Command> inOrder = new java.util.ArrayList<>();

    /**
     * 注册一条命令（连同它的别名）。
     *
     * <p>重名直接抛异常而不是覆盖，理由与 {@code ToolRegistry.register} 相同：
     * <b>启动时失败，好过运行时困惑。</b>
     */
    public void register(Command command) {
        put(command.name(), command);
        for (String alias : command.aliases()) {
            put(alias, command);
        }
        inOrder.add(command);
    }

    private void put(String name, Command command) {
        String key = normalize(name);
        Command existing = commands.get(key);
        if (existing != null) {
            throw new IllegalStateException("命令名冲突：" + name
                    + "（已注册给 " + existing.getClass().getSimpleName()
                    + "，又来了 " + command.getClass().getSimpleName() + "）");
        }
        commands.put(key, command);
    }

    public Optional<Command> find(String name) {
        return Optional.ofNullable(commands.get(normalize(name)));
    }

    /** 全部命令（每个对象只出现一次，含被别名引用的）—— /help 遍历它 */
    public Collection<Command> all() {
        return List.copyOf(inOrder);
    }

    /**
     * 分发一行输入。
     *
     * <p>统一在这里拆"命令名 + 剩余文本"（{@code split("\\s+", 2)}）：
     * 以前每条命令自己拆、还只能拆一个参数，现在多参数命令
     * （如 {@code /resume 1 --force} 这类将来可能出现的形态）
     * 在 {@link Command#execute} 里拿到的是完整剩余文本，自己决定怎么分。
     */
    public void execute(String input, Repl repl) {
        String[] parts = input.trim().split("\\s+", 2);
        String name = parts[0];
        String args = parts.length > 1 ? parts[1].trim() : "";

        Optional<Command> command = find(name);
        if (command.isEmpty()) {
            repl.out().warn(unknownMessage(name));
            return;
        }
        command.get().execute(args, repl);
    }

    /**
     * 未知命令时给用户的完整提示。
     *
     * <p>抽成独立方法（而不是拼在 {@link #execute} 里）有两个理由：
     * 提示文案值得单独测一遍；以及 {@code execute} 需要一个活的 {@code Repl}
     * 才能打印，而消息本身是纯字符串运算 —— <b>能把"算"和"印"分开的就分开</b>。
     */
    String unknownMessage(String name) {
        return "未知命令：" + name + suggest(name);
    }

    /**
     * 未知命令时的相近建议。
     *
     * <p>只做前缀/包含匹配，不上编辑距离 —— 命令总共十几条，
     * "你是不是想打 /sessions？"这类提示用简单匹配就足够好，
     * 而一个模糊匹配算法带来的错误建议反而更误导人。
     */
    private String suggest(String name) {
        String key = normalize(name);
        List<String> near = commands.values().stream()
                .map(Command::name)
                .distinct()
                .filter(n -> n.startsWith(key) || key.startsWith(n) || n.contains(key))
                .toList();
        if (near.isEmpty()) {
            return "，输入 /help 查看可用命令";
        }
        return "。相近的命令：" + String.join(" ", near);
    }

    /**
     * 生成 /help 的命令清单行：{@code usage} + {@code description}。
     *
     * <p>排版（颜色、列宽）仍然归 {@code Output} 管 ——
     * 注册表只提供数据，不知道终端长什么样。
     */
    public List<HelpLine> helpLines() {
        return inOrder.stream().map(c -> new HelpLine(c.usage(), c.description())).toList();
    }

    /** /help 里的一行：用法 + 说明 */
    public record HelpLine(String usage, String description) {
    }

    private static String normalize(String name) {
        return name.trim().toLowerCase();
    }
}
