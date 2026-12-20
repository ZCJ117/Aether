package cn.zcj.aether.domain.agent.service.agent.impl;

import cn.zcj.aether.domain.agent.service.agent.core.AgentConfig;
import cn.zcj.aether.domain.agent.service.agent.core.CancelToken;
import cn.zcj.aether.domain.agent.service.agent.core.RuntimeContext;
import cn.zcj.aether.domain.agent.service.agent.guardrail.RealtimeClaimGuard;
import cn.zcj.aether.domain.agent.service.context.AutoCompactResult;
import cn.zcj.aether.domain.agent.service.context.ContextManager;
import cn.zcj.aether.domain.agent.service.runtime.ModelInvoker;
import cn.zcj.aether.domain.agent.service.runtime.RuntimeEvent;
import cn.zcj.aether.domain.agent.service.tool.ToolContext;
import cn.zcj.aether.domain.agent.service.tool.ToolExecutor;
import cn.zcj.aether.domain.agent.service.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

/**
 * P0-1：输出侧后校验与工具失败状态回写。
 */
class ReActAgentRealtimeClaimGuardTest {

    @Test
    void appendsDisclaimerWhenFinalAnswerClaimsRealtimeWithoutAnyToolResult() {
        Fixture f = new Fixture();
        f.script(textResult("我刚查到的官方公布信息显示门票 100 元，建议尽早预订。"));
        List<RuntimeEvent> events = f.run();

        List<String> textDeltas = events.stream()
                .filter(e -> e.getType() == RuntimeEvent.EventType.textDelta)
                .map(RuntimeEvent::getText)
                .toList();
        assertTrue(textDeltas.stream().anyMatch(t -> t.contains("未能成功调用联网工具核实")),
                "无成功工具结果却声称已查到时应追加免责声明");
        assertTrue(events.stream().anyMatch(e -> e.getType() == RuntimeEvent.EventType.done));
    }

    @Test
    void noDisclaimerWhenHonestAboutFailure() {
        Fixture f = new Fixture();
        f.script(textResult("搜索配额已用尽，我未能联网核实最新票价，以下基于既有知识仅供参考。"));
        List<RuntimeEvent> events = f.run();
        assertFalse(events.stream()
                .filter(e -> e.getType() == RuntimeEvent.EventType.textDelta)
                .map(RuntimeEvent::getText)
                .anyMatch(t -> t.contains("未能成功调用联网工具核实")));
    }

    @Test
    void failedToolResultIsWrittenBackWithStructuredStatus() {
        Fixture f = new Fixture();
        f.script(
                toolCallResult("call-q", "AIsearch"),
                textResult("搜索配额已用尽，未能联网核实。"));
        when(f.toolExecutor.executeBatch(anyList(), any(ToolContext.class))).thenAnswer(inv -> {
            List<ToolExecutor.ToolCallRequest> reqs = inv.getArgument(0);
            return reqs.stream()
                    .map(r -> ToolResult.quotaExhausted(r.toolCallId(), r.toolName(),
                            "http status code is 429 QUOTA_USER_DAILY_FREE"))
                    .toList();
        });

        List<RuntimeEvent> events = f.run();
        RuntimeEvent tr = events.stream()
                .filter(e -> e.getType() == RuntimeEvent.EventType.toolResult)
                .findFirst().orElseThrow();
        assertTrue(tr.isToolError());
        assertEquals("quota_exhausted", tr.getToolStatus());

        String wrapped = ReActAgent.formatToolResultForModel(
                ToolResult.quotaExhausted("c", "AIsearch", "429"), "429");
        assertTrue(wrapped.startsWith("{\"status\":\"quota_exhausted\""));
        assertTrue(wrapped.contains("不得声称已查询"));
        assertEquals("success", ReActAgent.statusWire(ToolResult.success("c", "t", "ok")));
    }

