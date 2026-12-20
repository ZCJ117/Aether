package cn.zcj.aether.domain.agent.service.chat;

import java.util.List;

/**
 * 同步对话结果：助手文本分片 + 工具调用状态（供同步接口暴露，便于核验回答是否基于成功工具结果）。
 */
public record ChatMessageResult(List<String> outputs, List<ToolCall> toolCalls) {

    public record ToolCall(String toolCallId, String toolName, String status, boolean error, String output) {
    }
}
