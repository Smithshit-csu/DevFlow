package com.clicoding;

/** 可控的测试进程，避免依赖网络命令和系统自带 sleep 等程序。 */
public final class ProcessFixture {
    public static String javaCommand() {
        return java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }
    public static void main(String[] args) throws Exception {
        if (args[0].equals("hold")) Thread.sleep(30_000);
        if (args[0].equals("pid-hold")) {
            var target=java.nio.file.Path.of(args[1]);
            var pending=target.resolveSibling(target.getFileName()+".pending");
            java.nio.file.Files.writeString(pending,Long.toString(ProcessHandle.current().pid()));
            java.nio.file.Files.move(pending,target);
            Thread.sleep(30_000);
        }
        if (args[0].startsWith("mcp-")) { mcp(args[0]); return; }
        if (args[0].equals("output")) {
            for(int i=0;i<2000;i++) {
                System.out.println("012345678901234567890123456789");
                if(i==1000) System.out.println("UNIQUE_MIDDLE_MARKER");
            }
        }
    }

    private static void mcp(String mode) throws Exception {
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var input=new java.io.BufferedReader(new java.io.InputStreamReader(System.in,java.nio.charset.StandardCharsets.UTF_8));
        var out=new java.io.PrintWriter(new java.io.OutputStreamWriter(System.out,java.nio.charset.StandardCharsets.UTF_8),true);
        boolean ready=false;
        String line;
        while((line=input.readLine())!=null) {
            var request=json.readTree(line);
            String method=request.path("method").asText();
            if(method.equals("notifications/initialized")) { ready=true; continue; }
            if(!request.has("method") || !request.has("id")) continue;
            Object result;
            switch(method) {
                case "initialize" -> result=java.util.Map.of("protocolVersion",mode.equals("mcp-bad-version")?"unsupported":"2025-06-18",
                        "capabilities",java.util.Map.of("tools",java.util.Map.of()),"serverInfo",java.util.Map.of("name","fixture","version","1"));
                case "tools/list" -> {
                    if(!ready) throw new IllegalStateException("未收到 initialized");
                    String name=request.path("params").has("cursor")?"fail":"echo";
                    var tool=java.util.Map.of("name",name,"description","fixture","inputSchema",java.util.Map.of("type","object"),
                            "annotations",java.util.Map.of("readOnlyHint",true));
                    result=name.equals("echo")?java.util.Map.of("tools",java.util.List.of(tool),"nextCursor","page2")
                            :java.util.Map.of("tools",java.util.List.of(tool));
                }
                case "tools/call" -> {
                    if(mode.equals("mcp-hold")) Thread.sleep(30_000);
                    if(mode.equals("mcp-change")) out.println("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}");
                    boolean error=request.path("params").path("name").asText().equals("fail");
                    result=java.util.Map.of("content",java.util.List.of(java.util.Map.of("type","text","text",error?"remote failure":request.path("params").path("arguments").path("text").asText("echo"))),"isError",error);
                }
                default -> result=java.util.Map.of();
            }
            var response=json.createObjectNode(); response.put("jsonrpc","2.0"); response.set("id",request.get("id"));
            response.set("result",json.valueToTree(result)); out.println(json.writeValueAsString(response));
        }
    }
}
