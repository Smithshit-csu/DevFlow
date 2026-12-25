package com.clicoding.tool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSON Schema 构造器 —— 用链式调用描述工具参数。
 *
 * <p><b>为什么需要 JSON Schema？</b>
 * 模型要调用工具，就必须知道"这个工具接受哪些参数、每个参数是什么类型、哪些必填"。
 * 自然语言描述（"传一个路径给它"）模型能懂，但不够精确 ——
 * 它可能会编造出 {@code filepath} / {@code filename} / {@code path} 各种拼写。
 * Schema 是<b>结构化的契约</b>，把参数名和类型钉死，大幅降低"模型调错参数"的概率。
 *
 * <p><b>什么是 JSON Schema？</b>
 * 一个用 JSON 描述 JSON 结构的标准（IETF 规范）。核心关键字：
 * <pre>
 *   {
 *     "type": "object",
 *     "properties": {
 *       "path":  { "type": "string",  "description": "文件路径" },
 *       "limit": { "type": "integer", "description": "最多读取行数" }
 *     },
 *     "required": ["path"]
 *   }
 * </pre>
 * 注意 {@code required} 是<b>独立的数组</b>，而不是写在每个属性里的布尔值 ——
 * 这是 JSON Schema 的设计（属性定义与必填声明分离），初学时容易踩坑。
 *
 * <p><b>为什么用链式构造器，而不是反射自动生成？</b>
 * 这是本项目一个重要的设计决策，详见 docs/day04-tools.md 的权衡分析。
 * 简单说：反射方案（扫描注解自动生成）看起来省事，但表达力受限，
 * 复杂约束（枚举、嵌套对象、条件必填）很难优雅支持，而且把 schema 和 Java 类型
 * 绑死后，想让同一个工具暴露不同的 schema 就做不到了。
 * 主流 Agent（Claude Code、MCP 生态）都用显式声明。
 */
public final class JsonSchema {

    private final Map<String, Object> properties = new LinkedHashMap<>();
    private final List<String> required = new ArrayList<>();

    private JsonSchema() {
    }

    /** 开始构造一个对象类型（绝大多数工具的入参都是一个对象） */
    public static JsonSchema object() {
        return new JsonSchema();
    }

    // ------------------------------------------------------------------
    // 参数声明：每个方法对应一种 JSON Schema 类型
    // ------------------------------------------------------------------

    public JsonSchema string(String name, String description) {
        return string(name, description, false);
    }

    public JsonSchema string(String name, String description, boolean required) {
        return add(name, "string", description, required);
    }

    public JsonSchema integer(String name, String description) {
        return integer(name, description, false);
    }

    public JsonSchema integer(String name, String description, boolean required) {
        return add(name, "integer", description, required);
    }

    public JsonSchema bool(String name, String description) {
        return bool(name, description, false);
    }

    public JsonSchema bool(String name, String description, boolean required) {
        return add(name, "boolean", description, required);
    }

    /**
     * 枚举类型参数：取值只能是给定集合中的一个。
     *
     * <p>这是 Schema 相比自然语言描述最有价值的地方 ——
     * 它<b>从源头消除了歧义</b>。想表达"按修改时间还是按名字排序"，
     * 用自然语言描述模型可能返回 {@code "time"} / {@code "mtime"} / {@code "modified"}；
     * 用枚举声明，模型只能从 {@code ["mtime", "name"]} 里选一个。
     *
     * <p>实践中这条经验很值钱：<b>凡是取值有限的参数，一律用枚举而不是字符串</b>。
     */
    public JsonSchema enumOf(String name, String description, List<String> values, boolean isRequired) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "string");
        schema.put("description", description);
        schema.put("enum", List.copyOf(values));
        if (isRequired) {
            required.add(name);
        }
        properties.put(name, schema);
        return this;
    }

    public JsonSchema enumOf(String name, String description, List<String> values) {
        return enumOf(name, description, values, false);
    }

    // ------------------------------------------------------------------

    /**
     * 参数名刻意用 {@code isRequired} 而不是 {@code required} ——
     * 后者会和字段 {@code required} 同名，导致遮蔽（shadowing）。
     * 这类 bug 编译器不一定报错（比如把 {@code this.required.add(x)} 写成
     * {@code required.add(x)} 时，如果参数恰好是个集合就静默错了），
     * <b>用命名避开遮蔽，比事后调试便宜得多</b>。
     */
    private JsonSchema add(String name, String type, String description, boolean isRequired) {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", type);
        property.put("description", description);
        properties.put(name, property);
        if (isRequired) {
            required.add(name);
        }
        return this;
    }

    /**
     * 产出最终的 Schema 结构。
     *
     * <p>返回 {@code Map} 而不是 Jackson 的 {@code ObjectNode}：
     * tool 包不应该依赖具体的 JSON 库。这样将来换掉 Jackson（比如换成 Gson）
     * 时，所有工具类的代码一行都不用改 —— 依赖倒置的思想贯彻到数据表示层。
     *
     * <p><b>【P2 修复】全程用 {@link LinkedHashMap} 保持插入顺序。</b>
     *
     * <p>之前用 {@code Map.of} / {@code Map.copyOf}，它们返回的是<b>不可变哈希表</b>，
     * <b>不保证遍历顺序</b>（{@code Map.copyOf} 甚至会随机化顺序以暴露依赖顺序的代码）。
     * 这和项目其他地方反复强调的"顺序稳定对 prompt 缓存友好"直接矛盾：
     * <ul>
     *   <li>JSON 序列化后的键顺序可能每次进程启动都不同</li>
     *   <li>工具参数在 schema 里的排列可能变化</li>
     *   <li>而 prompt 缓存是<b>按字节前缀精确匹配</b>的 —— 顺序一变，缓存全部失效</li>
     * </ul>
     *
     * <p>顺序在此处不影响<b>正确性</b>（JSON 对象本无序），但影响<b>成本</b>。
     * 这类"不影响功能只影响成本"的问题最容易被忽略，也最难在事后归因。
     */
    public Map<String, Object> build() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        // 没有必填参数时省略 required 字段，比给个空数组更干净
        if (!required.isEmpty()) {
            schema.put("required", List.copyOf(required));
        }
        // 用 unmodifiableMap 而不是 Map.copyOf —— 前者是"只读视图"，保留底层
        // LinkedHashMap 的迭代顺序；后者是"拷贝成不可变哈希表"，会丢顺序
        return Collections.unmodifiableMap(schema);
    }
}
