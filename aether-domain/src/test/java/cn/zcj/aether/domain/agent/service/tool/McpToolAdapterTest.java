package cn.zcj.aether.domain.agent.service.tool;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class McpToolAdapterTest {

    @Test
    void classifiesQuotaExhaustedErrorText() {
        String raw = "Error calling tool: [TextContent[..., text=Error executing tool AIsearch: "
                + "http status code is 429, body is {\"code\": \"QUOTA_USER_DAILY_FREE\"}]]";
        assertEquals(ToolResult.Status.QUOTA_EXHAUSTED, McpToolAdapter.classifyMcpResult(raw));
    }

    @Test
    void classifiesGenericErrorText() {
        String raw = "Error calling tool: [TextContent[..., text=Error executing tool AIsearch: timeout]]";
        assertEquals(ToolResult.Status.ERROR, McpToolAdapter.classifyMcpResult(raw));
    }

    @Test
    void normalResultStaysSuccess() {
        assertEquals(ToolResult.Status.SUCCESS,
                McpToolAdapter.classifyMcpResult("{\"results\":[{\"title\":\"西湖\"}]}"));
        assertEquals(ToolResult.Status.SUCCESS, McpToolAdapter.classifyMcpResult(null));
    }

    @Test
    void quotaExhaustedFactorySetsErrorAndStatus() {
        ToolResult result = ToolResult.quotaExhausted("c1", "AIsearch", "quota exceeded");
        assertTrue(result.isError());
        assertEquals(ToolResult.Status.QUOTA_EXHAUSTED, result.getStatus());
        assertEquals(ToolResult.ErrorType.EXECUTION, result.getErrorType());
    }

    @Test
    void retriesTransientErrorThenSucceeds() {
        ToolCallback callback = mock(ToolCallback.class);
        String error = "Error calling tool: [TextContent[text=Error executing tool AIsearch: timeout]]";
        when(callback.call(anyString())).thenReturn(error, "{\"results\":[{\"title\":\"西湖\"}]}");
        McpToolAdapter adapter = new McpToolAdapter();
        ToolContext ctx = new ToolContext("u1", "s1", "call-1");

        ToolResult result = adapter.callResilient("AIsearch", callback, "{\"query\":\"西湖\"}",
                ctx, new ConcurrentHashMap<>());

        assertFalse(result.isError());
        assertEquals(ToolResult.Status.SUCCESS, result.getStatus());
        assertTrue(result.getContent().contains("西湖"));
        verify(callback, times(2)).call("{\"query\":\"西湖\"}");
    }

    @Test
    void quotaExhaustedIsNotRetriedAndNotCached() {
        ToolCallback callback = mock(ToolCallback.class);
        String quota = "Error calling tool: [TextContent[text=Error executing tool AIsearch: "
                + "http status code is 429, body is {\"code\": \"QUOTA_USER_DAILY_FREE\"}]]";
        when(callback.call(anyString())).thenReturn(quota);
        McpToolAdapter adapter = new McpToolAdapter();
        ConcurrentHashMap<String, McpToolAdapter.CacheEntry> cache = new ConcurrentHashMap<>();

        ToolResult result = adapter.callResilient("AIsearch", callback, "{}",
                new ToolContext("u1", "s1", "call-2"), cache);

        assertEquals(ToolResult.Status.QUOTA_EXHAUSTED, result.getStatus());
        assertTrue(result.isError());
        assertTrue(cache.isEmpty());
        verify(callback, times(1)).call("{}");
    }

    @Test
    void successfulResultIsServedFromCacheForSameInput() {
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.call(anyString())).thenReturn("{\"results\":[{\"title\":\"西湖\"}]}");
        McpToolAdapter adapter = new McpToolAdapter();
        Map<String, McpToolAdapter.CacheEntry> cache = new ConcurrentHashMap<>();
        ToolContext ctx = new ToolContext("u1", "s1", "call-3");

        ToolResult first = adapter.callResilient("AIsearch", callback, "{\"query\":\"西湖\"}", ctx, cache);
        ToolResult second = adapter.callResilient("AIsearch", callback, "{\"query\":\"西湖\"}", ctx, cache);
        adapter.callResilient("AIsearch", callback, "{\"query\":\"灵隐寺\"}", ctx, cache);

        assertFalse(first.isError());
        assertFalse(second.isError());
        assertEquals(first.getContent(), second.getContent());
        verify(callback, times(1)).call("{\"query\":\"西湖\"}");
        verify(callback, times(1)).call("{\"query\":\"灵隐寺\"}");
    }

    @Test
    void quotaExhaustedExceptionIsClassifiedAndNotRetried() {
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.call(anyString())).thenThrow(new RuntimeException(
                "http status code is 429, body is {\"code\": \"QUOTA_USER_DAILY_FREE\"}"));
        McpToolAdapter adapter = new McpToolAdapter();
        ConcurrentHashMap<String, McpToolAdapter.CacheEntry> cache = new ConcurrentHashMap<>();

        ToolResult result = adapter.callResilient("AIsearch", callback, "{}",
                new ToolContext("u1", "s1", "call-q"), cache);

        assertEquals(ToolResult.Status.QUOTA_EXHAUSTED, result.getStatus());
        assertTrue(result.isError());
        assertTrue(cache.isEmpty());
        verify(callback, times(1)).call("{}");
    }

    @Test
    void successCacheIsIsolatedPerUser() {
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.call(anyString())).thenReturn("{\"results\":[{\"title\":\"西湖\"}]}");
        McpToolAdapter adapter = new McpToolAdapter();
        Map<String, McpToolAdapter.CacheEntry> cache = new ConcurrentHashMap<>();
        ToolContext user1 = new ToolContext("u1", "s1", "call-a");
        ToolContext user2 = new ToolContext("u2", "s1", "call-b");

        adapter.callResilient("AIsearch", callback, "{\"query\":\"西湖\"}", user1, cache);
        adapter.callResilient("AIsearch", callback, "{\"query\":\"西湖\"}", user2, cache);
        adapter.callResilient("AIsearch", callback, "{\"query\":\"西湖\"}", user1, cache);

        verify(callback, times(2)).call("{\"query\":\"西湖\"}");
    }

    @Test
    void fullCacheEvictsSingleEntryInsteadOfClearingAll() {
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.call(anyString())).thenAnswer(inv -> "result:" + inv.getArgument(0));
        McpToolAdapter adapter = new McpToolAdapter();
        ConcurrentHashMap<String, McpToolAdapter.CacheEntry> cache = new ConcurrentHashMap<>();
        ToolContext ctx = new ToolContext("u1", "s1", "call-c");

        for (int i = 0; i < 200; i++) {
            adapter.callResilient("AIsearch", callback, "{\"q\":" + i + "}", ctx, cache);
        }
        adapter.callResilient("AIsearch", callback, "{\"q\":200}", ctx, cache);

        assertEquals(200, cache.size(), "满额只淘汰最早一项，不应整表清空");
    }

    @Test
    void interruptedThreadStopsRetrying() {
        ToolCallback callback = mock(ToolCallback.class);
        String error = "Error calling tool: [TextContent[text=Error executing tool AIsearch: timeout]]";
        when(callback.call(anyString())).thenReturn(error);
        McpToolAdapter adapter = new McpToolAdapter();
        ToolContext ctx = new ToolContext("u1", "s1", "call-i");

        Thread.currentThread().interrupt();
        try {
            ToolResult result = adapter.callResilient("AIsearch", callback, "{}",
                    ctx, new ConcurrentHashMap<>());
            assertTrue(result.isError());
        } finally {
            Thread.interrupted();
        }

        verify(callback, times(1)).call("{}");
    }
}
