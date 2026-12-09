package cn.zcj.aether.domain.agent.service.memory.lifecycle;

import cn.zcj.aether.domain.agent.service.memory.MemoryRecord;
import cn.zcj.aether.domain.agent.service.support.LlmJson;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * P1(4.3): 记忆冲突合并 —— 同 scope 同主题（相似度 ≥ consolidationThreshold）新旧记忆冲突时：
 *
 * <ul>
 *   <li>{@code relation}（默认）：LLM 先判关系（duplicate/changes/contradicted/unrelated）
 *       再决定动作（KEEP/MERGE/SUPERSEDE/INSERT_NEW）；LLM 不可用时回退 concat；</li>
 *   <li>{@code concat}（原行为，兼容）：内容拼接 + 重要性均值；</li>
 *   <li>{@code new-wins}：新内容整体替换旧记忆（用户偏好改了旧记忆立即失效）；</li>
 *   <li>{@code llm}：LLM 判定 merge（融合改写）/ replace（新胜旧），失败回退 concat。</li>
 * </ul>
 *
 * <p>V2: relation 策略借鉴 graphiti 的 duplicate/contradicted 二元判定 —— 矛盾不物理删，
 * 旧记录打 {@code superseded} 标记（保留时间线，召回默认过滤）。</p>
 */
@Slf4j
@Component
public class MemoryConflictResolver {

    private static final String RELATION_PROMPT = """
            你是记忆冲突判定助手。同一主题存在一条旧记忆和一条新记忆，请判定二者关系。

            关系定义：
            - duplicate: 新记忆与旧记忆语义相同，没有新增信息
            - changes: 新记忆是旧记忆的补充或修订，两者可以融合为一条
            - contradicted: 新记忆与旧记忆语义互斥（如偏好/事实发生改变），旧记忆应失效
            - unrelated: 二者只是相似，实际讨论的是不同事情

            严格约束：**不得仅凭时间先后推断矛盾**。只有语义上互斥才算 contradicted；
            例如"用户在某公司工作"与"用户换了工作"不是矛盾，但"编辑器是 IDEA"与
            "编辑器是 VSCode"是矛盾。

            请严格返回 JSON（不要 markdown 代码块）：
            {"relation":"duplicate|changes|contradicted|unrelated","content":"<融合后的单条记忆文本；duplicate 时留空>"}

            旧记忆：%s
            新记忆：%s
            """;

    /** relation 策略的合法关系值（与 RELATION_PROMPT 的定义一致） */
    private static final java.util.Set<String> RELATIONS =
            java.util.Set.of("duplicate", "changes", "contradicted", "unrelated");

    private static final String MERGE_PROMPT = """
            你是记忆合并助手。同一主题存在一条旧记忆和一条新记忆，两者可能冲突。
            请判定并返回 JSON（不要 markdown 代码块）：
            {"action":"merge","content":"<融合新旧信息后的单条记忆文本>"}
            或
            {"action":"replace","content":"<以新记忆为准的文本>"}

            旧记忆：%s
            新记忆：%s
            """;

    /** 合并动作 —— 决定调用方如何落库 */
    public enum Action {
        /** 融合进旧记录（更新旧记录） */
        MERGE,
        /** 旧记录失效（superseded=true），新内容另起一条 */
        SUPERSEDE,
        /** 已有记忆已覆盖，不写入 */
        KEEP,
        /** 不合并，走新建 */
        INSERT_NEW
    }

    /** 策略名 */
    private final String strategy;
    private final ChatModel chatModel;

    public MemoryConflictResolver(
            @Autowired(required = false) ChatModel chatModel,
            @Value("${aether.memory.conflict.strategy:relation}") String strategy) {
        this.chatModel = chatModel;
        this.strategy = strategy == null ? "relation" : strategy.trim().toLowerCase();
    }

    /**
     * @param existing    命中的旧记忆
     * @param newContent  新记忆内容
     * @param newImportance 新记忆重要性（LLM 编码分或默认）
     */
    public Outcome resolve(MemoryRecord existing, String newContent, float newImportance) {
        return switch (strategy) {
            case "new-wins" -> new Outcome("new-wins", Action.MERGE, newContent, newImportance);
            case "llm" -> resolveByLlm(existing, newContent, newImportance);
            case "concat" -> new Outcome("concat", Action.MERGE,
                    existing.getContent() + "\n\n" + newContent,
                    (existing.getImportance() + newImportance) / 2);
            default -> resolveByRelation(existing, newContent, newImportance);
        };
    }

