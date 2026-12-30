package com.clicoding.os;

import com.clicoding.agent.AgentListener;
import com.clicoding.llm.ToolCall;
import com.clicoding.tool.PermissionDecision;
import com.clicoding.tool.PermissionManager;
import com.clicoding.tool.ToolRegistry;
import com.clicoding.tool.Workspace;
import com.clicoding.tool.impl.BashTool;
import com.clicoding.workflow.MixedStepExecutor;
import com.clicoding.workflow.PlanSpec;
import com.clicoding.workflow.WorkflowVerifier;
import com.clicoding.hook.HookRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 覆盖 Docker 调用、超时清理和三条受审批的入口，常规测试不需要启动引擎。 */
class DockerSandboxTest {
    private static final String IMAGE_ID = "sha256:" + "a".repeat(64);
    @TempDir Path workspace;

    @Test
    void bindsOnlyWorkspaceAndPassesCommandThroughStdin() throws Exception {
        Path withSpaces = Files.createDirectory(workspace.resolve("project with spaces"));
        List<List<String>> calls = new ArrayList<>();
        StringWriter capture = new StringWriter();
        String command = "printf '%s' \"中文\"\nexit 7";
        DockerSandbox sandbox = new DockerSandbox("local:java", (root, config, args, input, timeout, cap, merge, tee) -> {
            assertEquals(withSpaces.toRealPath(), root);
            assertNotEquals(root, config);
            assertTrue(Files.isDirectory(config));
            calls.add(args);
            if (args.get(1).equals("inspect")) {
                assertTrue(args.contains("--format={{.Id}} {{.Os}} {{json .Config}}"));
                return ok(IMAGE_ID + " linux {}");
            }
            if (args.get(1).equals("start")) {
                assertEquals("exec /bin/sh -c 'printf '\"'\"'%s'\"'\"' \"中文\"\nexit 7' </dev/null\n", input);
                assertEquals(8000, cap);
                assertTrue(merge);
                assertSame(capture, tee);
                assertTrue(timeout.compareTo(Duration.ofSeconds(10)) < 0);
                tee.write("中文");
                return new ProcessIO.Result(7, "中文", "", false, false);
            }
            assertNull(input);
            return ok("");
        });

        var result = sandbox.run(withSpaces, command, Duration.ofSeconds(10), 8000, true, capture);
        assertEquals(7, result.exitCode());
        assertEquals("中文", capture.toString());
        assertEquals(List.of("inspect", "create", "start", "rm"), calls.stream().map(args -> args.get(1)).toList());
        List<String> create = calls.get(1);
        assertTrue(create.containsAll(List.of("--network=none", "--pull=never", "--workdir", "/workspace",
                "--cap-drop=ALL", "--security-opt=no-new-privileges", IMAGE_ID)));
        assertEquals(1, create.stream().filter("--mount"::equals).count());
        assertEquals("type=bind,source=" + withSpaces.toRealPath() + ",target=/workspace,bind-recursive=disabled",
                create.get(create.indexOf("--mount") + 1));
        assertFalse(create.contains(command));
        assertEquals(create.get(create.indexOf("--name") + 1), calls.get(2).getLast());
        assertEquals(calls.get(2).getLast(), calls.get(3).getLast());
        assertTrue(calls.get(3).contains("--force"));
    }

    @Test
    void timeoutPreservesPartialOutputAndRemovesContainer() throws Exception {
        List<String> calls = new ArrayList<>();
        DockerSandbox sandbox = new DockerSandbox("local:java", (root, config, args, input, timeout, cap, merge, tee) -> {
            calls.add(args.get(1));
            return switch (args.get(1)) {
                case "inspect" -> ok(IMAGE_ID + " linux {\"Volumes\":{}}");
                case "start" -> new ProcessIO.Result(-1, "partial", "", true, false);
                default -> ok("");
            };
        });
        var result = sandbox.run(workspace, "echo partial", Duration.ofSeconds(3), 1000, true, null);
        assertTrue(result.timedOut());
        assertEquals("partial", result.stdout());
        assertEquals(List.of("inspect", "create", "start", "rm"), calls);
    }

