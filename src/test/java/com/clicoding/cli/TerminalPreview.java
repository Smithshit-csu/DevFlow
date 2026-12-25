package com.clicoding.cli;

import com.clicoding.agent.Conversation;
import com.clicoding.llm.ToolCall;
import com.clicoding.tool.ToolResult;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** 无 API 调用的终端样例，用同一份真实渲染代码检查彩色和纯文本布局。 */
public final class TerminalPreview {
    public static void main(String[] args) {
        boolean color = args.length > 0 && args[0].equals("--color");
        int width = args.length > 1 ? Integer.parseInt(args[1]) : 88;
        PrintWriter writer = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
        Output out = new Output(writer, color, () -> width);
        out.banner("openai-compatible", "deepseek-chat", 10, 10, "ask");
        out.inputArea("deepseek-chat", "ask");
        writer.println(out.inputPrompt() + "检查登录校验，并运行测试");
        out.round(1, 10);
        out.assistantStart();
        out.assistantChunk("我会先查看登录逻辑，");
        out.assistantChunk("再补齐参数校验。\n修改后运行测试确认行为。");
        out.assistantEnd();
        out.toolCall(new ToolCall("r1", "read_file", "{}"), Map.of("path", "src/auth/Login.java"));
        out.toolResult(ToolResult.ok("1\tpublic User login(String email) {\n2\t    return users.find(email);\n3\t}\n4\t\n5\t// 校验将在查询前执行\n6\t// 保持原有返回类型").withElapsed(38));
        out.toolCall(new ToolCall("e1", "edit_file", "{}"), Map.of("path", "src/auth/Login.java"));
        out.permissionRequest("edit_file", "编辑 src/auth/Login.java\n新增 email 空值校验，并保留原有查询逻辑。");
        writer.println(out.permissionChoicePrompt() + "1");
        out.toolResult(ToolResult.ok("已更新 src/auth/Login.java\n新增参数校验，保留现有查询逻辑。").withElapsed(12));
        out.toolCall(new ToolCall("b1", "bash", "{}"), Map.of("command", "mvn test"));
        out.toolResult(ToolResult.ok("Tests run: 24, Failures: 0, Errors: 0\nBUILD SUCCESS").withElapsed(2380));
        out.assistant("已补齐登录参数校验，24 项测试通过。\n修改位置：src/auth/Login.java");
        out.usage(2460, 380, 4600, new Conversation("Preview", 32768));
        out.inputArea("deepseek-chat", "ask");
        writer.print(out.inputPrompt());
        writer.flush();
    }
}