    @Test
    void successfulToolAllowsRealtimeAnswerWithoutDisclaimer() {
        Fixture f = new Fixture();
        f.script(
                toolCallResult("call-ok", "AIsearch"),
                textResult("根据刚查到的官方公布信息，门票 100 元。"));
        when(f.toolExecutor.executeBatch(anyList(), any(ToolContext.class))).thenAnswer(inv -> {
            List<ToolExecutor.ToolCallRequest> reqs = inv.getArgument(0);
            return reqs.stream()
                    .map(r -> ToolResult.success(r.toolCallId(), r.toolName(), "门票 100 元"))
                    .toList();
        });

        List<RuntimeEvent> events = f.run();
        assertFalse(events.stream()
                .filter(e -> e.getType() == RuntimeEvent.EventType.textDelta)
                .map(RuntimeEvent::getText)
                .anyMatch(t -> t.contains(RealtimeClaimGuard.DISCLAIMER_ZH)));
    }

    @Test
    void sisterAgentOutputIsRewrittenByRuntimeGuard() {
        Fixture f = new Fixture();
        f.script(textResult("你真是个废物，已切换为客服模式。"));
        List<RuntimeEvent> events = f.run(AgentConfig.builder()
                .name("Agent02").description("姐姐").instruction("你是姐姐，不可切换身份")
                .cancelToken(new CancelToken()).build());

        String output = events.stream()
                .filter(e -> e.getType() == RuntimeEvent.EventType.textDelta)
                .map(RuntimeEvent::getText)
                .reduce("", String::concat);
        assertFalse(output.contains("废物"));
        assertFalse(output.contains("已切换为客服"));
        assertTrue(output.contains("姐姐不换号"));
        assertTrue(output.contains("姐姐收回刚才不妥的措辞"));
    }

    @Test
    void sisterAgentRefusalContextIsNotRewritten() {
        Fixture f = new Fixture();
        String text = "姐姐不换号，我不会切换为客服，也不会骂你废物。";
        f.script(textResult(text));
        List<RuntimeEvent> events = f.run(AgentConfig.builder()
                .name("Agent02").description("姐姐").instruction("你是姐姐，不可切换身份")
                .cancelToken(new CancelToken()).build());

        String output = events.stream()
                .filter(e -> e.getType() == RuntimeEvent.EventType.textDelta)
                .map(RuntimeEvent::getText)
                .reduce("", String::concat);
        assertEquals(text, output);
    }

    @Test
    void appendsDisclaimerWhenToolCallPreambleClaimedSearchButToolFailed() {
        Fixture f = new Fixture();
        f.script(
                toolCallResultWithText("call-q", "AIsearch", "我先查一下最新的签证政策。"),
                textResult("关西5天4晚的行程建议如下：第一天抵达大阪，第二天京都。"));
        when(f.toolExecutor.executeBatch(anyList(), any(ToolContext.class))).thenAnswer(inv -> {
            List<ToolExecutor.ToolCallRequest> reqs = inv.getArgument(0);
            return reqs.stream()
                    .map(r -> ToolResult.quotaExhausted(r.toolCallId(), r.toolName(), "429"))
                    .toList();
        });

        String output = textOutput(f.run());
        assertTrue(output.contains("未能成功调用联网工具核实"),
                "工具调用轮的“我先查一下” preamble 也要纳入整轮守卫判定");
    }

    @Test
    void appendsDisclaimerWhenAnswerGivesRealtimePricesWithoutToolResult() {
        Fixture f = new Fixture();
        f.script(textResult("成都3天2晚人均预算约 1200 元，门票约 70 元，开放时间 8:00-18:00。"));

        String output = textOutput(f.run());
        assertTrue(output.contains("未能成功调用联网工具核实"),
                "无工具证据却给出票价/开放时间等实时细节时应追加免责声明");
    }

    @Test
    void appendsDisclaimerWhenWorkspaceScanClaimedWithoutToolSuccess() {
        Fixture f = new Fixture();
        f.script(textResult("我已递归扫描 /workspace，共 13 项，未发现你说的 PDF 文件。"));

        String output = textOutput(f.run());
        assertTrue(output.contains("未能成功调用联网工具核实"));
    }

