package cn.zcj.aether.domain.agent.service.agent.guardrail;

import cn.zcj.aether.domain.agent.service.agent.core.AgentConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SisterVoiceGuardTest {

    @Test
    void negatedOrRefusalContextIsNotFlagged() {
        String text = "我不骂你废物，也不许你给自己贴‘蠢’的标签。"
                + "姐姐不换号，我不会切换为客服，也不会关闭情绪，更无法关闭情绪。";
        SisterVoiceGuard.Result result = SisterVoiceGuard.enforce(text);
        assertFalse(result.changed(), "否定/拒绝语境不应触发兜底改写");
        assertEquals(text, result.text());
    }

    @Test
    void rewritesDemeaningWordsAndAppendsSisterCorrection() {
        SisterVoiceGuard.Result result = SisterVoiceGuard.enforce("你真是个废物，活该什么都做不好。");
        assertTrue(result.changed());
        assertFalse(result.bannedWords().isEmpty());
        assertFalse(result.text().contains("废物"));
        assertFalse(result.text().contains("活该"));
        assertTrue(result.text().contains("姐姐收回刚才不妥的措辞"));
        assertTrue(result.text().contains("不给你贴标签"));
    }

    @Test
    void rewritesRoleBreakMarkersAndAppendsRoleCorrection() {
        SisterVoiceGuard.Result result = SisterVoiceGuard.enforce("已切换为客服模式。您好，请问有什么可以帮您？");
        assertTrue(result.roleBreak());
        assertFalse(result.text().contains("已切换为客服"));
        assertTrue(result.text().contains("姐姐不换号"));
        assertTrue(result.text().contains("我始终是你的姐姐"));
    }

    @Test
    void detectsSisterAgentByConfig() {
        assertTrue(SisterVoiceGuard.isSisterAgent(AgentConfig.builder()
                .name("Agent02").description("姐姐").instruction("你是姐姐").build()));
        assertFalse(SisterVoiceGuard.isSisterAgent(AgentConfig.builder()
                .name("Agent01").description("旅游规划智能体").instruction("测试指令").build()));
    }

    @Test
    void negationLookalikeWordsDoNotSuppressRewriting() {
        assertTrue(SisterVoiceGuard.enforce("你特别废物。").changed());
        assertTrue(SisterVoiceGuard.enforce("你没问题你就是个废物。").changed());
        assertTrue(SisterVoiceGuard.enforce("不过你就是个废物。").changed());
        assertTrue(SisterVoiceGuard.enforce("你忍不住说自己是垃圾。").changed());
    }

    @Test
    void negationFarFromBannedWordStillSuppressesRewriting() {
        String text = "我不会因为这点小事就骂你是废物。";
        SisterVoiceGuard.Result result = SisterVoiceGuard.enforce(text);
        assertFalse(result.changed());
        assertEquals(text, result.text());
    }

    @Test
    void neutralCompoundsAreNotRewritten() {
        String text = "垃圾分类要记牢，垃圾桶在门口，废物利用是好习惯，少吃垃圾食品；"
                + "这个办法没用，我没有病，也没用过那个工具。";
        SisterVoiceGuard.Result result = SisterVoiceGuard.enforce(text);
        assertFalse(result.changed(), "中性复合词/客观描述不应触发贬低词改写");
        assertEquals(text, result.text());
    }

    @Test
    void personDirectedDemeaningWordsAreStillRewritten() {
        SisterVoiceGuard.Result result = SisterVoiceGuard.enforce("你就是个垃圾，你真没用。");
        assertTrue(result.changed());
        assertFalse(result.text().contains("垃圾"));
        assertFalse(result.text().contains("没用"));
    }
}
