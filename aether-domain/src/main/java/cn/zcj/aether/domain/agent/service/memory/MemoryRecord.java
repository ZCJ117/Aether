package cn.zcj.aether.domain.agent.service.memory;

import lombok.Builder;
import lombok.Value;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 记忆记录。
 */
@Value
@Builder
public class MemoryRecord {
    /** 唯一标识 */
    String id;

    /** 记忆文本内容 */
    String content;

    /** Embedding 向量 */
    float[] embedding;

    /** 作用域 */
    MemoryScope scope;

    /** 分类标签 */
    List<String> categories;

    /** 扩展元数据 */
    Map<String, Object> metadata;

    /** 重要性（0.0～1.0） */
    float importance;

    /** 创建时间 */
    Instant createdAt;

    /** 最后访问时间 */
    Instant lastAccessedAt;

    /** 访问次数 */
    int accessCount;

    /** 是否为私密记忆 */
    boolean isPrivate;

    /** 来源：user_manual / agent_extracted / system */
    String source;

    /** P1(4.3): 生命周期状态 —— true=已被遗忘曲线归档（软删；检索默认过滤，再次写入可复活） */
    @Builder.Default
    boolean archived = false;

    /** V2: 写入语义 —— 新信息 / 重复 / 修改 / 闲聊（LLM 编码推断，缺失为 UNKNOWN） */
    @Builder.Default
    Kind kind = Kind.NEW;

    /** V2: 时效性 —— 长期有效 / 仅本次对话有效（决定衰减半衰期） */
    @Builder.Default
    Durability durability = Durability.LASTING;

    /** V2: 已被新记忆取代（冲突判定的 contradicted）；检索默认过滤，不物理删除 */
    @Builder.Default
    boolean superseded = false;

    /** V2: 写入语义分类。UNKNOWN 表示未经过 LLM 编码或解析失败。 */
    public enum Kind { NEW, RESTATES, CHANGES, CHATTER, UNKNOWN }

    /** V2: 时效性分类。 */
    public enum Durability { LASTING, MOMENTARY }
}