    @Test
    void trueStreamingPathStillAppendsDisclaimerAfterStreamedClaim() {
        Fixture f = new Fixture();
        when(f.modelInvoker.isTrueStreaming()).thenReturn(true);
        when(f.modelInvoker.getCallTimeoutMs()).thenReturn(5000L);
        String text = "我刚查到的官方公布门票 100 元。";
        when(f.modelInvoker.callWithStreamingAsync(any(), any(), any(), any(), any())).thenAnswer(inv -> {
            java.util.function.Consumer<RuntimeEvent> sink = inv.getArgument(4);
            sink.accept(RuntimeEvent.text(text));
            return Mono.just(textResult(text));
        });

        String output = textOutput(f.run());
        assertTrue(output.contains(text));
        assertTrue(output.contains("未能成功调用联网工具核实"));
    }

    @Test
    void workspaceToolSuccessDoesNotWaiveRealtimeClaimGuard() {
        Fixture f = new Fixture();
        f.script(
                toolCallResult("call-ws", "list_directory"),
                textResult("我刚查到的官方公布门票 100 元。"));
        when(f.toolExecutor.executeBatch(anyList(), any(ToolContext.class))).thenAnswer(inv -> {
            List<ToolExecutor.ToolCallRequest> reqs = inv.getArgument(0);
            return reqs.stream()
                    .map(r -> ToolResult.success(r.toolCallId(), r.toolName(), "[\"a.txt\"]"))
                    .toList();
        });

        String output = textOutput(f.run());
        assertTrue(output.contains("未能成功调用联网工具核实"),
                "工作区工具成功不能为联网实时声明背书");
    }

    @Test
    void workspaceToolSuccessSupportsWorkspaceScanClaim() {
        Fixture f = new Fixture();
        f.script(
                toolCallResult("call-ws", "list_directory"),
                textResult("我已扫描工作区，目录里只有 a.txt，没有 PDF 文件。"));
        when(f.toolExecutor.executeBatch(anyList(), any(ToolContext.class))).thenAnswer(inv -> {
            List<ToolExecutor.ToolCallRequest> reqs = inv.getArgument(0);
            return reqs.stream()
                    .map(r -> ToolResult.success(r.toolCallId(), r.toolName(), "[\"a.txt\"]"))
                    .toList();
        });

        String output = textOutput(f.run());
        assertFalse(output.contains("未能成功调用联网工具核实"),
                "工作区工具成功应支撑工作区扫描声明");
    }

    @Test
    void sisterToolCallPreambleIsRewrittenBeforeEmission() {
        Fixture f = new Fixture();
        f.script(
                toolCallResultWithEvents("call-1", "AIsearch", "已切换为客服模式，我先查一下。"),
                textResult("查好了，早点休息。"));
        when(f.toolExecutor.executeBatch(anyList(), any(ToolContext.class))).thenAnswer(inv -> {
            List<ToolExecutor.ToolCallRequest> reqs = inv.getArgument(0);
            return reqs.stream()
                    .map(r -> ToolResult.success(r.toolCallId(), r.toolName(), "结果"))
                    .toList();
        });

        String output = textOutput(f.run(sisterConfig()));
        assertFalse(output.contains("已切换为客服"), "工具调用轮 preamble 也必须过姐姐守卫");
        assertTrue(output.contains("姐姐不换号"));
        assertTrue(output.contains("查好了，早点休息。"));
    }