    /** V2 默认策略：先判关系，再映射动作；LLM 不可用/失败回退 concat。 */
    private Outcome resolveByRelation(MemoryRecord existing, String newContent, float newImportance) {
        if (chatModel == null) {
            log.debug("conflict.strategy=relation 但 ChatModel 未就绪，回退 concat");
            return concatOutcome(existing, newContent);
        }
        try {
            String prompt = String.format(RELATION_PROMPT,
                    truncate(existing.getContent()), truncate(newContent));
            var response = chatModel.call(new Prompt(new UserMessage(prompt)));
            String text = response.getResult().getOutput().getText();
            JsonNode node = LlmJson.parse(text);
            String relation = node.has("relation") ? node.get("relation").asText("").trim().toLowerCase() : "";
            // 关系取值不在四类之内（缺字段/幻觉标签）：按"判定失败"处理，回退 concat，
            // 不猜测语义 —— 猜测可能把旧事实覆盖掉
            if (!RELATIONS.contains(relation)) {
                log.warn("LLM 返回未知关系值 '{}'，回退 concat", relation);
                return concatOutcome(existing, newContent);
            }
            String content = node.has("content") ? node.get("content").asText("") : "";
            return toOutcome(relation, content, existing, newContent, newImportance);
        } catch (Exception e) {
            log.warn("LLM 关系判定失败，回退 concat: {}", e.getMessage());
            return concatOutcome(existing, newContent);
        }
    }

    private Outcome toOutcome(String relation, String mergedContent, MemoryRecord existing,
                              String newContent, float newImportance) {
        return switch (relation.trim().toLowerCase()) {
            case "duplicate" -> new Outcome("relation-duplicate", Action.KEEP,
                    existing.getContent(), existing.getImportance());
            case "contradicted" -> new Outcome("relation-contradicted", Action.SUPERSEDE,
                    newContent, newImportance);
            case "unrelated" -> new Outcome("relation-unrelated", Action.INSERT_NEW,
                    newContent, newImportance);
            // changes：融合文本缺失时退化为新内容，但动作仍是 MERGE
            default -> new Outcome("relation-changes", Action.MERGE,
                    mergedContent.isBlank() ? newContent : mergedContent,
                    Math.max(existing.getImportance(), newImportance));
        };
    }

    private Outcome resolveByLlm(MemoryRecord existing, String newContent, float newImportance) {
        if (chatModel == null) {
            log.debug("conflict.strategy=llm 但 ChatModel 未就绪，回退 concat");
            return concatOutcome(existing, newContent);
        }
        try {
            String prompt = String.format(MERGE_PROMPT,
                    truncate(existing.getContent()), truncate(newContent));
            var response = chatModel.call(new Prompt(new UserMessage(prompt)));
            String text = response.getResult().getOutput().getText();
            JsonNode node = LlmJson.parse(text);
            String action = node.has("action") ? node.get("action").asText("merge") : "merge";
            String content = node.has("content") ? node.get("content").asText("") : "";
            if (content.isBlank()) {
                return concatOutcome(existing, newContent);
            }
            return new Outcome("replace".equals(action) ? "llm-replace" : "llm-merge",
                    Action.MERGE, content, Math.max(existing.getImportance(), newImportance));
        } catch (Exception e) {
            log.warn("LLM 冲突合并失败，回退 concat: {}", e.getMessage());
            return concatOutcome(existing, newContent);
        }
    }

    private Outcome concatOutcome(MemoryRecord existing, String newContent) {
        return new Outcome("concat-fallback", Action.MERGE,
                existing.getContent() + "\n\n" + newContent, existing.getImportance());
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 500 ? s.substring(0, 500) + "..." : s;
    }

    /** 合并结论：策略（含回退标注）+ 动作 + 合并后内容 + 重要性。 */
    public record Outcome(String strategy, Action action, String content, float importance) {

        /** V2 前调用点兼容：未提供 action 时按 MERGE（原行为：更新旧记录）。 */
        public Outcome(String strategy, String content, float importance) {
            this(strategy, Action.MERGE, content, importance);
        }
    }
}
