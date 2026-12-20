package cn.zcj.aether.api.dto;

import lombok.Data;

@Data
public class ToolCallStatusDTO {

    private String toolCallId;
    private String toolName;
    /** success | error | quota_exhausted */
    private String status;
    private boolean error;
    /** 工具输出/错误摘要（同步接口用于裁判核验，超长截断） */
    private String output;
}
