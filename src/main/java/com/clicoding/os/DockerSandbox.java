package com.clicoding.os;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.File;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/** 通过本机 Docker Linux 引擎运行一次命令，容器只共享当前工作区。 */
public final class DockerSandbox implements CommandExecutor {
    public static final String DEFAULT_IMAGE = "eclipse-temurin:21-jdk";
    private static final String CONTAINER_WORKSPACE = "/workspace";
    private static final Duration CLEANUP_TIMEOUT = Duration.ofSeconds(5);
    private static final int CONTROL_OUTPUT_LIMIT = 4096;
    private static final int IMAGE_METADATA_LIMIT = 65_536;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern IMAGE_REFERENCE = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._:/@-]{0,255}");
    private static final Pattern IMAGE_ID = Pattern.compile("sha256:[a-f0-9]{64}");
    private final String image;
    private final DockerCli cli;

    public DockerSandbox(String image) {
        this(image, DockerSandbox::runLocalDocker);
    }

    DockerSandbox(String image, DockerCli cli) {
        if (image == null || !IMAGE_REFERENCE.matcher(image).matches()) {
            throw new IllegalArgumentException("Docker 沙箱镜像名无效");
        }
        this.image = image;
        this.cli = cli;
    }

    @Override
    public String environment() {
        return "Docker Linux 沙箱（" + image + "），Shell 为 /bin/sh，工作目录为 /workspace，禁止联网。";
    }

    /** 调用方持有工作区锁后，清理精确挂载该目录的遗留容器。 */
    public void cleanupWorkspace(Path workspace) throws IOException, InterruptedException {
        cleanupWorkspaces(List.of(workspace));
    }

    public void cleanupWorkspaces(List<Path> workspaces) throws IOException, InterruptedException {
        Path workspace = workspaces.getFirst();
        Path root = workspace.toAbsolutePath().normalize();
        var roots = workspaces.stream().map(p -> p.toAbsolutePath().normalize()).toList();
        Path config = Files.createTempDirectory("clicoding-docker-recovery-");
        try {
            var listed = cli.run(root, config, List.of("container", "ls", "-aq", "--filter", "name=clicoding-sandbox-"),
                    null, Duration.ofSeconds(10), 65_536, false, null);
            if (listed.timedOut() || listed.exitCode() != 0 || listed.truncated())
                throw dockerError("无法查询遗留容器", listed);
            for (String id : listed.stdout().lines().filter(s -> s.matches("[a-f0-9]{12,64}")).toList()) {
                var inspected = cli.run(root, config, List.of("container", "inspect", id),
                        null, Duration.ofSeconds(10), 65_536, false, null);
                if (inspected.timedOut() || inspected.exitCode() != 0 || inspected.truncated())
                    throw dockerError("无法检查遗留容器 " + id, inspected);
                var data = JSON.readTree(inspected.stdout()).get(0);
                if (!data.path("Name").asText().matches("/clicoding-sandbox-[a-f0-9-]{36}")) continue;
                for (var mount : data.path("Mounts")) {
                    if (!mount.path("Type").asText().equals("bind")
                            || !mount.path("Destination").asText().equals(CONTAINER_WORKSPACE)) continue;
                    if (!roots.contains(Path.of(mount.path("Source").asText()).toAbsolutePath().normalize())) continue;
                    try (var cleanup = new ContainerCleanup(root, config, id)) { }
                    System.err.println("[恢复] 已清理遗留容器 " + id);
                }
            }
        } finally { Files.deleteIfExists(config); }
    }

    @Override
    public ProcessIO.Result run(Path workspace, String command, Duration timeout, int cap, boolean mergeOutput, Writer tee)
            throws IOException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("命令已取消");
        long deadline = System.nanoTime() + timeout.toNanos();
        Path root = workspace.toRealPath();
        String mount = workspaceMount(root);
        Path config = Files.createTempDirectory("clicoding-docker-");
        try {
            // 新版引擎会省略未声明的 Volumes，直接在模板中引用该键会让 inspect 报错。
            var inspected = cli.run(root, config, List.of("image", "inspect", "--format={{.Id}} {{.Os}} {{json .Config}}", image),
                    null, remaining(deadline), IMAGE_METADATA_LIMIT, false, null);
            if (inspected.timedOut()) return inspected;
            String id = checkedImage(inspected);
            String user = containerUser(config);
            return runContainer(root, config, mount, id, user, command, deadline, cap, mergeOutput, tee);
        } finally {
            Files.deleteIfExists(config);
        }
    }

    private ProcessIO.Result runContainer(Path root, Path config, String mount, String imageId, String user,
                                          String command, long deadline, int cap, boolean mergeOutput, Writer tee)
            throws IOException, InterruptedException {
        String name = "clicoding-sandbox-" + UUID.randomUUID();
        ProcessIO.Result result = null;
        // 杀掉的是 Docker 客户端，守护进程中的容器需要单独删除。先创建再启动，
        // 即使创建请求在取消后才到达，也没有执行命令的机会。
        try (var container = new ContainerCleanup(root, config, name)) {
            result = cli.run(root, config, List.of("container", "create", "--name", name,
                            "--pull=never", "--interactive", "--init", "--network=none", "--mount", mount,
                            "--workdir", CONTAINER_WORKSPACE, "--user", user, "--env", "HOME=/tmp",
                            "--cap-drop=ALL", "--security-opt=no-new-privileges", "--pids-limit=128",
                            "--memory=1g", "--cpus=2", "--log-driver=none", "--entrypoint", "/bin/sh", imageId, "-s"),
                    null, remaining(deadline), CONTROL_OUTPUT_LIMIT, false, null);
            if (result.timedOut()) return result;
            if (result.exitCode() != 0) throw dockerError("创建容器失败", result);

            // 通过 stdin 传递命令，避免宿主机 Shell 或 Windows 参数转义解释它。
            // 真正的命令仍然从空设备读取 stdin，与宿主机执行方式一致。
            String script = "exec /bin/sh -c '" + command.replace("'", "'\"'\"'") + "' </dev/null\n";
            result = cli.run(root, config, List.of("container", "start", "--attach", "--interactive", name),
                    script, remaining(deadline), cap, mergeOutput, tee);
            return result;
        } catch (IOException e) {
            if (result == null || !result.timedOut()) throw e;
            return new ProcessIO.Result(result.exitCode(), result.stdout(), result.stderr() + "\n" + e.getMessage(),
                    true, result.truncated());
        } catch (InterruptedException e) {
            if (e.getSuppressed().length > 0) {
                throw new InterruptedException("命令已取消，" + e.getSuppressed()[0].getMessage());
            }
            throw e;
        }
    }

    private String checkedImage(ProcessIO.Result result) throws IOException {
        if (result.exitCode() != 0) {
            throw dockerError("无法读取本地镜像 " + image + "。请启动 Docker 并提前准备该镜像", result);
        }
        String[] metadata = result.stdout().strip().split(" ", 3);
        if (metadata.length != 3 || !IMAGE_ID.matcher(metadata[0]).matches() || !metadata[1].equals("linux")) {
            throw new IOException("Docker 沙箱需要本地 Linux 镜像：" + image);
        }
        if (result.truncated()) throw new IOException("Docker 沙箱镜像配置超过读取上限：" + image);
        var config = JSON.readTree(metadata[2]);
        if (!config.isObject()) throw new IOException("Docker 沙箱镜像配置无效：" + image);
        var volumes = config.path("Volumes");
        if (!volumes.isMissingNode() && !volumes.isNull() && !(volumes.isObject() && volumes.isEmpty())) {
            throw new IOException("沙箱镜像不得声明额外的 VOLUME：" + image);
        }
        // 用不可变的镜像 ID 创建，避免检查后标签被切换到另一镜像。
        return metadata[0];
    }

    private static String workspaceMount(Path workspace) throws IOException {
        String source = workspace.toString();
        if (workspace.getParent() == null || source.indexOf(',') >= 0 || source.indexOf('"') >= 0
                || source.indexOf('\n') >= 0 || source.indexOf('\r') >= 0) {
            throw new IOException("Docker 沙箱需要普通工作区目录，路径不能为磁盘根目录或含逗号、引号和换行");
        }
        return "type=bind,source=" + source + ",target=" + CONTAINER_WORKSPACE + ",bind-recursive=disabled";
    }

    private static String containerUser(Path config) throws IOException {
        if (!config.getFileSystem().supportedFileAttributeViews().contains("unix")) return "1000:1000";
        // 临时目录归当前进程所有，用其属主运行，保留 Linux 工作区的写入权限。
        int uid = (Integer) Files.getAttribute(config, "unix:uid");
        int gid = (Integer) Files.getAttribute(config, "unix:gid");
        return uid == 0 ? "1000:1000" : uid + ":" + gid;
    }

    private static Duration remaining(long deadline) {
        return Duration.ofNanos(Math.max(0, deadline - System.nanoTime()));
    }

    private static IOException dockerError(String operation, ProcessIO.Result result) {
        return new IOException("Docker 沙箱：" + operation + "\n" + result.stderr().strip());
    }

    private static ProcessIO.Result runLocalDocker(Path root, Path config, List<String> args, String input,
                                                   Duration timeout, int cap, boolean mergeOutput, Writer tee)
            throws IOException, InterruptedException {
        if (timeout.isZero()) return new ProcessIO.Result(-1, "", "", true, false);
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Docker 命令已取消");
        String endpoint = ShellSupport.isWindows() ? "npipe:////./pipe/dockerDesktopLinuxEngine" : "unix:///var/run/docker.sock";
        // 空客户端配置隔离代理变量，固定本地端点防止工作区挂载被解释为远程主机路径。
        var argv = new ArrayList<>(List.of(dockerExecutable(root), "--config", config.toString(), "--host", endpoint));
        argv.addAll(args);
        var builder = new ProcessBuilder(argv).directory(config.toFile()).redirectErrorStream(mergeOutput);
        builder.environment().keySet().removeIf(key -> key.regionMatches(true, 0, "DOCKER_", 0, 7));
        ShellSupport.sanitizeEnvironment(builder.environment());
        return ProcessIO.run(builder, input, timeout, cap, tee, StandardCharsets.UTF_8);
    }

    private static String dockerExecutable(Path workspace) throws IOException {
        boolean windows = ShellSupport.isWindows();
        String docker = windows ? "docker.exe" : "docker";
        String path = System.getenv("PATH");
        for (String entry : (path == null ? "" : path).split(Pattern.quote(File.pathSeparator))) {
            Path candidate = Path.of(entry).resolve(docker);
            if (!candidate.isAbsolute() || !Files.isRegularFile(candidate)) continue;
            // Windows 的 Java ACL 查询可能拒绝已安装的 .exe，实际执行权限由 CreateProcess 裁决。
            if (!windows && !Files.isExecutable(candidate)) continue;
            Path resolved = candidate.toRealPath();
            if (!candidate.normalize().startsWith(workspace) && !resolved.startsWith(workspace)) return resolved.toString();
        }
        throw new IOException("Docker 沙箱：请将已安装的 Docker 客户端加入 PATH");
    }

    /** 记录创建前约定的名字，使失败或取消也能请求清理。 */
    private final class ContainerCleanup implements AutoCloseable {
        private final Path workspace;
        private final Path config;
        private final String name;

        private ContainerCleanup(Path workspace, Path config, String name) {
            this.workspace = workspace;
            this.config = config;
            this.name = name;
        }

        @Override
        public void close() throws IOException {
            boolean interrupted = Thread.interrupted();
            try {
                var removed = cli.run(workspace, config, List.of("container", "rm", "--force", name),
                        null, CLEANUP_TIMEOUT, CONTROL_OUTPUT_LIMIT, false, null);
                if (removed.timedOut() || (removed.exitCode() != 0 && !removed.stderr().contains("No such container"))) {
                    throw dockerError("无法确认容器已清理：" + name, removed);
                }
            } catch (InterruptedException e) {
                interrupted = true;
                throw new IOException("清理被中断，无法确认容器已删除：" + name, e);
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    /** 只暴露 Docker 调用边界，便于离线验证创建参数及失败清理行为。 */
    @FunctionalInterface
    interface DockerCli {
        ProcessIO.Result run(Path workspace, Path config, List<String> args, String input,
                             Duration timeout, int cap, boolean mergeOutput, Writer tee)
                throws IOException, InterruptedException;
    }
}
