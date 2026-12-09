package cn.zcj.aether.domain.agent.service.memory.lifecycle;

import cn.zcj.aether.domain.agent.service.memory.EncodingFlow;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1(4.3): 写入门槛测试 —— 仅拦"LLM 明确判定为琐碎"，无 LLM/编码失败一律放行。
 */
class MemoryWriteGateTest {

    private static EncodingFlow.EncodeResult llmScored(float importance) {
        return new EncodingFlow.EncodeResult(List.of("tag"), importance, false, "", true, true, 100);
    }

    private static EncodingFlow.EncodeResult defaults() {
        return EncodingFlow.EncodeResult.defaults();
    }

    @Test
    void rejectsLowImportanceWhenLlmScored() {
        assertFalse(MemoryWriteGate.shouldAccept(llmScored(0.3f), 0.6f, true),
                "LLM 打分 0.3 < 0.6 应拒绝");
        assertFalse(MemoryWriteGate.shouldAccept(llmScored(0.59f), 0.6f, true));
    }

    @Test
    void acceptsHighImportance() {
        assertTrue(MemoryWriteGate.shouldAccept(llmScored(0.6f), 0.6f, true), "恰好等于阈值应放行");
        assertTrue(MemoryWriteGate.shouldAccept(llmScored(0.95f), 0.6f, true));
    }

    @Test
    void acceptsWhenNoLlmScoring() {
        // 无 LLM（默认 0.5）或编码失败：门槛不生效，保证无 LLM 环境记忆系统可用
        assertTrue(MemoryWriteGate.shouldAccept(defaults(), 0.6f, true));
        assertTrue(MemoryWriteGate.shouldAccept(llmScored(0.1f), 0.6f, false), "门槛关闭全放行");
    }

    // ===== V2: chatter 拒绝（不看分数） =====

    private static EncodingFlow.EncodeResult chatter(float importance) {
        return new EncodingFlow.EncodeResult(List.of("chat"), importance,
                cn.zcj.aether.domain.agent.service.memory.MemoryRecord.Kind.CHATTER,
                cn.zcj.aether.domain.agent.service.memory.MemoryRecord.Durability.MOMENTARY,
                false, "", true, true, 100);
    }

    @Test
    void rejectsChatterEvenWithHighImportance() {
        assertFalse(MemoryWriteGate.shouldAccept(chatter(0.95f), 0.6f, true, true),
                "chatter 直接拒绝，即使 LLM 给了高分");
        assertTrue(MemoryWriteGate.shouldAccept(chatter(0.95f), 0.6f, true, false),
                "rejectChatter=false 时按分数判定，高分 chatter 放行");
    }

    @Test
    void nonChatterStillJudgedByScore() {
        var fact = new EncodingFlow.EncodeResult(List.of("fact"), 0.9f,
                cn.zcj.aether.domain.agent.service.memory.MemoryRecord.Kind.NEW,
                cn.zcj.aether.domain.agent.service.memory.MemoryRecord.Durability.LASTING,
                false, "", true, true, 100);
        assertTrue(MemoryWriteGate.shouldAccept(fact, 0.6f, true, true));
    }
}
