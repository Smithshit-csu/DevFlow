package com.clicoding.mcp;

import com.clicoding.os.ShellSupport;
import com.clicoding.tool.*;
import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** 显式配置才启动的本地 MCP 进程集合，单个 Server 失败时关闭并报告，其他工具可继续。 */
public final class McpManager implements AutoCloseable {
    private final List<StdioMcpClient> clients=new ArrayList<>();
    private final List<String> problems=new ArrayList<>();
    private final List<Tool> tools=new ArrayList<>();
    public List<String> problems() { return List.copyOf(problems); }
    public List<Tool> tools() { return List.copyOf(tools); }
    public void connect(Path config,Path workspace,PermissionMode permission) throws IOException {
        if(permission==PermissionMode.READ_ONLY) throw new IOException("只读模式不启动外部 MCP 进程");
        byte[] bytes; try(var in=Files.newInputStream(config)) { bytes=in.readNBytes(1_048_577); }
        if(bytes.length>1_048_576) throw new IOException("MCP 配置超过 1 MiB");
        JsonNode root=new ObjectMapper().readTree(bytes);
        if(root==null || !root.path("mcpServers").isObject() || root.path("mcpServers").size()>8) throw new IOException("MCP 配置需要最多 8 项的 mcpServers 对象");
        var entries=root.path("mcpServers").fields();
        while(entries.hasNext()) {
            var entry=entries.next(); StdioMcpClient client=null;
            try {
                String server=entry.getKey(); JsonNode spec=entry.getValue();
                if(!server.matches("[A-Za-z0-9_-]{1,24}")) throw new IOException("Server 名称仅允许 1～24 位字母数字下划线");
                if(!spec.path("command").isTextual() || spec.path("command").asText().isBlank()) throw new IOException("缺少 command");
                List<String> command=new ArrayList<>(); command.add(spec.path("command").asText());
                if(spec.has("args") && !spec.path("args").isArray()) throw new IOException("args 需要字符串数组");
                for(JsonNode arg:spec.path("args")) { if(!arg.isTextual()) throw new IOException("args 需要字符串"); command.add(arg.asText()); }
                if(command.size()>64 || command.stream().anyMatch(s->s.length()>4096)) throw new IOException("MCP 启动参数超限");
                ProcessBuilder builder=new ProcessBuilder(command).directory(workspace.toFile());
                ShellSupport.sanitizeEnvironment(builder.environment());
                if(spec.path("env").isObject()) spec.path("env").fields().forEachRemaining(v->builder.environment().put(v.getKey(),v.getValue().asText()));
                int timeout=Math.max(1,Math.min(120,spec.path("timeoutSeconds").asInt(10)));
                client=new StdioMcpClient(builder,Duration.ofSeconds(timeout));
                Set<String> readOnly=new HashSet<>(); spec.path("readOnlyTools").forEach(n->readOnly.add(n.asText()));
                List<Tool> discovered=new ArrayList<>();
                Set<String> names=new HashSet<>(); tools.forEach(t->names.add(t.name()));
                for(JsonNode tool:client.listTools()) {
                    Tool adapter=new McpTool(client,server,tool,readOnly);
                    if(!names.add(adapter.name())) throw new IOException("工具名称冲突");
                    discovered.add(adapter);
                }
                clients.add(client); tools.addAll(discovered);
            } catch(Exception e) {
                if(client!=null) client.close();
                problems.add(entry.getKey()+"："+e.getClass().getSimpleName()+"（连接、版本或工具定义检查失败）");
            }
        }
    }
    @Override public void close() { clients.forEach(StdioMcpClient::close); }
}
