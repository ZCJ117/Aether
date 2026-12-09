package cn.zcj.aether.domain.agent.service.memory;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * V2: 编码管线 kind/durability 解析 —— 合法值映射、缺失/非法回退。
 */
class EncodingFlowTest {

    private static EncodingFlow flowReturning(String json) {
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.call(any(Prompt.class))).thenReturn(
            ChatResponse.builder().generations(
                java.util.List.of(new Generation(new AssistantMessage(json)))).build());
        return new EncodingFlow(chatModel);
    }

    @Test
    void parsesKindAndDurability() {
        var result = flowReturning(
            "{\"categories\":[\"偏好\"],\"importance\":0.8,\"kind\":\"changes\"," +
            "\"durability\":\"momentary\",\"shouldConsolidate\":true,\"consolidationHint\":\"编辑器\"}")
            .encode("用户的编辑器已换成 VSCode");

        assertEquals(MemoryRecord.Kind.CHANGES, result.kind());
        assertEquals(MemoryRecord.Durability.MOMENTARY, result.durability());
        assertEquals(0.8f, result.importance(), 1e-6);
        assertEquals(true, result.shouldConsolidate());
    }

    @Test
    void missingKindAndDurabilityFallBack() {
        // 旧版 LLM 输出（无 kind/durability 字段）——不得报错，回退 UNKNOWN/LASTING
        var result = flowReturning(
            "{\"categories\":[],\"importance\":0.5,\"shouldConsolidate\":false,\"consolidationHint\":\"\"}")
            .encode("任意内容");

        assertEquals(MemoryRecord.Kind.UNKNOWN, result.kind());
        assertEquals(MemoryRecord.Durability.LASTING, result.durability());
    }

    @Test
    void invalidEnumValuesFallBack() {
        var result = flowReturning(
            "{\"categories\":[],\"importance\":0.5,\"kind\":\"nonsense\"," +
            "\"durability\":\"forever\",\"shouldConsolidate\":false,\"consolidationHint\":\"\"}")
            .encode("任意内容");

        assertEquals(MemoryRecord.Kind.UNKNOWN, result.kind());
        assertEquals(MemoryRecord.Durability.LASTING, result.durability());
    }

    @Test
    void noChatModelReturnsDefaults() {
        var result = new EncodingFlow(null).encode("任意内容");
        assertEquals(MemoryRecord.Kind.UNKNOWN, result.kind());
        assertEquals(MemoryRecord.Durability.LASTING, result.durability());
        assertEquals(false, result.llmCalled());
    }
}
