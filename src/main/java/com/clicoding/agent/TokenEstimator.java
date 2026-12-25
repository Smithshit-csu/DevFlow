package com.clicoding.agent;

import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.ToolCall;
import com.clicoding.llm.ToolDefinition;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Token 估算器 —— 在不调用 API 的前提下估算文本的 token 数量。
 *
 * <p><b>为什么需要估算而不是精确计数？</b>
 * <ul>
 *   <li>精确计数需要用模型对应的<b>分词器</b>（tokenizer，如 tiktoken），
 *       不同厂商、不同模型的分词规则都不一样，全部内置进来代价很高</li>
 *   <li>而且 tokenizer 本身是计算密集的，每次请求前跑一遍会拖慢响应</li>
 * </ul>
 * 我们需要它的场景是"**预警**"：上下文快满了吗？这一轮大概要花多少钱？
 * 这类判断对 ±20% 的误差完全可以容忍。
 *
 * <p><b>估算依据</b>：主流模型用的是 BPE（字节对编码）分词，
 * 实测经验值是：
 * <ul>
 *   <li>英文：约 <b>4 个字符 = 1 token</b>（≈ 0.75 个单词）</li>
 *   <li>中文：约 <b>1.5 个字符 = 1 token</b></li>
 * </ul>
 * 中文比英文"贵"得多 —— 同样一段话，中文消耗的 token 通常是英文的 2 倍左右。
 * 这直接影响成本和上下文容量，是中文场景必须知道的常识。
 *
 * <p><b>面试点</b>：为什么不能简单地用 {@code text.length() / 4}？
 * 因为那套系数是按英文校准的。一个汉字在 UTF-8 里占 3 字节、在 Java 里占 1 个 char，
 * 但它在 BPE 分词后往往独占 1 个甚至多个 token。不做区分会严重低估中文的开销。
 */
public final class TokenEstimator {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 每条消息的固定结构开销。
     *
     * <p>消息在协议里不是裸文本，而是一个 JSON 对象：
     * {@code {"role":"user","content":"..."}} —— role 字段、花括号、引号、冒号
     * 都要占用 token。OpenAI 官方文档给出的经验值是每条消息额外 4 个左右。
     */
    private static final int PER_MESSAGE_OVERHEAD = 4;

    /** 回复的起始开销：模型开始生成前，协议会插入一个 assistant 起始标记 */
    private static final int REPLY_PRIMING_OVERHEAD = 3;

    /**
     * 中文压缩率：平均多少个汉字折合 1 个 token。
     *
     * <p>这个值<b>不是拍脑袋定的，是实测出来的</b>。方法叫"差值法"：
     * 分别发送一段 2 字和一段 87 字的纯中文文本，比较 API 返回的真实 prompt_tokens，
     * 差值 85 个汉字对应 40 个 token，得出约 <b>2.12 字符/token</b>。
     *
     * <p>这里取 2.0 而不是 2.12，是刻意的保守选择：
     * 低估压缩率会导致"撞上窗口才报警"，高估只是"提前预警"，后者代价小得多。
     *
     * <p>注意这个值<b>依赖于具体模型的分词器</b>。DeepSeek 对中文的编码效率较高，
     * 换成 GPT-4o 系列或 Claude 会有出入。这是估算的根本局限 ——
     * 也正因如此，估算只用于"预警"，绝不能用于计费。
     */
    private static final double CJK_CHARS_PER_TOKEN = 2.0;

    /** 英文与符号的压缩率，OpenAI 官方文档给出的经验值 */
    private static final double OTHER_CHARS_PER_TOKEN = 4.0;

    /** 工具 Schema 与描述也是实际请求的一部分，按真实序列化文本估算。 */
    public static int estimateTools(List<ToolDefinition> tools) {
        if (tools == null || tools.isEmpty()) return 0;
        try {
            return estimate(MAPPER.writeValueAsString(tools));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException("无法估算工具定义", e);
        }
    }

    private TokenEstimator() {
        // 工具类，禁止实例化
    }

    /**
     * 估算一段文本的 token 数。
     *
     * @return 估算值；null 或空串返回 0
     */
    public static int estimate(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); i++) {
            if (isCjk(text.charAt(i))) {
                cjk++;
            } else {
                other++;
            }
        }
        return (int) Math.ceil(cjk / CJK_CHARS_PER_TOKEN + other / OTHER_CHARS_PER_TOKEN);
    }

    /**
     * 估算整个消息列表发出去会消耗多少 prompt token。
     *
     * <p>这就是"上下文占用了多少"的度量。
     */
    public static int estimateMessages(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int total = REPLY_PRIMING_OVERHEAD;
        for (ChatMessage message : messages) {
            total += estimateMessage(message);
        }
        return total;
    }

    /**
     * 估算单条消息的 token 开销。
     *
     * <p><b>【缺陷修复】这里必须把 tool_calls 的 name 和 arguments 也算进去。</b>
     *
     * <p>原来的实现只算了 {@code content}：
     * <pre>
     *   total += estimate(message.content()) + PER_MESSAGE_OVERHEAD;
     * </pre>
     * 而"模型请求调用工具"的那条 assistant 消息，<b>content 是 null</b>
     * （协议规定它只表达调用意图，不说话）。于是它只被算了 4 个结构开销 ——
     * 可它携带的 {@code arguments} 是要原样发给模型的，
     * 而 {@code write_file} 的 content 参数可能是<b>几千字</b>。
     *
     * <p>后果是上下文占用被<b>系统性低估</b>：一次写大文件的操作，
     * 实际吃掉几千 token，而估算器只记了 4 个。等到真正撞上窗口时，
     * 估算值可能还显示"才用了 40%"。
     *
     * <p>这个缺陷在 Day 11 之前一直没造成问题 —— 因为估算只用于
     * "提前预警"，低估的后果是"预警来晚了"。但<b>上下文压缩一旦
     * 建立在错误的度量上，就会在错误的时机触发</b>：该压的时候不压，
     * 不该压的时候乱压。所以必须先修度量，再修策略。
     *
     * <p>（这也是一条通用经验：<b>任何自动决策，都要先确认它的输入是对的。</b>
     * 否则策略写得再漂亮，也是在一个错误的基础上调参。）
     */
    public static int estimateMessage(ChatMessage message) {
        if (message == null) {
            return 0;
        }
        int total = PER_MESSAGE_OVERHEAD + estimate(message.content());
        for (ToolCall call : message.toolCalls()) {
            total += estimate(call.name()) + estimate(call.arguments());
        }
        return total;
    }

    /**
     * 判断字符是否属于"一个字符 ≈ 一个 token"的表意文字。
     *
     * <p>覆盖了中日韩文字与全角标点。用 char 范围比较而不是
     * {@code Character.UnicodeBlock}，是因为前者更快且不需要构造对象 ——
     * 这个方法会对每个字符调用一次，性能敏感。
     */
    private static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF)      // CJK 统一表意文字（常用汉字）
                || (c >= 0x3400 && c <= 0x4DBF)  // CJK 扩展 A（生僻字）
                || (c >= 0xF900 && c <= 0xFAFF)  // CJK 兼容表意文字
                || (c >= 0x3000 && c <= 0x303F)  // CJK 标点（。、「」等）
                || (c >= 0xFF00 && c <= 0xFFEF)  // 全角字符（，：？！等）
                || (c >= 0x3040 && c <= 0x30FF)  // 日文平假名 + 片假名
                || (c >= 0xAC00 && c <= 0xD7AF); // 韩文谚文
    }
}
