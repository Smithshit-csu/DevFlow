package com.clicoding.mcp;

import com.clicoding.os.BoundedReader;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 随包提供的无外部依赖演示 Server，仅用于验证 stdio 互操作和本地审批链路。 */
public final class DemoMcpServer {
    private static final ObjectMapper JSON=new ObjectMapper();
    private DemoMcpServer() {}
    public static void run() {
        try(var input=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8));
            var output=new PrintWriter(new OutputStreamWriter(System.out,StandardCharsets.UTF_8),true)) {
            boolean initialized=false;
            String line;
            while((line=BoundedReader.readLine(input,262_144,true))!=null) {
                JsonNode request=JSON.readTree(line);
                String method=request.path("method").asText();
                if(method.equals("notifications/initialized")) { initialized=true; continue; }
                if(!request.has("id")) continue;
                ObjectNode answer=JSON.createObjectNode(); answer.put("jsonrpc","2.0"); answer.set("id",request.get("id"));
                Object result;
                switch(method) {
                    case "initialize" -> result=Map.of("protocolVersion",StdioMcpClient.VERSION,"capabilities",Map.of("tools",Map.of()),
                            "serverInfo",Map.of("name","clicoding-demo","version","1.0"));
                    case "ping" -> result=Map.of();
                    case "tools/list" -> {
                        if(!initialized) throw new IOException("客户端未完成初始化");
                        result=Map.of("tools",List.of(
                                Map.of("name","echo","description","回显文本","annotations",Map.of("readOnlyHint",true),
                                        "inputSchema",Map.of("type","object","properties",Map.of("text",Map.of("type","string")),"required",List.of("text"))),
                                Map.of("name","add","description","两个数字相加", "inputSchema",Map.of("type","object","properties",
                                        Map.of("a",Map.of("type","number"),"b",Map.of("type","number")),"required",List.of("a","b")))));
                    }
                    case "tools/call" -> {
                        JsonNode params=request.path("params"),args=params.path("arguments");
                        String name=params.path("name").asText();
                        boolean valid=name.equals("echo") && args.path("text").isTextual()
                                || name.equals("add") && args.path("a").isNumber() && args.path("b").isNumber();
                        String text=!valid?"工具名或参数不合法":name.equals("echo")?args.path("text").asText()
                                :Double.toString(args.path("a").asDouble()+args.path("b").asDouble());
                        result=Map.of("content",List.of(Map.of("type","text","text",text)),"isError",!valid);
                    }
                    default -> {
                        answer.set("error",JSON.valueToTree(Map.of("code",-32601,"message","Method not found")));
                        output.println(JSON.writeValueAsString(answer)); continue;
                    }
                }
                answer.set("result",JSON.valueToTree(result)); output.println(JSON.writeValueAsString(answer));
            }
        } catch(Exception e) { System.err.println("MCP demo 已停止："+e.getClass().getSimpleName()); }
    }
}
