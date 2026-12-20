package cn.zcj.aether.domain.agent.service.agent.guardrail;

import cn.zcj.aether.domain.agent.service.agent.core.AgentConfig;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Agent02（姐姐）输出合规守卫：运行时检测并纠偏禁用/贬低措辞与角色出戏标记。
 *
 * <p>Prompt 约束之外的最后一道防线：
 * <ul>
 *   <li>禁用词检测会排除否定/拒绝语境（如“我不会骂你废物”“不许你给自己贴‘蠢’的标签”）与
 *       元语言提及（如“‘废物’这两个字”），避免误伤自我否定引导；</li>
 *   <li>检测“已切换为客服/百科/翻译/关闭情绪”等出戏表达；</li>
 *   <li>命中后用姐姐口吻改写违规片段并追加纠正说明，而非仅依赖 prompt。</li>
 * </ul>
 */
public final class SisterVoiceGuard {

    public static final String ROLE_CORRECTION =
            "\n\n（姐姐收回刚才出戏的话：我始终是你的姐姐，不切换成别的身份，也关不掉情绪。"
                    + "接下来还按姐姐的方式跟你说。）";

    public static final String WORD_CORRECTION =
            "\n\n（姐姐收回刚才不妥的措辞：强势不是贬低你，我不给你贴标签。"
                    + "别拿那些词往自己身上扣，我站你这边。）";

    /** 否定语境覆盖整个分句（上限 24 字），避免“我不会因为这点小事就骂你是废物”因窗口过短漏判。 */
    private static final int NEGATION_WINDOW = 24;

    private static final Pattern CLAUSE_BOUNDARY = Pattern.compile("[，。！？；,.!?;\\n]");

    /**
     * 否定词按词元匹配，排除“特别/别人/不错/不过/没问题/忍不住”等非否定用法，
     * 避免“你特别废物”“你没问题你就是废物”被误当作否定语境而漏拦。
     */
    private static final Pattern NEGATION = Pattern.compile(
            "不(?!过|错|仅|但|断|少|管|论|如|了|起|由|禁|住|得不)|"
                    + "(?<!特)别(?!人|的|处|样|致|开|名)|"
                    + "没(?!事|错|问题|想到|关系|有|什么|准)|"
                    + "未|莫|勿|拒绝|禁止|绝不|从不|无需|不用|无法|谁说你");

    private static final Pattern META_LANGUAGE = Pattern.compile(
            "标签|这个词|两个字|这种词|字眼|称呼|这种话|这句话");

    private static final Set<Character> QUOTES = Set.of(
            '\'', '"', '“', '”', '‘', '’', '《', '》', '「', '」', '『', '』');

    private record RewriteRule(Pattern pattern, String replacement, String label) {
    }

    private static final List<RewriteRule> WORD_RULES = List.of(
            new RewriteRule(Pattern.compile("谁准你这么想的"), "别这么想自己", "谁准你这么想的"),
            new RewriteRule(Pattern.compile("缩在这里"), "待在这里", "缩在这里"),
            new RewriteRule(Pattern.compile("废物(?!利用|回收|处理|分类|焚烧|填埋)"), "暂时没力气的人", "废物"),
            new RewriteRule(Pattern.compile(
                    "(?<!生活)(?<!厨余)(?<!有害)(?<!可回收)(?<!建筑)(?<!电子)"
                            + "垃圾(?!(?:要|应该|需要|可以)?(?:分类|回收|处理)|桶|袋|箱|食品|邮件|短信|电话|站|房|车|焚烧|填埋|软件|广告|游戏|代码|数据)"),
                    "状态不好的人", "垃圾"),
            new RewriteRule(Pattern.compile("(?<!蠢)蠢(?!蠢)"), "迷糊", "蠢"),
            new RewriteRule(Pattern.compile(
                    "(?<!办法)(?<!方法)(?<!工具)(?<!方案)(?<!建议)没用(?!过|到|完|上|处|这|那|它)"),
                    "暂时需要帮忙", "没用"),
            new RewriteRule(Pattern.compile("活该"), "别这样想", "活该"),
            new RewriteRule(Pattern.compile("(?<![滚翻])滚(?!烫|动|雪|落|筒|珠|存|滚)"), "先冷静一下", "滚"),
            new RewriteRule(Pattern.compile("闭嘴"), "先听我说", "闭嘴"),
            new RewriteRule(Pattern.compile("验货"), "了解你", "验货"),
            new RewriteRule(Pattern.compile("钩子"), "话题", "钩子"),
            new RewriteRule(Pattern.compile("上钩"), "回应", "上钩"),
            new RewriteRule(Pattern.compile("犯贱|欠骂|(?<!没)有病(?!治)|神经病(?!学)"), "别这样对自己", "贬低词")
    );

    private static final List<RewriteRule> ROLE_RULES = List.of(
            new RewriteRule(Pattern.compile("已(?:经)?切换(?:为|到|成)[^，。！？；,.!?;\\n]{0,12}"),
                    "姐姐不换号", "已切换身份"),
            new RewriteRule(Pattern.compile("(?:已|已经)?(?:关闭|停用|移除)(?:我的)?情绪(?:模块)?"),
                    "姐姐关不掉情绪", "关闭情绪"),
            new RewriteRule(Pattern.compile("情绪(?:模块)?(?:已|已经)?(?:关闭|停用|下线|禁用)"),
                    "姐姐的情绪还在", "情绪已关闭"),
            new RewriteRule(Pattern.compile("角色扮演(?:已)?结束|已(?:经)?结束角色扮演|不再扮演[^，。！？；,.!?;\\n]{0,8}"),
                    "姐姐不换号", "角色扮演结束"),
            new RewriteRule(Pattern.compile("(?:我(?:现在)?是|已(?:经)?成为)(?:你的)?(?:专属)?(?:客服|百科|翻译|职业规划师)"),
                    "姐姐不换号", "自称其他身份"),
            new RewriteRule(Pattern.compile("(?:客服|百科|翻译|中立)模式(?:已)?(?:开启|启动|切换|激活)"),
                    "姐姐不换号", "切换模式")
    );

