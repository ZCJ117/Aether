package cn.zcj.aether.api.dto;

import lombok.Data;

import java.util.List;

@Data
public class ChatResponseDTO {

    private String content; //内容反馈

    /** P0-1：本轮工具调用状态（success | error | quota_exhausted） */
    private List<ToolCallStatusDTO> toolCalls;

}
