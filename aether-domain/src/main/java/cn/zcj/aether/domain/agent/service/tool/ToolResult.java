package cn.zcj.aether.domain.agent.service.tool;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 工具执行结果。
 *
 * <p>P0-1 升级：新增 {@link ErrorType} 枚举，
 * 使上游可区分 VALIDATION / PERMISSION / EXECUTION / TIMEOUT 四类失败，
 * 其中 VALIDATION 错误会被 ReActAgent 的防死循环计数器追踪。
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class ToolResult {

    private String toolCallId;

    private String toolName;

    private String content;

    private boolean error;

    /**
     * 结构化状态：success | error | quota_exhausted。
     * 供提示词回写、SSE 事件与同步接口透传工具结果是否可被引用为实时数据。
     */
    private Status status;

    /**
     * P0-1 新增：错误分类。
     * 为 null 表示成功（error=false），为 VALIDATION 时触发重试计数。
     */
    private ErrorType errorType;

    /** 工具结果状态。 */
    public enum Status {
        SUCCESS,
        ERROR,
        QUOTA_EXHAUSTED
    }

    /**
     * 工具执行错误类型。
     *
     * <p>设计目的：
     * <ul>
     *   <li>VALIDATION — 参数校验失败（含 Schema 不匹配），可回喂 LLM 自我修正</li>
     *   <li>PERMISSION — 权限不足，可能需要人工审批</li>
     *   <li>EXECUTION — 工具运行时异常</li>
     *   <li>TIMEOUT — 执行超时</li>
     *   <li>GUARDRAIL — O10 新增：工具环护栏熔断（同工具连续失败被拒绝执行）</li>
     * </ul>
     */
    public enum ErrorType {
        VALIDATION,
        PERMISSION,
        EXECUTION,
        TIMEOUT,
        /** O10: 工具环护栏熔断（per-tool 连续失败超限，跳过执行并回喂放弃提示）。 */
        GUARDRAIL
    }

    /** 兼容手工构造（未显式设置 status）时的兜底。 */
    public Status getStatus() {
        if (status != null) {
            return status;
        }
        return error ? Status.ERROR : Status.SUCCESS;
    }

    public static ToolResult success(String toolCallId, String toolName, String content) {
        return ToolResult.builder()
                .toolCallId(toolCallId)
                .toolName(toolName)
                .content(content)
                .error(false)
                .status(Status.SUCCESS)
                .build();
    }

    public static ToolResult error(String toolCallId, String toolName, String errorMsg) {
        return ToolResult.builder()
                .toolCallId(toolCallId)
                .toolName(toolName)
                .content(errorMsg)
                .error(true)
                .status(Status.ERROR)
                .errorType(ErrorType.EXECUTION)
                .build();
    }

    /**
     * P0-1 新增：创建指定错误类型的 ToolResult。
     */
    public static ToolResult error(String toolCallId, String toolName, String errorMsg, ErrorType errorType) {
        return ToolResult.builder()
                .toolCallId(toolCallId)
                .toolName(toolName)
                .content(errorMsg)
                .error(true)
                .status(Status.ERROR)
                .errorType(errorType)
                .build();
    }

    /** 工具配额耗尽（如搜索接口返回 429 QUOTA_USER_DAILY_FREE）。 */
    public static ToolResult quotaExhausted(String toolCallId, String toolName, String content) {
        return ToolResult.builder()
                .toolCallId(toolCallId)
                .toolName(toolName)
                .content(content)
                .error(true)
                .status(Status.QUOTA_EXHAUSTED)
                .errorType(ErrorType.EXECUTION)
                .build();
    }
}