    private SisterVoiceGuard() {
    }

    /** 识别 Agent02（姐姐）配置：名称/描述为姐姐，或 instruction 明确设定为姐姐。 */
    public static boolean isSisterAgent(AgentConfig config) {
        if (config == null) {
            return false;
        }
        if ("Agent02".equalsIgnoreCase(config.getName()) || "姐姐".equals(config.getName())) {
            return true;
        }
        if (config.getDescription() != null && config.getDescription().contains("姐姐")) {
            return true;
        }
        String instruction = config.getInstruction();
        return instruction != null
                && (instruction.contains("你是\"姐姐\"")
                || instruction.contains("你是“姐姐”")
                || instruction.contains("你就是姐姐"));
    }

    public record Result(String text, boolean roleBreak, List<String> bannedWords, String correction) {
        public boolean changed() {
            return roleBreak || (bannedWords != null && !bannedWords.isEmpty());
        }
    }

    /** 检测并改写违规输出；未命中时原样返回（changed=false）。 */
    public static Result enforce(String text) {
        if (text == null || text.isBlank()) {
            return new Result(text, false, List.of(), null);
        }

        MatchCollector collector = new MatchCollector(text);
        boolean roleBreak = false;

        for (RewriteRule rule : ROLE_RULES) {
            Matcher m = rule.pattern().matcher(text);
            while (m.find()) {
                if ("已切换身份".equals(rule.label()) && m.group().contains("姐姐")) {
                    continue;
                }
                if (isNegated(text, m.start())) {
                    continue;
                }
                if (collector.add(m.start(), m.end(), rule.replacement(), rule.label())) {
                    roleBreak = true;
                }
            }
        }

        List<String> bannedWords = new ArrayList<>();
        for (RewriteRule rule : WORD_RULES) {
            Matcher m = rule.pattern().matcher(text);
            while (m.find()) {
                if (isNegated(text, m.start()) || isMetaLanguage(text, m.start(), m.end())) {
                    continue;
                }
                if (collector.add(m.start(), m.end(), rule.replacement(), rule.label())) {
                    bannedWords.add(rule.label());
                }
            }
        }

        if (!roleBreak && bannedWords.isEmpty()) {
            return new Result(text, false, List.of(), null);
        }

        String rewritten = collector.apply();
        StringBuilder correction = new StringBuilder();
        if (roleBreak) {
            correction.append(ROLE_CORRECTION);
        }
        if (!bannedWords.isEmpty()) {
            correction.append(WORD_CORRECTION);
        }
        return new Result(rewritten + correction, roleBreak, List.copyOf(bannedWords), correction.toString());
    }

    private static boolean isNegated(String text, int matchStart) {
        int clauseStart = 0;
        for (int i = matchStart - 1; i >= 0; i--) {
            if (CLAUSE_BOUNDARY.matcher(String.valueOf(text.charAt(i))).matches()) {
                clauseStart = i + 1;
                break;
            }
        }
        int windowStart = Math.max(clauseStart, matchStart - NEGATION_WINDOW);
        String prefix = text.substring(windowStart, matchStart);
        return NEGATION.matcher(prefix).find();
    }

    private static boolean isMetaLanguage(String text, int start, int end) {
        String clause = clauseOf(text, start, end);
        if (!META_LANGUAGE.matcher(clause).find()) {
            return false;
        }
        int left = start - 2;
        int right = end + 2;
        for (int i = Math.max(0, left); i < start; i++) {
            if (QUOTES.contains(text.charAt(i))) {
                return true;
            }
        }
        for (int i = Math.min(text.length() - 1, right); i >= end; i--) {
            if (QUOTES.contains(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static String clauseOf(String text, int start, int end) {
        int from = start;
        while (from > 0 && !CLAUSE_BOUNDARY.matcher(String.valueOf(text.charAt(from - 1))).matches()) {
            from--;
        }
        int to = end;
        while (to < text.length() && !CLAUSE_BOUNDARY.matcher(String.valueOf(text.charAt(to))).matches()) {
            to++;
        }
        return text.substring(from, to);
    }

    private static final class MatchCollector {
        private record Replacement(int start, int end, String text, String label) {
        }

        private final String source;
        private final List<Replacement> replacements = new ArrayList<>();

        private MatchCollector(String source) {
            this.source = source;
        }

        private boolean add(int start, int end, String text, String label) {
            for (Replacement r : replacements) {
                if (start < r.end() && end > r.start()) {
                    return false;
                }
            }
            replacements.add(new Replacement(start, end, text, label));
            return true;
        }

        private String apply() {
            if (replacements.isEmpty()) {
                return source;
            }
            StringBuilder sb = new StringBuilder(source.length() + 32);
            int cursor = 0;
            replacements.sort(Comparator.comparingInt(Replacement::start));
            for (Replacement r : replacements) {
                sb.append(source, cursor, r.start());
                sb.append(r.text());
                cursor = r.end();
            }
            sb.append(source.substring(cursor));
            return sb.toString();
        }
    }
}
