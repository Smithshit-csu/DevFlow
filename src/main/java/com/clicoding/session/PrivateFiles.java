package com.clicoding.session;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * 会话文件的权限加固 —— 只有属主能读写。
 *
 * <h2>为什么需要这个？</h2>
 *
 * <p>会话记录里存的东西比"聊天内容"多得多：
 * <ul>
 *   <li>你提的每一个问题、模型的每一句回答</li>
 *   <li><b>agent 用 {@code read_file} 读过的文件内容</b> ——
 *       它可能是 {@code .env}、配置文件、带测试数据的 SQL、甚至是密钥文件</li>
 *   <li>执行过的每一条 shell 命令</li>
 * </ul>
 *
 * <p>而文件默认按 umask 创建，POSIX 平台上通常是 <b>0644（目录 0755）</b> ——
 * 意味着<b>同机器上的其他用户可以直接读走你的全部对话</b>。
 *
 * <p>{@code --help} 里已经提醒过"会话记录会保存…以及工具读到的内容"，
 * 但提醒用户"注意点"和<b>让文件本身就打不开</b>是两回事。
 * 前者靠自觉，后者靠机制 —— 安全设置永远该选后者。
 *
 * <h2>为什么失败时静默跳过？</h2>
 *
 * <p>加固是<b>加分项，不是功能前提</b>。设不上权限的原因通常是：
 * <ul>
 *   <li><b>Windows</b> —— 没有 POSIX 权限模型，{@code setPosixFilePermissions} 会抛
 *       {@link UnsupportedOperationException}。这是完全正常的情况，不该报错</li>
 *   <li>文件系统不支持（FAT、某些网络盘）</li>
 *   <li>权限不足或路径已消失</li>
 * </ul>
 *
 * <p>这些情况下"没能加固"的后果是<b>退回到系统默认</b>，
 * 而不是丢失数据或功能异常。为了它中断会话才是真正的因小失大。
 *
 * <p>（和 {@code FileSupport.copyPermissions} 是同一套容错思路：
 * 能力检测用异常来问，问不到就当没有。）
 */
final class PrivateFiles {

    /** 目录：属主可读写进入 */
    private static final Set<PosixFilePermission> DIR_MODE =
            PosixFilePermissions.fromString("rwx------");

    /**
     * 文件：属主可读写。
     *
     * <p>包级可见是因为 {@code Transcript} 需要把它作为<b>创建属性</b>传给
     * {@code Files.createFile} —— 见那里的注释：权限要在文件诞生那一刻就设好。
     */
    static final Set<PosixFilePermission> FILE_MODE =
            PosixFilePermissions.fromString("rw-------");

    static void asDirectory(Path dir) {
        apply(dir, DIR_MODE);
    }

    static void asFile(Path file) {
        apply(file, FILE_MODE);
    }

    private static void apply(Path path, Set<PosixFilePermission> mode) {
        if (path == null) {
            return;
        }
        try {
            Files.setPosixFilePermissions(path, mode);
        } catch (UnsupportedOperationException | IOException e) {
            // 见类注释：设不上就退回到系统默认，这不是错误
        }
    }

    private PrivateFiles() {
    }
}
