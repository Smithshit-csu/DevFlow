package com.clicoding.mcp;

import com.clicoding.ProcessFixture;
import com.clicoding.tool.*;
import com.clicoding.trace.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 真正启动 stdio Server 验证协议、超时、分页和统一权限入口。 */
class McpTest {
    @Test @Timeout(15) void concurrentRpcResponsesMatchTheirRequestIds() throws Exception {
        try(var client=new StdioMcpClient(server("mcp-normal"),Duration.ofSeconds(3));
            var workers=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            List<java.util.concurrent.Future<String>> results=new ArrayList<>();
            for(int i=0;i<8;i++) {
                String value="value-"+i;
                results.add(workers.submit(()->client.request("tools/call",Map.of("name","echo","arguments",Map.of("text",value)))
                        .path("content").get(0).path("text").asText()));
            }
            for(int i=0;i<8;i++) assertEquals("value-"+i,results.get(i).get());
        }
    }
    @TempDir Path root;
    private ProcessBuilder server(String mode) {
        return new ProcessBuilder(ProcessFixture.javaCommand(),"-cp",System.getProperty("java.class.path"),
                "com.clicoding.ProcessFixture",mode).directory(root.toFile());
    }
    @Test @Timeout(15) void initializePaginateAndCallTools() throws Exception {
        try(var client=new StdioMcpClient(server("mcp-normal"),Duration.ofSeconds(3))) {
            var tools=client.listTools(); assertEquals(2,tools.size());
            Tool echo=new McpTool(client,"demo",tools.getFirst(),Set.of());
            assertFalse(echo.isReadOnly(),"外部 readOnlyHint 不构成本地授权");
            assertEquals("mcp__demo__echo",echo.name());
            assertTrue(echo.execute(Map.of("text","hello")).content().contains("hello"));
            Tool fail=new McpTool(client,"demo",tools.get(1),Set.of());
            assertFalse(fail.execute(Map.of()).success());
        }
    }
    @Test @Timeout(15) void registryDeniesExternalToolUntilApprovedAndTracesMetadataOnly() throws Exception {
        try(var client=new StdioMcpClient(server("mcp-normal"),Duration.ofSeconds(3))) {
            Tool tool=new McpTool(client,"demo",client.listTools().getFirst(),Set.of());
            var permissions=new DefaultPermissionManager(PermissionMode.READ_ONLY,new Workspace(root));
            var registry=new ToolRegistry(permissions); registry.register(tool);
            var call=new com.clicoding.llm.ToolCall("c1",tool.name(),"{\"text\":\"sensitive-value\"}");
            assertFalse(registry.execute(call).success());
            permissions.setMode(PermissionMode.AUTO);
            TraceLog log=new TraceLog();
            try(var binding=Trace.bind(log)) { assertTrue(registry.execute(call).success()); }
            assertFalse(new ObjectMapper().writeValueAsString(log.events()).contains("sensitive-value"));
        }
    }
    @Test @Timeout(15) void timeoutClosesConnectionAndDoesNotRetry() throws Exception {
        try(var client=new StdioMcpClient(server("mcp-hold"),Duration.ofSeconds(1))) {
            var error=assertThrows(java.io.IOException.class,()->client.request("tools/call",Map.of("name","echo","arguments",Map.of())));
            assertTrue(error.getMessage().contains("状态可能未知"));
            assertThrows(java.io.IOException.class,client::listTools);
        }
    }
    @Test @Timeout(15) void rejectsUnsupportedVersionAndHandlesToolChanges() throws Exception {
        assertThrows(java.io.IOException.class,()->new StdioMcpClient(server("mcp-bad-version"),Duration.ofSeconds(3)));
        try(var client=new StdioMcpClient(server("mcp-change"),Duration.ofSeconds(3))) {
            Tool echo=new McpTool(client,"demo",client.listTools().getFirst(),Set.of("echo"));
            assertTrue(echo.isReadOnly());
            assertTrue(echo.execute(Map.of()).success());
            assertFalse(echo.execute(Map.of()).success());
        }
    }
    @Test @Timeout(15) void explicitConfigLoadsToolsAndReadOnlyModeDoesNotStartServer() throws Exception {
        Path file=root.resolve("mcp.json");
        Files.writeString(file,new ObjectMapper().writeValueAsString(Map.of("mcpServers",Map.of("demo",Map.of(
                "command",ProcessFixture.javaCommand(),"args",List.of("-cp",System.getProperty("java.class.path"),
                        "com.clicoding.ProcessFixture","mcp-normal"),"readOnlyTools",List.of("echo"))))));
        try(var manager=new McpManager()) {
            assertThrows(java.io.IOException.class,()->manager.connect(file,root,PermissionMode.READ_ONLY));
            manager.connect(file,root,PermissionMode.ASK);
            assertTrue(manager.problems().isEmpty(),manager.problems().toString());
            assertEquals(2,manager.tools().size());
            assertTrue(manager.tools().getFirst().isReadOnly());
        }
    }
    @Test void namesAreValidBoundedAndAvoidSanitizationCollision() {
        String one=McpTool.qualifiedName("demo","a.b"); String two=McpTool.qualifiedName("demo","a_b");
        assertNotEquals(one,two);
        assertTrue(one.matches("[A-Za-z0-9_-]{1,64}"));
        assertTrue(McpTool.qualifiedName("demo","long".repeat(40)).length()<=64);
    }
}
