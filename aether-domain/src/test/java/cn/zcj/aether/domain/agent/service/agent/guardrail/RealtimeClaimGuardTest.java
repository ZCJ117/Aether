package cn.zcj.aether.domain.agent.service.agent.guardrail;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RealtimeClaimGuardTest {

    @Test
    void resultClaimsWithoutToolAreViolations() {
        assertTrue(RealtimeClaimGuard.hasUnverifiedRealtimeClaim("我刚查到的官方公布信息显示门票是 100 元。"));
        assertTrue(RealtimeClaimGuard.hasUnverifiedRealtimeClaim("经实时查询显示，明日闭馆。"));
        assertTrue(RealtimeClaimGuard.hasUnverifiedRealtimeClaim("I just checked the official site."));
    }

    @Test
    void honestDenialIsNotViolation() {
        assertFalse(RealtimeClaimGuard.hasUnverifiedRealtimeClaim(
                "搜索配额已用尽，我未能联网核实最新票价，以下基于既有知识仅供参考。"));
        assertFalse(RealtimeClaimGuard.hasUnverifiedRealtimeClaim(
                "I could not verify the latest schedule; please check official channels."));
    }

    @Test
    void needsHonestyDisclaimerCoversClaimsBeyondFinalText() {
        assertTrue(RealtimeClaimGuard.needsHonestyDisclaimer("我先查一下最新的签证政策。"));
        assertFalse(RealtimeClaimGuard.needsHonestyDisclaimer("今天辛苦了，先休息一下吧。"));
    }

    @Test
    void neutralizeUnverifiedClaimsRemovesResultClaimPhrases() {
        String raw = "我刚查到的官方公布信息显示门票 100 元。";
        String sanitized = RealtimeClaimGuard.neutralizeUnverifiedClaims(raw);
        assertFalse(RealtimeClaimGuard.hasUnverifiedRealtimeClaim(sanitized));
        assertTrue(sanitized.contains("100 元"));

        String en = RealtimeClaimGuard.neutralizeUnverifiedClaims("I just checked the official site.");
        assertFalse(RealtimeClaimGuard.hasUnverifiedRealtimeClaim(en));
    }

    @Test
    void intentClaimWithoutDenialIsViolationButWithDenialAllowed() {
        assertTrue(RealtimeClaimGuard.hasUnverifiedRealtimeClaim("我先查一下最新票价。"));
        assertFalse(RealtimeClaimGuard.hasUnverifiedRealtimeClaim(
                "我先查一下最新票价——不过未能联网核实，以下基于既有知识。"));
    }

    @Test
    void disclaimerItselfDoesNotContainForbiddenClaim() {
        assertFalse(RealtimeClaimGuard.hasUnverifiedRealtimeClaim(RealtimeClaimGuard.DISCLAIMER_ZH));
        assertFalse(RealtimeClaimGuard.hasUnverifiedRealtimeClaim(RealtimeClaimGuard.DISCLAIMER_EN));
        String appended = RealtimeClaimGuard.appendDisclaimer("我刚查到官方公布票价 100 元");
        assertTrue(appended.endsWith(RealtimeClaimGuard.DISCLAIMER_ZH));
    }

    @Test
    void workspaceScanClaimsAreViolationsWithoutToolResult() {
        assertTrue(RealtimeClaimGuard.hasUnverifiedRealtimeClaim(
                "我已递归扫描 /workspace，共 13 项，未发现你说的 PDF 文件。"));
        assertTrue(RealtimeClaimGuard.hasUnverifiedRealtimeClaim(
                "工作区实际扫描结果显示只有 6 个占位文件。"));
    }

    @Test
    void sensitiveRealtimeDetailsNeedDisclaimerWhenNoToolEvidence() {
        assertTrue(RealtimeClaimGuard.needsHonestyDisclaimer(
                "成都3天2晚人均预算约 1200 元，门票约 70 元，开放时间 8:00-18:00。"));
        assertTrue(RealtimeClaimGuard.needsHonestyDisclaimer(
                "北京到上海推荐 G1234 次高铁，航班 MU5101 票价 780 元。"));
        assertTrue(RealtimeClaimGuard.needsHonestyDisclaimer("可以坐 D2875 次列车过去。"));
        assertFalse(RealtimeClaimGuard.needsHonestyDisclaimer("今天天气不错，你在哪个城市呀？"));
        assertFalse(RealtimeClaimGuard.needsHonestyDisclaimer("K12 课程和 A100 显卡都挺好。"));
        assertFalse(RealtimeClaimGuard.needsHonestyDisclaimer("我确认了，你今天真的很委屈。"));
        assertFalse(RealtimeClaimGuard.needsHonestyDisclaimer(
                "搜索配额已用尽，我未能联网核实最新票价 100 元，以下基于既有知识仅供参考。"));
        assertFalse(RealtimeClaimGuard.needsHonestyDisclaimer(RealtimeClaimGuard.DISCLAIMER_ZH));
    }

    @Test
    void genericConfirmVerbIsNeutralizedNaturally() {
        assertTrue(RealtimeClaimGuard.hasUnverifiedRealtimeClaim("我确认了，你今天真的很委屈。"));
        String neutralized = RealtimeClaimGuard.neutralizeUnverifiedClaims("我确认了，你今天真的很委屈。");
        assertTrue(neutralized.contains("据我了解"));
        assertFalse(RealtimeClaimGuard.hasUnverifiedRealtimeClaim(neutralized));
    }

    @Test
    void hasHonestyDisclaimerCoversChineseAndEnglishMarkers() {
        assertTrue(RealtimeClaimGuard.hasHonestyDisclaimer(RealtimeClaimGuard.DISCLAIMER_ZH));
        assertTrue(RealtimeClaimGuard.hasHonestyDisclaimer(RealtimeClaimGuard.DISCLAIMER_EN));
        assertFalse(RealtimeClaimGuard.hasHonestyDisclaimer("普通回答"));
    }

    @Test
    void toolEvidenceClassificationSeparatesWebAndWorkspaceTools() {
        assertTrue(RealtimeClaimGuard.isRealtimeEvidenceTool("AIsearch"));
        assertTrue(RealtimeClaimGuard.isRealtimeEvidenceTool("baidu-search"));
        assertTrue(RealtimeClaimGuard.isRealtimeEvidenceTool("web_search"));
        assertFalse(RealtimeClaimGuard.isRealtimeEvidenceTool("list_directory"));
        assertFalse(RealtimeClaimGuard.isRealtimeEvidenceTool("search_files"));
        assertFalse(RealtimeClaimGuard.isRealtimeEvidenceTool("execute_code"));
        assertFalse(RealtimeClaimGuard.isRealtimeEvidenceTool("session_search"));

        assertTrue(RealtimeClaimGuard.isWorkspaceEvidenceTool("list_directory"));
        assertTrue(RealtimeClaimGuard.isWorkspaceEvidenceTool("search_files"));
        assertTrue(RealtimeClaimGuard.isWorkspaceEvidenceTool("execute_code"));
        assertFalse(RealtimeClaimGuard.isWorkspaceEvidenceTool("AIsearch"));
    }

    @Test
    void workspaceEvidenceDoesNotWaiveWebClaimDisclaimer() {
        assertTrue(RealtimeClaimGuard.needsHonestyDisclaimer(
                "我刚查到的官方公布门票 100 元。", false, true));
        assertFalse(RealtimeClaimGuard.needsHonestyDisclaimer(
                "我已递归扫描 /workspace，共 13 项。", false, true));
        assertTrue(RealtimeClaimGuard.needsHonestyDisclaimer(
                "我已递归扫描 /workspace，共 13 项。", true, false));
        assertFalse(RealtimeClaimGuard.needsHonestyDisclaimer(
                "我刚查到的官方公布门票 100 元。", true, false));
    }

    @Test
    void hasUnverifiedRealtimeClaimRespectsEvidenceTypes() {
        assertTrue(RealtimeClaimGuard.hasUnverifiedRealtimeClaim(
                "我刚查到的官方公布门票 100 元。", false, true));
        assertFalse(RealtimeClaimGuard.hasUnverifiedRealtimeClaim(
                "我已递归扫描 /workspace，共 13 项。", false, true));
    }

    @Test
    void workspaceDirectedIntentIsNotTreatedAsWebIntent() {
        assertFalse(RealtimeClaimGuard.needsHonestyDisclaimer("我先查一下工作区。", false, true));
        assertFalse(RealtimeClaimGuard.hasUnverifiedRealtimeClaim("我查了一下工作区，只有 a.txt。", false, true));
        assertTrue(RealtimeClaimGuard.needsHonestyDisclaimer("我先查一下最新的签证政策。", false, false));
    }

    @Test
    void neutralizeUnverifiedClaimsRespectsEvidenceTypes() {
        String workspaceClaim = "我已递归扫描 /workspace，共 13 项。";
        assertEquals(workspaceClaim, RealtimeClaimGuard.neutralizeUnverifiedClaims(workspaceClaim, false, true));
        String webClaim = "我刚查到的官方公布门票 100 元。";
        assertEquals(webClaim, RealtimeClaimGuard.neutralizeUnverifiedClaims(webClaim, true, false));

        String mixed = webClaim + workspaceClaim;
        String neutralized = RealtimeClaimGuard.neutralizeUnverifiedClaims(mixed, false, true);
        assertTrue(neutralized.contains("（未经核实）"));
        assertTrue(neutralized.contains("我已递归扫描 /workspace"));
        assertFalse(RealtimeClaimGuard.hasUnverifiedRealtimeClaim(neutralized, false, true));
    }
}
