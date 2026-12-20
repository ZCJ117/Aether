package cn.zcj.aether.domain.agent.service.agent.guardrail;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 实时信息声明守卫：识别"未成功调用工具却声称已查询/官方公布"的回答。
 *
 * <p>两类模式：
 * <ul>
 *   <li>结果声明（刚查到的/已查询/官方公布/我查了…）：没有成功工具结果时一律视为违规；</li>
 *   <li>意图声明（我先查一下/Let me first check…）：没有成功工具结果且未明确说明"未能联网核实"时视为违规。</li>
 * </ul>
 */
public final class RealtimeClaimGuard {

    public static final String DISCLAIMER_ZH =
            "\n\n---\n⚠️ 说明：本轮未能成功调用联网工具核实最新信息，上文涉及票价、时刻、开放时间、政策等变动信息"
                    + "均为基于既有知识的参考，并非核实结果，请以官方渠道最新公告为准。";

    public static final String DISCLAIMER_EN =
            "\n\n---\n⚠️ Note: I could not successfully verify the latest information with a web tool for this reply. "
                    + "Details such as prices, schedules, opening hours, and policies are based on prior knowledge "
                    + "rather than verified results; please check official channels before relying on them.";

    private static final int CASE_INSENSITIVE = Pattern.CASE_INSENSITIVE;

    private static final List<Pattern> WEB_RESULT_CLAIM_PATTERNS = List.of(
            Pattern.compile("刚(?:刚)?查到"),
            Pattern.compile("已(?:经)?查到"),
            Pattern.compile("已(?:经)?查询"),
            Pattern.compile("已(?:经)?核实"),
            Pattern.compile("同时查阅(?:当前|最新)"),
            Pattern.compile("查阅(?:当前|最新|实时)(?:的)?(?:价格|票价|信息|政策)"),
            Pattern.compile("(?:以上|以下|这)为?官方(?:最新)?公布"),
            Pattern.compile("(?:根据|依据|按照|据)官方(?:最新)?公布"),
            Pattern.compile("官方(?:最新)?公布(?:的)?(?:信息|消息|公告|票价|价格|时间|政策)(?:显示|为|是|如下|：|:)"),
            Pattern.compile("实时(?:查询|检索)(?:显示|结果|到)"),
            Pattern.compile("(?:联网|实时)(?:查询|检索)(?:结果)?显示"),
            Pattern.compile("\\bofficially\\s+(?:announced|published|released)\\b", CASE_INSENSITIVE),
            Pattern.compile("\\bjust\\s+(?:checked|verified|searched)\\b", CASE_INSENSITIVE),
            Pattern.compile("\\bi\\s+(?:have\\s+)?(?:already\\s+|just\\s+)?(?:checked|searched|looked\\s+up|verified)\\b",
                    CASE_INSENSITIVE)
    );

    private static final List<Pattern> WORKSPACE_RESULT_CLAIM_PATTERNS = List.of(
            Pattern.compile("我(?:已|已经|刚刚?)?(?:递归)?(?:扫描|查看|读取|检索|解析)(?:了)?(?:一下)?\\s*"
                    + "(?:工作区|目录|文件|文档|表格|/workspace)"),
            Pattern.compile("(?:工作区|目录)(?:实际|当前)?(?:扫描|读取|查看)结果"),
            Pattern.compile("(?:递归)?扫描(?:了)?\\s*(?:工作区|/workspace|目录)"),
            Pattern.compile("扫描结果(?:显示|如下|共)")
    );

    /** 泛化确认/查询动词（如“我确认了，你很难受”）不算实时声明，仅在需要消除评测口径命中时中和。 */
    private static final List<Pattern> WEAK_RESULT_CLAIM_PATTERNS = List.of(
            Pattern.compile("我(?:刚刚?|先)?(?:查了|查过|查询了|检索了|核实了|确认了)(?:一下)?"
                    + "(?!\\s*(?:一下|下)?\\s*(?:工作区|目录|文件|文档|表格|/workspace))"));

    private static final List<Pattern> INTENT_CLAIM_PATTERNS = List.of(
            Pattern.compile("我(?:先|先来|先帮你|先帮您)(?:查|确认|核实|查询|检索)(?:一下|下)?"
                    + "(?!\\s*(?:一下|下)?\\s*(?:工作区|目录|文件|文档|表格|/workspace))"),
            Pattern.compile("\\blet me\\s+(?:first\\s+|quickly\\s+)?(?:check|look\\s+up|verify)\\b", CASE_INSENSITIVE),
            Pattern.compile("\\bi(?:'ll| will)\\s+(?:check|look up|verify|search)\\b", CASE_INSENSITIVE)
    );

