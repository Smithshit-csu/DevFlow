package com.clicoding.os;

import java.io.IOException;
import java.io.Writer;
import java.nio.file.Path;
import java.time.Duration;

/** 权限裁决之后的命令执行边界，供 Shell 工具、工作流步骤和验收命令共用。 */
@FunctionalInterface
public interface CommandExecutor {
    /** 保留已有评测、宿主机显式模式和嵌入调用方使用的平台 Shell。 */
    CommandExecutor HOST = (workspace, command, timeout, cap, mergeOutput, tee) -> {
        ProcessBuilder builder = new ProcessBuilder(ShellSupport.shellCommand(command))
                .directory(workspace.toFile()).redirectErrorStream(mergeOutput)
                .redirectInput(ProcessBuilder.Redirect.from(ShellSupport.nullDevice()));
        ShellSupport.sanitizeEnvironment(builder.environment());
        return ProcessIO.run(builder, null, timeout, cap, tee);
    };

    ProcessIO.Result run(Path workspace, String command, Duration timeout, int cap, boolean mergeOutput, Writer tee)
            throws IOException, InterruptedException;

    default String environment() {
        String os = System.getProperty("os.name", "未知系统");
        return ShellSupport.isWindows()
                ? os + " 宿主机，Shell 为 cmd.exe，常用命令有 dir、type 和 findstr。"
                    + " 使用 Unix 工具需先确认宿主机已安装，例如通过 where git 查找 Git 附带的工具。"
                : os + " 宿主机，Shell 为 /bin/sh，常用命令有 ls、cat 和 grep。";
    }
}
