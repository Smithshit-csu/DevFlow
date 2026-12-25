package com.clicoding.session;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.nio.file.Path;
import java.time.OffsetDateTime;

/**
 * 会话元数据 —— transcript 文件的第一行所记录的内容。
 *
 * <p>记录的是"这次会话是在什么环境下发生的"：用了哪个模型、在哪个目录、
 * 什么时间开始、由哪个版本的程序写出来。
 *
 * <p><b>为什么这些信息必须写进文件，而不是只留在内存里？</b>
 *
 * <p>因为恢复时它们是判断依据：
 * <ul>
 *   <li>{@code model} —— 换过模型再恢复，历史里的行为特征就对不上了。
 *       至少要能告诉用户"这份历史是 deepseek-chat 产生的，
 *       而你现在用的是 X"，而不是让他对着一段风格迥异的上下文纳闷</li>
 *   <li>{@code cwd} —— 历史里的文件路径是<b>相对当时的工作目录</b>解析的。
 *       换个目录恢复，同一句话"读一下 pom.xml"指向的可能是另一个文件</li>
 *   <li>{@code version} —— 格式版本号。将来格式变了，靠它决定怎么读旧文件</li>
 * </ul>
 *
 * <p><b>注意这里没有 {@code systemPrompt}。</b> 系统提示词不随会话保存 ——
 * 它是"程序设定"而非"对话内容"（Day 3 区分过这两者，{@code Conversation.clear()}
 * 也是保留 system 的）。恢复时用<b>当前</b>的程序设定更合理：
 * 用户可能刚好改了 CLAUDE.md、换了模型、或者我们发布了新版提示词，
 * 这些改动理应生效。
 *
 * <p>{@code @JsonIgnoreProperties(ignoreUnknown = true)} 是为了向前兼容：
 * 新版本的程序多写了几个字段，旧版本读到不该直接失败。
 * <b>读取端宽容，写入端严格</b> —— 这是长期演进的格式都遵循的规矩
 * （Postel 定律：对收到的要宽容，对发出的要保守）。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record SessionMeta(
        String id,
        int version,
        String model,
        String cwd,
        String app,
        String startedAt,

        /** 从哪个会话恢复而来；全新会话为 null */
        String resumedFrom,

        /**
         * 恢复时对历史做过什么处理（修了配对、丢了无结果的调用……）；没处理过为 null。
         *
         * <p><b>为什么要落到盘上？</b> 因为恢复时的警告只存在于内存里 ——
         * 用户当时可能在忙、可能没注意，而两次恢复之后，
         * <b>历史上少了一轮对话，文件里却找不到任何解释</b>。
         * 记一笔在这里，至少让后来翻这份文件的人（包括几天后的自己）
         * 能看懂"这段历史为什么是不连续的"。
         *
         * <p>它也是 Day 11 的先行版本 —— 上下文压缩同样会"改动历史"，
         * 同样需要在文件里留下一句说明。
         */
        String recoveredNote
) {

    /** 当前的文件格式版本。将来结构有变就 +1，读取端据此走不同的解析分支 */
    public static final int FORMAT_VERSION = 1;

    /** 新建会话的元数据 */
    public static SessionMeta create(String id, String model, Path cwd) {
        return new SessionMeta(
                id,
                FORMAT_VERSION,
                model,
                cwd.toAbsolutePath().normalize().toString(),
                "clicoding",
                OffsetDateTime.now().toString(),
                null,
                null);
    }

    /**
     * 从旧会话恢复出的元数据：新 id、新开始时间，但记下来源。
     *
     * <p><b>{@code sourceId} 是单独传进来的，不是从 {@code old} 里取的。</b>
     * 因为 {@code old} 可能是 null —— 首行元数据损坏时 {@code Transcript.read}
     * 会把它置空，而这时<b>来源 id 其实一直都在</b>：
     * 它就是旧会话的<b>文件名</b>。只信元数据的话，一个损坏的首行会让
     * "✓ 已恢复会话 xxx" 这句提示凭空消失，用户以为恢复失败了。
     *
     * <p>（这个缺陷是第三轮审查发现的：元数据坏了 → 历史完整恢复 ✅
     * 但来源丢失 → 恢复横幅不显示 ❌。信息明明就在手边。）
     */
    public static SessionMeta resumed(SessionMeta old, String newId, Path cwd,
                                      String sourceId, String recoveredNote) {
        return new SessionMeta(
                newId,
                FORMAT_VERSION,
                old == null ? null : old.model(),
                cwd.toAbsolutePath().normalize().toString(),
                "clicoding",
                OffsetDateTime.now().toString(),
                sourceId,
                recoveredNote);
    }
}
