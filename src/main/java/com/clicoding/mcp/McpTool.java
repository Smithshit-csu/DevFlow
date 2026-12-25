package com.clicoding.mcp;

import com.clicoding.tool.*;
import com.fasterxml.jackson.databind.*;
import java.util.*;

/** 将外部 MCP 工具适配到统一权限、追踪和输出快照路径；只读性只接受本地配置。 */
public final class McpTool implements Tool {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final StdioMcpClient client;
    private final String name,remote,description;
    private final Map<String,Object> schema;
    private final boolean readOnly;
    public McpTool(StdioMcpClient client,String server,JsonNode tool,Set<String> readOnlyTools) {
        this.client=client; remote=tool.path("name").asText();
        if(remote.isBlank() || remote.length()>128 || !tool.path("inputSchema").isObject()
                || !tool.path("inputSchema").path("type").asText().equals("object")) throw new IllegalArgumentException("MCP 工具定义不合法");
        name=qualifiedName(server,remote);
        String raw=tool.path("description").asText("外部 MCP 工具");
        description="[MCP "+server+" / "+remote+"] "+raw.substring(0,Math.min(raw.length(),2000));
        schema=JSON.convertValue(tool.get("inputSchema"),new com.fasterxml.jackson.core.type.TypeReference<>(){});
        if(tool.get("inputSchema").toString().length()>16_384) throw new IllegalArgumentException("MCP 工具 Schema 超限");
        readOnly=readOnlyTools.contains(remote);
    }
    public static String qualifiedName(String server,String remote) {
        String base="mcp__"+server+"__"+remote.replaceAll("[^A-Za-z0-9_-]","_");
        if(base.length()<=64 && remote.matches("[A-Za-z0-9_-]+")) return base;
        try {
            String suffix=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(remote.getBytes(java.nio.charset.StandardCharsets.UTF_8))).substring(0,8);
            return base.substring(0,Math.min(base.length(),55))+"_"+suffix;
        } catch(Exception e) { throw new IllegalStateException(e); }
    }
    @Override public String name() { return name; }
    @Override public String description() { return description; }
    @Override public Map<String,Object> parameterSchema() { return schema; }
    @Override public boolean isReadOnly() { return readOnly; }
    @Override public String describeAction(Map<String,Object> args) { return "调用外部工具 "+name+"\n"+JSON.valueToTree(args); }
    @Override public ToolResult execute(Map<String,Object> args) throws Exception {
        if(client.toolsChanged()) return ToolResult.error("MCP 工具定义已变化，请重启并重新审阅配置后调用");
        JsonNode result=client.request("tools/call",Map.of("name",remote,"arguments",args));
        StringBuilder text=new StringBuilder();
        for(JsonNode part:result.path("content")) {
            if(part.path("type").asText().equals("text")) text.append(part.path("text").asText()).append('\n');
            else text.append("[此内容类型未支持，未展示]\n");
        }
        if(result.has("structuredContent")) text.append(result.get("structuredContent"));
        if(text.isEmpty()) text.append("[外部工具未返回文本内容]");
        return result.path("isError").asBoolean(false)?ToolResult.error(text.toString()):ToolResult.ok(text.toString());
    }
}