    @Test
    void cancellationCleansUpBeforePropagating() {
        List<String> calls = new ArrayList<>();
        DockerSandbox sandbox = new DockerSandbox("local:java", (root, config, args, input, timeout, cap, merge, tee) -> {
            calls.add(args.get(1));
            if (args.get(1).equals("start")) {
                Thread.currentThread().interrupt();
                throw new InterruptedException("取消");
            }
            if (args.get(1).equals("rm")) assertFalse(Thread.currentThread().isInterrupted());
            return args.get(1).equals("inspect") ? ok(IMAGE_ID + " linux {\"Volumes\":null}") : ok("");
        });
        try {
            assertThrows(InterruptedException.class, () ->
                    sandbox.run(workspace, "echo cancel", Duration.ofSeconds(3), 1000, true, null));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(List.of("inspect", "create", "start", "rm"), calls);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void imageWithAdditionalVolumesAndUnavailableEngineFailBeforeRunningCommand() {
        for (var inspection : List.of(ok(IMAGE_ID + " linux {\"Volumes\":{\"/extra\":{}}}"),
                new ProcessIO.Result(1, "", "Docker engine unavailable", false, false))) {
            DockerSandbox sandbox = new DockerSandbox("local:java", (root, config, args, input, timeout, cap, merge, tee) -> {
                assertEquals("inspect", args.get(1));
                return inspection;
            });
            assertThrows(IOException.class, () ->
                    sandbox.run(workspace, "echo blocked", Duration.ofSeconds(3), 1000, true, null));
        }
    }

    @Test
    void allThreeEntrypointsUseTheSameBackendAfterApproval() throws Exception {
        Workspace root = new Workspace(workspace);
        List<String> executions = new ArrayList<>();
        List<String> approvals = new ArrayList<>();
        CommandExecutor backend = (directory, command, timeout, cap, merge, tee) -> {
            assertEquals(root.root(), directory);
            executions.add(command + "/" + timeout.toSeconds());
            return ok("sandbox output");
        };
        var checks = List.of(new PlanSpec.Check("command", null, null, "echo verify", 23));
        var step = new PlanSpec.Step("one", "命令步骤", List.of(), List.of(), "通过", checks,
                "command", "general", null, List.of(), 0, "echo step", 17);
        var plan = new PlanSpec("检查", List.of(), List.of(step));
        var listener = new AgentListener() {};
        var call = new ToolCall("bash-1", "bash", "{\"command\":\"echo shell\",\"timeout_seconds\":11}");

        for (boolean allowed : List.of(false, true)) {
            PermissionManager permissions = (tool, summary, paths, args) -> {
                approvals.add(tool.name());
                return allowed ? PermissionDecision.allow() : PermissionDecision.deny("拒绝执行");
            };
            var tools = new ToolRegistry(permissions);
            tools.register(new BashTool(root, backend));
            var steps = new MixedStepExecutor(root, tools, (p, s, c, f, x, l) -> fail("应走命令步骤"), backend);
            var verifier = new WorkflowVerifier(root, permissions, HookRunner.NONE, backend);

            assertEquals(allowed, tools.execute(call).success());
            assertEquals(allowed, steps.execute(plan, step, List.of(), "", "", listener).isCompleted());
            assertEquals(allowed, verifier.verify(step, listener).passed());
            if (!allowed) assertTrue(executions.isEmpty());
        }
        assertEquals(List.of("bash", "workflow_command", "workflow_verify", "bash", "workflow_command", "workflow_verify"), approvals);
        assertEquals(List.of("echo shell/11", "echo step/17", "echo verify/23"), executions);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CLICODING_TEST_DOCKER", matches = "true")
    void realDockerUsesWorkspaceAndTerminatesTimedOutCommand() throws Exception {
        DockerSandbox sandbox = new DockerSandbox(DockerSandbox.DEFAULT_IMAGE);
        Files.writeString(workspace.resolve("input.txt"), "workspace value");
        var result = sandbox.run(workspace, "pwd; cat input.txt; printf '%s' '你好' > output.txt; exit 7",
                Duration.ofSeconds(30), 8000, true, null);
        assertEquals(7, result.exitCode(), result.stdout());
        assertTrue(result.stdout().contains("/workspace"));
        assertTrue(result.stdout().contains("workspace value"));
        assertEquals("你好", Files.readString(workspace.resolve("output.txt")));

        var timedOut = sandbox.run(workspace, "echo started; sleep 30",
                Duration.ofSeconds(8), 8000, true, null);
        assertTrue(timedOut.timedOut());
        assertTrue(timedOut.stdout().contains("started"));
    }

    private static ProcessIO.Result ok(String output) {
        return new ProcessIO.Result(0, output, "", false, false);
    }

    @Test
    void startupRemovesOnlyExactWorkspaceContainers() throws Exception {
        List<String> removed = new ArrayList<>();
        Path other = Files.createDirectory(workspace.resolve("other"));
        DockerSandbox sandbox = new DockerSandbox("local:java", (root, config, args, input, timeout, cap, merge, tee) -> {
            if (args.get(1).equals("ls")) return ok("aaaaaaaaaaaa\nbbbbbbbbbbbb\n");
            if (args.get(1).equals("inspect")) {
                Path source = args.getLast().equals("aaaaaaaaaaaa") ? workspace : other;
                return ok(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(List.of(
                        Map.of("Name", "/clicoding-sandbox-" + "a".repeat(36),
                                "Mounts", List.of(Map.of("Source", source.toString(), "Type", "bind", "Destination", "/workspace"))))));
            }
            if (args.get(1).equals("rm")) removed.add(args.getLast());
            return ok("");
        });
        sandbox.cleanupWorkspace(workspace);
        assertEquals(List.of("aaaaaaaaaaaa"), removed);
    }
}
