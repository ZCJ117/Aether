package cn.zcj.aether.domain.agent.service.tool;

import cn.zcj.aether.domain.agent.model.valobj.AiAgentConfigTableVO;
import cn.zcj.aether.domain.agent.service.armory.matter.mcp.client.TooMcpCreateService;
import cn.zcj.aether.domain.agent.service.armory.matter.mcp.client.factory.DefaultMcpClientFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MCP工具适配器 — 将现有MCP客户端实现适配为Tool接口
 *
 * 在 adapt() 时构建 ToolCallback 并缓存，避免每次 call() 时重建 MCP 连接。
 * 适配后的 Tool 注册到 ToolRegistry。
 *
 * <p>韧性策略：成功结果做短 TTL 缓存（避免重复搜索消耗配额）；非配额类错误/异常做一次重试；
 * 配额耗尽直接返回 {@code quota_exhausted}（不重试，避免浪费剩余配额）。</p>
 */
@Slf4j
@Service
public class McpToolAdapter {

    private static final ObjectMapper objectMapper = new ObjectMapper();
    private static final Duration SUCCESS_CACHE_TTL = Duration.ofMinutes(5);
    private static final int SUCCESS_CACHE_MAX_ENTRIES = 200;
    private static final int MAX_ATTEMPTS = 2;
    private static final long RETRY_BACKOFF_MS = 200L;

    @Resource
    private DefaultMcpClientFactory defaultMcpClientFactory;

    public McpToolAdapter() {
    }

    McpToolAdapter(DefaultMcpClientFactory defaultMcpClientFactory) {
        this.defaultMcpClientFactory = defaultMcpClientFactory;
    }

    public Tool adapt(AiAgentConfigTableVO.Module.ChatModel.ToolMcp toolMcp) {
        String name = extractName(toolMcp);
        TooMcpCreateService createService = defaultMcpClientFactory.getTooMcpCreateService(toolMcp);

        // 在 adapt 时构建 ToolCallback 并缓存（复用，不在每次 call 时重建连接）
        ToolCallback[] toolCallbacks;
        try {
            toolCallbacks = createService.buildToolCallback(toolMcp);
        } catch (Exception e) {
            log.error("Failed to build ToolCallback for MCP tool: {}", name, e);
            return createErrorTool(name, e.getMessage());
        }

        if (toolCallbacks == null || toolCallbacks.length == 0) {
            return createErrorTool(name, "No ToolCallback available");
        }

        return adapt(toolCallbacks[0], name);
    }

    /**
     * 直接适配注入给 LLM 的原始 ToolCallback，工具名取自 ToolDefinition，
     * 确保模型返回的 tool_call name 与 ToolRegistry 注册名一致。
     */
    public Tool adapt(ToolCallback callback) {
        return adapt(callback, "mcp_tool");
    }

    private Tool adapt(ToolCallback callback, String fallbackName) {
        String name = resolveCallbackName(callback, fallbackName);

        // O9: adapt 时从 MCP 工具定义提取真实 inputSchema 并缓存（替代硬编码空 schema），
        // 使 ToolExecutor 的 JSON Schema 校验与 SchemaHintBuilder 回喂对 MCP 工具真实生效
        Map<String, Object> cachedInputSchema = extractInputSchema(callback, name);
        String cachedDescription = extractDescription(callback, name);

        Map<String, CacheEntry> successCache = new ConcurrentHashMap<>();

        return new Tool() {
            @Override
            public String name() { return name; }

            @Override
            public String description() { return cachedDescription; }

            @Override
            public Map<String, Object> inputSchema() { return cachedInputSchema; }

            @Override
            public ToolResult call(Map<String, Object> input, ToolContext context) {
                try {
                    String jsonInput = objectMapper.writeValueAsString(input);
                    return callResilient(name, callback, jsonInput, context, successCache);
                } catch (Exception e) {
                    log.error("MCP tool call failed: {}", name, e);
                    return ToolResult.error(context.toolCallId(), name, e.getMessage());
                }
            }

            @Override
            public boolean isConcurrencySafe() {
                // MCP 远程工具默认非并发安全（共享连接）
                return false;
            }
        };
    }