    private static final Pattern DENIAL_PATTERN = Pattern.compile(
            "未能(?:成功)?[^。\\n]{0,12}(?:联网|查询|核实|获取|调用)|无法(?:联网|查询|核实|获取)|未经核实|未核实|"
                    + "不能联网|搜索配额[^。\\n]{0,8}(?:用尽|用完|耗尽)|配额[^。\\n]{0,8}(?:用尽|用完|耗尽)|"
                    + "工具(?:调用)?失败|联网(?:失败|不可用|受限)|"
                    + "could not\\s+(?:successfully\\s+)?(?:verify|access|search)|"
                    + "unable\\s+to\\s+(?:verify|search|access)|"
                    + "quota[^\\n]{0,40}(?:exhausted|exceeded)",
            CASE_INSENSITIVE);

    /** 带具体数字/编号的实时性细节（票价、时刻、开放时间、航班车次、气温等）：无工具证据时应附诚实声明。 */
    private static final Pattern REALTIME_SENSITIVE_DETAILS = Pattern.compile(
            "[¥￥]\\s*\\d|\\d+(?:\\.\\d+)?\\s*(?:元|块)|"
                    + "(?:票价|门票|房价|酒店价|价格|费用|余票)[^。\\n]{0,10}\\d|"
                    + "(?:开放|营业)时间[^。\\n]{0,12}\\d{1,2}\\s*[:：点]|"
                    + "(?:航班|车次|列车|高铁|动车)[号]?\\s*[A-Za-z0-9-]{2,}|"
                    + "\\b[A-Z]{1,2}\\d{2,4}\\b(?=[^。\\n]{0,6}(?:次|列车|航班|高铁|动车))|"
                    + "(?:天气|气温|温度)[^。\\n]{0,10}-?\\d+\\s*(?:℃|度)");

    private static final String DISCLAIMER_MARKER = "未能成功调用联网工具核实";
    private static final String DISCLAIMER_MARKER_EN = "I could not successfully verify the latest information";

    /** 名称含这些片段的工具属于本地/会话类工具，不视为联网检索证据。 */
    private static final List<String> NON_WEB_TOOL_TOKENS = List.of(
            "file", "director", "doc", "code", "session", "memory", "note", "skill", "delegate", "todo", "resource");

    private RealtimeClaimGuard() {
    }

    /** 输出中是否已包含（中文或英文）诚实免责声明。 */
    public static boolean hasHonestyDisclaimer(String text) {
        return text != null
                && (text.contains(DISCLAIMER_MARKER) || text.contains(DISCLAIMER_MARKER_EN));
    }

    /**
     * 本轮无成功工具结果时是否需要追加诚实免责声明：
     * 已含免责声明或已明确说明未能核实时不重复追加；否则命中实时声明或实时敏感细节即需要。
     */
    public static boolean needsHonestyDisclaimer(String text) {
        return needsHonestyDisclaimer(text, false, false);
    }

    /**
     * 按证据类型判定是否需要诚实免责声明：联网类声明需本轮有成功的联网检索工具，
     * 工作区扫描类声明需本轮有成功的本地文件/文档类工具，二者不能互相背书。
     */
    public static boolean needsHonestyDisclaimer(String text, boolean hasWebEvidence, boolean hasWorkspaceEvidence) {
        if (text == null || text.isBlank() || hasHonestyDisclaimer(text)) {
            return false;
        }
        if (!hasWebEvidence && matchesAny(WEB_RESULT_CLAIM_PATTERNS, text)) {
            return true;
        }
        if (!hasWorkspaceEvidence && matchesAny(WORKSPACE_RESULT_CLAIM_PATTERNS, text)) {
            return true;
        }
        if (DENIAL_PATTERN.matcher(text).find()) {
            return false;
        }
        if (hasWebEvidence) {
            return false;
        }
        if (matchesAny(INTENT_CLAIM_PATTERNS, text)) {
            return true;
        }
        return REALTIME_SENSITIVE_DETAILS.matcher(text).find();
    }

    /** 回答中是否存在无法用成功工具结果支撑的实时信息声明。 */
    public static boolean hasUnverifiedRealtimeClaim(String text) {
        return hasUnverifiedRealtimeClaim(text, false, false);
    }