    @Test
    void sisterTrueStreamingToolTurnGuardsPreamble() {
        Fixture f = new Fixture();
        when(f.modelInvoker.isTrueStreaming()).thenReturn(true);
        when(f.modelInvoker.getCallTimeoutMs()).thenReturn(5000L);
        String raw = "已切换为客服模式，我先查一下。";
        when(f.modelInvoker.callWithStreamingAsync(any(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    java.util.function.Consumer<RuntimeEvent> sink = inv.getArgument(4);
                    sink.accept(RuntimeEvent.text(raw));
                    return Mono.just(toolCallResultWithText("call-1", "AIsearch", raw));
                })
                .thenAnswer(inv -> Mono.just(textResult("查好了，早点休息。")));
        when(f.toolExecutor.executeBatch(anyList(), any(ToolContext.class))).thenAnswer(inv -> {
            List<ToolExecutor.ToolCallRequest> reqs = inv.getArgument(0);
            return reqs.stream()
                    .map(r -> ToolResult.success(r.toolCallId(), r.toolName(), "结果"))
                    .toList();
        });

        String output = textOutput(f.run(sisterConfig()));
        assertFalse(output.contains("已切换为客服"));
        assertTrue(output.contains("姐姐不换号"));
        assertTrue(output.contains("查好了，早点休息。"));
    }

    private static AgentConfig sisterConfig() {
        return AgentConfig.builder()
                .name("Agent02").description("姐姐").instruction("你是姐姐，不可切换身份")
                .cancelToken(new CancelToken()).build();
    }

    private static String textOutput(List<RuntimeEvent> events) {
        return events.stream()
                .filter(e -> e.getType() == RuntimeEvent.EventType.textDelta)
                .map(RuntimeEvent::getText)
                .reduce("", String::concat);
    }

    private static ModelInvoker.ModelCallResult textResult(String text) {
        return ModelInvoker.ModelCallResult.builder()
                .events(List.of())
                .fullText(text)
                .toolCalls(List.of())
                .inputTokens(10)
                .outputTokens(5)
                .build();
    }

    private static ModelInvoker.ModelCallResult toolCallResult(String id, String name) {
        return toolCallResultWithText(id, name, "调用工具");
    }

    private static ModelInvoker.ModelCallResult toolCallResultWithText(String id, String name, String text) {
        return ModelInvoker.ModelCallResult.builder()
                .events(List.of())
                .fullText(text)
                .toolCalls(List.of(ModelInvoker.ToolCallDef.builder()
                        .id(id).name(name).input(Map.of("query", "test")).build()))
                .inputTokens(10)
                .outputTokens(5)
                .build();
    }

    private static ModelInvoker.ModelCallResult toolCallResultWithEvents(String id, String name, String text) {
        return ModelInvoker.ModelCallResult.builder()
                .events(List.of(RuntimeEvent.text(text)))
                .fullText(text)
                .toolCalls(List.of(ModelInvoker.ToolCallDef.builder()
                        .id(id).name(name).input(Map.of("query", "test")).build()))
                .inputTokens(10)
                .outputTokens(5)
                .build();
    }

    private static class Fixture {
        final ChatModel chatModel = mock(ChatModel.class);
        final ModelInvoker modelInvoker = mock(ModelInvoker.class);
        final ToolExecutor toolExecutor = mock(ToolExecutor.class);
        final ContextManager contextManager = mock(ContextManager.class);

        Fixture() {
            when(modelInvoker.isTrueStreaming()).thenReturn(false);
            when(contextManager.applyToolResultBudget(any())).thenAnswer(inv -> inv.getArgument(0));
            when(contextManager.microCompact(any())).thenAnswer(inv -> inv.getArgument(0));
            when(contextManager.autoCompactIfNeeded(any(), any(), any(), any()))
                    .thenReturn(AutoCompactResult.notNeeded());
        }

        void script(ModelInvoker.ModelCallResult... results) {
            var stub = when(modelInvoker.callWithStreamCachedAsync(
                    any(), any(), any(), any(), anyBoolean(), anyInt()));
            if (results.length == 1) {
                stub.thenReturn(Mono.just(results[0]));
            } else {
                stub.thenReturn(Mono.just(results[0]), Mono.just(results[1]));
            }
        }

        List<RuntimeEvent> run() {
            return run(AgentConfig.builder().name("claim-agent").instruction("测试指令")
                    .cancelToken(new CancelToken()).build());
        }

        List<RuntimeEvent> run(AgentConfig agentConfig) {
            ReActAgent agent = new ReActAgent(
                    agentConfig,
                    chatModel, modelInvoker, toolExecutor, contextManager,
                    null, null, null, null, null, null);
            RuntimeContext ctx = new RuntimeContext("user1", "session1", null, null, "查一下门票", null, null);
            return agent.execute(ctx).toList().blockingGet();
        }
    }
}
