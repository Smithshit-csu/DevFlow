package com.clicoding.agent;

/**
 * 子 Agent 的旁路记录工厂（Day 13）。
 *
 * <p><b>为什么子 Agent 的消息不能进主 transcript？</b>
 *
 * <p>因为它会直接破坏 Day 5 立下的那条硬约束：
 * <b>每一条 tool 消息都必须能通过 {@code tool_call_id} 找到它的请求</b>。
 * 主对话里 {@code task} 只占两条消息（一条 assistant 的调用请求、
 * 一条 tool 的结果），而子 Agent 内部可能跑了上百条 ——
 * 那些消息在主历史里全是"找不到父亲的孤儿"，
 * {@code Conversation.validate()} 会当场报错，服务端也会拒绝下一次请求。
 *
 * <p><b>那为什么不干脆丢掉？</b> 因为子 Agent 跑在主上下文之外，
 * 用户当时<b>看不见</b>它做了什么。等它给回一个可疑的结论时，
 * "它到底读了哪几个文件才得出这个判断"就成了唯一能追问的线索 ——
 * 而这个线索只在它的完整过程里。
 *
 * <p>所以：<b>主记录保持干净，旁路记录保持完整</b>，两者用文件分开。
 * 这和 Day 10 处理"会话恢复"时把历史复制一份是同一个取向 ——
 * 宁可多占一点磁盘，也要让每一份数据都能单独读懂。
 *
 * <p><b>为什么是接口？</b> 因为实现要写文件，而写文件属于 {@code session} 包。
 * {@code agent} 包不能依赖 {@code session}（那会形成环：
 * {@code session} 已经通过 {@link MessageSink} 依赖 {@code agent} 了）。
 * 又一次依赖倒置 —— 见 {@link com.clicoding.tool.SubAgentRunner} 的类注释里
 * 关于这件事的完整说明。
 */
public interface SubAgentRecorder {

    /**
     * 为一次子 Agent 任务开一份记录。
     *
     * <p><b>实现必须吞掉自己的异常并返回 null。</b>
     * 记录是锦上添花，不是跑任务的前提 —— 磁盘满了、权限不足、
     * 父会话已经关了，都不该让子 Agent 跑不起来。
     * 这是这个项目一贯的降级方向：附加能力出问题，降级；核心能力出问题，才失败。
     *
     * @param label 任务简述，用来让记录文件一眼能认出是干什么的
     * @return 记录入口；无法记录时返回 null，调用方据此退化成不记录
     */
    Recorder open(String label);

    /**
     * 一份进行中的记录。
     *
     * <p><b>直接继承 {@link MessageSink}</b>，因为它在子 Agent 眼里的角色
     * 就是一个消息出口 —— {@code Conversation} 拿到它就能自动把每条消息
     * 写进去，不需要任何额外接线。这正是 Day 10 把 {@code MessageSink}
     * 设计成接口的红利：<b>今天加一种全新的记录去处，那个类的代码一行没改。</b>
     */
    interface Recorder extends MessageSink {

        /** 记录位置（展示用，比如相对路径）。没有落到文件上时返回 null */
        String location();

        /**
         * 收尾。
         *
         * <p>必须<b>幂等</b>：正常路径会调它，异常路径的 finally 也会调它，
         * 重复写一条结束标记会让记录文件出现两条自相矛盾的结尾。
         */
        void close(String reason);
    }

    /**
     * 不记录。
     *
     * <p>{@code --no-session}、单元测试、以及"记录创建失败"三种情况都会走到它。
     * 用常量而不是每次 new 一个匿名类，理由和 {@link MessageSink#NONE} 一样。
     */
    SubAgentRecorder NONE = label -> null;
}