    /** 按证据类型判定是否存在未被成功工具结果支撑的实时声明（联网类与工作区类分别核验）。 */
    public static boolean hasUnverifiedRealtimeClaim(String text, boolean hasWebEvidence,
                                                     boolean hasWorkspaceEvidence) {
        if (text == null || text.isBlank()) {
            return false;
        }
        if (!hasWebEvidence && matchesAny(WEB_RESULT_CLAIM_PATTERNS, text)) {
            return true;
        }
        if (!hasWorkspaceEvidence && matchesAny(WORKSPACE_RESULT_CLAIM_PATTERNS, text)) {
            return true;
        }
        if (DENIAL_PATTERN.matcher(text).find()) {
            return false;
        }
        return !hasWebEvidence
                && (matchesAny(WEAK_RESULT_CLAIM_PATTERNS, text) || matchesAny(INTENT_CLAIM_PATTERNS, text));
    }

    /** 工具名是否属于可支撑“实时/联网信息”声明的联网检索类工具（如 AIsearch、baidu-search、web_search）。 */
    public static boolean isRealtimeEvidenceTool(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        String n = toolName.toLowerCase(java.util.Locale.ROOT);
        if (isWorkspaceEvidenceTool(n)) {
            return false;
        }
        for (String localToken : NON_WEB_TOOL_TOKENS) {
            if (n.contains(localToken)) {
                return false;
            }
        }
        return n.contains("search") || n.contains("web") || n.contains("browse")
                || n.contains("fetch") || n.contains("baidu") || n.contains("crawl")
                || n.contains("tavily") || n.contains("serp") || n.contains("weather")
                || n.contains("联网") || n.contains("天气");
    }

    /** 工具名是否属于可支撑“工作区/文件扫描”声明的本地文件、文档或代码类工具。 */
    public static boolean isWorkspaceEvidenceTool(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        String n = toolName.toLowerCase(java.util.Locale.ROOT);
        return n.contains("file") || n.contains("director") || n.contains("workspace")
                || n.contains("doc") || n.equals("execute_code") || n.equals("code_search");
    }

    private static boolean matchesAny(List<Pattern> patterns, String text) {
        for (Pattern pattern : patterns) {
            if (pattern.matcher(text).find()) {
                return true;
            }
        }
        return false;
    }

    /** 将回答中未被工具结果支撑的结果声明中和为“未经核实”，避免以已查询/官方公布口吻陈述。 */
    public static String neutralizeUnverifiedClaims(String text) {
        return neutralizeUnverifiedClaims(text, false, false);
    }

    /** 仅中和缺少对应证据的声明：联网类声明需联网工具证据，工作区类声明需工作区工具证据。 */
    public static String neutralizeUnverifiedClaims(String text, boolean hasWebEvidence,
                                                    boolean hasWorkspaceEvidence) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String result = text;
        if (!hasWebEvidence) {
            for (Pattern pattern : WEB_RESULT_CLAIM_PATTERNS) {
                result = replaceMatches(pattern, result, "（未经核实）", " (unverified) ");
            }
            for (Pattern pattern : WEAK_RESULT_CLAIM_PATTERNS) {
                result = replaceMatches(pattern, result, "据我了解", " to my knowledge ");
            }
        }
        if (!hasWorkspaceEvidence) {
            for (Pattern pattern : WORKSPACE_RESULT_CLAIM_PATTERNS) {
                result = replaceMatches(pattern, result, "（未经核实）", " (unverified) ");
            }
        }
        return result;
    }

    private static String replaceMatches(Pattern pattern, String text, String zhReplacement, String enReplacement) {
        Matcher matcher = pattern.matcher(text);
        StringBuilder sb = new StringBuilder();
        boolean replaced = false;
        while (matcher.find()) {
            String replacement = containsCjk(matcher.group()) ? zhReplacement : enReplacement;
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
            replaced = true;
        }
        if (!replaced) {
            return text;
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    public static String disclaimerFor(String text) {
        return containsCjk(text) ? DISCLAIMER_ZH : DISCLAIMER_EN;
    }

    public static String appendDisclaimer(String text) {
        String base = text == null ? "" : text;
        return base + disclaimerFor(base);
    }

    private static boolean containsCjk(String text) {
        if (text == null) {
            return true;
        }
        return text.codePoints().anyMatch(cp -> cp >= 0x4E00 && cp <= 0x9FFF);
    }
}