    private String resolveCallbackName(ToolCallback callback, String fallbackName) {
        try {
            var def = callback.getToolDefinition();
            if (def != null && def.name() != null && !def.name().isBlank()) {
                return def.name();
            }
        } catch (Exception ignored) {
            // 定义读取失败时回退配置名
        }
        return fallbackName;
    }

    /**
     * 调用 MCP 工具并在失败时按策略降级：非配额错误/异常重试一次，成功结果写入短 TTL 缓存。
     * 配额耗尽属于不可恢复错误，不重试，直接返回结构化状态供 ReActAgent 回写提示词。
     */
    ToolResult callResilient(String name, ToolCallback callback, String jsonInput,
                             ToolContext context, Map<String, CacheEntry> successCache) {
        // 按用户隔离缓存键，避免不同用户用相同入参命中彼此的结果
        String cacheKey = cacheKey(context, jsonInput);
        CacheEntry cached = successCache == null ? null : successCache.get(cacheKey);
        if (cached != null && !cached.expired()) {
            log.debug("MCP tool cache hit: {}", name);
            return ToolResult.success(context.toolCallId(), name, cached.content());
        }
        ToolResult last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                String result = callback.call(jsonInput);
                // Spring AI 的 MCP ToolCallback 会捕获工具异常并以文本返回（而非抛出），
                // 必须识别错误文本并转为结构化错误/配额耗尽状态，避免被当成成功结果回喂模型。
                ToolResult.Status status = classifyMcpResult(result);
                if (status == ToolResult.Status.SUCCESS) {
                    putCache(successCache, cacheKey, result);
                    return ToolResult.success(context.toolCallId(), name, result);
                }
                if (status == ToolResult.Status.QUOTA_EXHAUSTED) {
                    log.warn("MCP tool quota exhausted: {}, result={}", name, abbreviate(result));
                    return ToolResult.quotaExhausted(context.toolCallId(), name, result);
                }
                last = ToolResult.error(context.toolCallId(), name, result, ToolResult.ErrorType.EXECUTION);
            } catch (Exception e) {
                // 异常路径同样识别配额耗尽（如 429 QUOTA_USER_DAILY_FREE / 含“配额”的异常消息），
                // 不可重试也不可缓存，直接结构化返回 quota_exhausted。
                if (hasQuotaCause(e)) {
                    log.warn("MCP tool quota exhausted (exception): {}, error={}", name, e.getMessage());
                    return ToolResult.quotaExhausted(context.toolCallId(), name, e.getMessage());
                }
                last = ToolResult.error(context.toolCallId(), name, e.getMessage(),
                        ToolResult.ErrorType.EXECUTION);
            }
            if (attempt < MAX_ATTEMPTS) {
                if (Thread.currentThread().isInterrupted()) {
                    log.warn("MCP tool call interrupted, stop retrying: {}", name);
                    break;
                }
                log.warn("MCP tool call failed (attempt {}/{}), retrying: {}", attempt, MAX_ATTEMPTS, name);
                if (!sleepBackoff()) {
                    log.warn("MCP tool retry backoff interrupted, stop retrying: {}", name);
                    break;
                }
            }
        }
        log.warn("MCP tool call returned error after retries: {}, result={}", name,
                abbreviate(last == null ? null : last.getContent()));
        return last != null ? last
                : ToolResult.error(context.toolCallId(), name, "MCP tool call failed");
    }

    private static String cacheKey(ToolContext context, String jsonInput) {
        String user = context != null && context.userId() != null && !context.userId().isBlank()
                ? context.userId() : "anonymous";
        return user + '\u0000' + jsonInput;
    }

    private static void putCache(Map<String, CacheEntry> cache, String key, String content) {
        if (cache == null) {
            return;
        }
        cache.entrySet().removeIf(e -> e.getValue().expired());
        if (cache.size() >= SUCCESS_CACHE_MAX_ENTRIES && !cache.containsKey(key)) {
            evictEarliest(cache);
        }
        cache.put(key, new CacheEntry(content, System.currentTimeMillis() + SUCCESS_CACHE_TTL.toMillis()));
    }

    /** 满额时仅淘汰最早过期的单个条目，避免整表清空导致缓存雪崩。 */
    private static void evictEarliest(Map<String, CacheEntry> cache) {
        String oldestKey = null;
        long oldestExpiresAt = Long.MAX_VALUE;
        for (Map.Entry<String, CacheEntry> e : cache.entrySet()) {
            if (e.getValue().expiresAt() < oldestExpiresAt) {
                oldestExpiresAt = e.getValue().expiresAt();
                oldestKey = e.getKey();
            }
        }
        if (oldestKey != null) {
            cache.remove(oldestKey);
        }
    }

    /** @return false 表示退避等待期间线程被中断（已恢复中断标记），调用方应停止重试 */
    private static boolean sleepBackoff() {
        try {
            Thread.sleep(RETRY_BACKOFF_MS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    record CacheEntry(String content, long expiresAt) {
        boolean expired() {
            return System.currentTimeMillis() > expiresAt;
        }
    }

    /**
     * 识别 Spring AI MCP ToolCallback 以文本形式返回的失败结果。
     *
     * <p>日志实测格式：{@code Error calling tool: [TextContent[..., text=Error executing tool AIsearch:
     * ... http status code is 429, body is {"code": "QUOTA_USER_DAILY_FREE", ...}]]}。
     * 仅当文本以错误前缀开头时才判定失败，避免正常搜索结果被误判。</p>
     */
    static ToolResult.Status classifyMcpResult(String result) {
        if (result == null) {
            return ToolResult.Status.SUCCESS;
        }
        String trimmed = result.stripLeading();
        if (!trimmed.startsWith("Error calling tool:")
                && !trimmed.startsWith("Error executing tool")) {
            return ToolResult.Status.SUCCESS;
        }
        if (isQuotaMessage(result)) {
            return ToolResult.Status.QUOTA_EXHAUSTED;
        }
        return ToolResult.Status.ERROR;
    }

    private static boolean isQuotaMessage(String message) {
        if (message == null) {
            return false;
        }
        String upper = message.toUpperCase(Locale.ROOT);
        return upper.contains("QUOTA") || message.contains("配额");
    }

    private static boolean hasQuotaCause(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (isQuotaMessage(t.getMessage())) {
                return true;
            }
        }
        return false;
    }

    private static String abbreviate(String text) {
        if (text == null) return null;
        return text.length() > 500 ? text.substring(0, 500) + "..." : text;
    }

    private String extractName(AiAgentConfigTableVO.Module.ChatModel.ToolMcp toolMcp) {
        if (toolMcp.getSse() != null) return toolMcp.getSse().getName();
        if (toolMcp.getStdio() != null) return toolMcp.getStdio().getName();
        if (toolMcp.getLocal() != null) return toolMcp.getLocal().getName();
        return "unknown_mcp";
    }

    /**
     * O9: 从 MCP ToolCallback 的 ToolDefinition 提取真实 inputSchema。
     * 来源缺失 / 解析失败时降级为空 schema 并告警（不阻断，保留空 schema 分支可回滚）。
     */
    private Map<String, Object> extractInputSchema(ToolCallback callback, String name) {
        try {
            var def = callback.getToolDefinition();
            if (def == null || def.inputSchema() == null || def.inputSchema().isBlank()) {
                log.warn("MCP 工具 [{}] 的 ToolDefinition 未提供 inputSchema，降级为空 schema"
                        + "（JSON Schema 校验与 Schema 提示对该工具不生效）", name);
                return Map.of("type", "object", "properties", Map.of());
            }
            return objectMapper.readValue(def.inputSchema(),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            log.warn("MCP 工具 [{}] inputSchema 解析失败，降级为空 schema: {}", name, e.getMessage());
            return Map.of("type", "object", "properties", Map.of());
        }
    }

    /** O9: 优先使用 MCP 工具定义的真实 description，缺失时回退占位描述。 */
    private String extractDescription(ToolCallback callback, String name) {
        try {
            var def = callback.getToolDefinition();
            if (def != null && def.description() != null && !def.description().isBlank()) {
                return def.description();
            }
        } catch (Exception ignored) {
            // 定义读取失败时回退占位描述
        }
        return "MCP tool: " + name;
    }

    private Tool createErrorTool(String name, String errorMsg) {
        return new Tool() {
            @Override
            public String name() { return name; }
            @Override
            public String description() { return "Error: " + errorMsg; }
            @Override
            public Map<String, Object> inputSchema() { return Map.of(); }
            @Override
            public ToolResult call(Map<String, Object> input, ToolContext context) {
                return ToolResult.error(context.toolCallId(), name, errorMsg);
            }
        };
    }
}
