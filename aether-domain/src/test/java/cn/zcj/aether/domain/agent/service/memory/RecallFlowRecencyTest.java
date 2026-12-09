package cn.zcj.aether.domain.agent.service.memory;

import cn.zcj.aether.domain.agent.service.memory.core.MemoryProperties;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * V2: 指数新近度公式 —— 0.5^(天数/半衰期)，且 momentary 用更短半衰期。
 *
 * <p>此前该私有方法无任何测试：公式写错（单位换算、半衰期取值）整套测试仍会全绿。</p>
 */
class RecallFlowRecencyTest {

    private static RecallFlow flowWith(double halfLifeDays, double momentaryHalfLifeDays) {
        MemoryProperties props = new MemoryProperties();
        props.getDecay().setHalfLifeDays(halfLifeDays);
        props.getDecay().setMomentaryHalfLifeDays(momentaryHalfLifeDays);
        RecallFlow flow = new RecallFlow();
        ReflectionTestUtils.setField(flow, "memoryProperties", props);
        return flow;
    }

    private static double recency(RecallFlow flow, Instant at, MemoryRecord.Durability d) {
        return (double) ReflectionTestUtils.invokeMethod(flow, "computeRecencyScore", at, d);
    }

    @Test
    void recencyHalvesEveryHalfLife() {
        RecallFlow flow = flowWith(30.0, 7.0);
        Instant now = Instant.now();

        assertEquals(1.0, recency(flow, now, MemoryRecord.Durability.LASTING), 1e-3);
        assertEquals(0.5, recency(flow, now.minus(Duration.ofDays(30)), MemoryRecord.Durability.LASTING), 1e-3);
        assertEquals(0.25, recency(flow, now.minus(Duration.ofDays(60)), MemoryRecord.Durability.LASTING), 1e-3);
    }

    @Test
    void momentaryUsesShorterHalfLife() {
        RecallFlow flow = flowWith(30.0, 7.0);
        Instant twentyDaysAgo = Instant.now().minus(Duration.ofDays(20));

        double lasting = recency(flow, twentyDaysAgo, MemoryRecord.Durability.LASTING);
        double momentary = recency(flow, twentyDaysAgo, MemoryRecord.Durability.MOMENTARY);

        // 0.5^(20/30)=0.63 vs 0.5^(20/7)=0.14 —— 与 PgMemoryDecayStore 归档口径一致
        assertEquals(0.63, lasting, 0.01);
        assertEquals(0.14, momentary, 0.01);
    }

    @Test
    void nullLastAccessedScoresZeroAndNonPositiveHalfLifeScoresOne() {
        RecallFlow flow = flowWith(30.0, 7.0);
        assertEquals(0.0, recency(flow, null, MemoryRecord.Durability.LASTING), 1e-9);
        assertEquals(1.0, recency(flowWith(0.0, 0.0), Instant.now(), MemoryRecord.Durability.LASTING), 1e-9);
    }
}
