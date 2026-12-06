package com.link.linkagent.agent.citation;

import com.link.linkagent.common.util.TextUtil;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 证据置信度的动态估算器：按<b>工具类别 + 平台业务信号</b>打分。
 * <p>
 * <b>为什么不能用文本长度当质量刻度：</b>本平台的 Agent 工具输出形态差异极大，
 * 长度与可信度基本无关，甚至方向相反：
 * <ul>
 *   <li>{@code platform_query} 返回 {@code {"status":"FAILED","reason":"..."}} 只有几十字，
 *       但这是数据库里的事实，比三千字的案例列表硬得多；</li>
 *   <li>{@code knowledge_search} 命中 5 条写得满满当当，也只代表"同赛道有这些案例"，
 *       是参考样本而非事实依据；</li>
 *   <li>长结果往往是列表更全，截断才损失信息——用长度扣分等于惩罚"查得更全"。</li>
 * </ul>
 * 因此长度只保留一个用途：识别"根本没有内容"的返回（{@code ok} / {@code []} / {@code null}），
 * 这不是刻度，是空值判定。真正的分档来自：
 * <ol>
 *   <li><b>来源权威性</b>——平台数据库事实 &gt; 平台官方文档 &gt; 案例库参考 &gt; 外部网页；</li>
 *   <li><b>工具自报的业务标记</b>——知识库的层级（优品/竞品/自历史）、检索模式（是否 SQL 兜底）、
 *       命中条数、是否带观众原话；联网搜索的来源条数与是否抓到正文；</li>
 *   <li><b>失败/空结果</b>——工具自己的错误文案与空集标记，比任何文本统计都准。</li>
 * </ol>
 * <b>已知缺口（需要改工具契约才能补）：</b>时效衰减与跨工具交叉验证。前者要求工具在结果里
 * 自报 {@code observedAt}，后者要求 Synthesizer 层按"多源支持同一结论"合并加分；
 * 两者都不该在证据构造时猜文本。
 * <p>
 * 所有出口落在 [{@value #MIN}, {@value #MAX}] 且保留两位小数；任何来源都不给 1.0。
 */
public final class EvidenceConfidence {

    /**
     * 未提供置信度时的兜底分。
     * <p>
     * 取最低档而不是中位数：来源质量未知的证据不该和已验证的工具观察获得同等话语权。
     */
    public static final double UNKNOWN = 0.30D;

    private static final double MIN = 0.30D;
    private static final double MAX = 0.90D;

    // ---------- 来源权威性分档 ----------

    /** 平台自身的数据库事实（任务、运行记录、计划状态）：查询成功即最硬的证据。 */
    private static final double PLATFORM_FACT_BASE = 0.90D;

    /** 平台官方文档/指引：口径权威，但可能滞后于实现。 */
    private static final double PLATFORM_DOC_BASE = 0.80D;

    /** 案例库检索：同赛道样本，是参考而不是平台事实。 */
    private static final double KNOWLEDGE_BASE = 0.70D;

    /** 案例库上限：命中再好也只是样本。 */
    private static final double KNOWLEDGE_MAX = 0.85D;

    /** 外部网页：未审内容，来源质量方差最大。 */
    private static final double WEB_BASE = 0.68D;

    /** 外部网页上限。 */
    private static final double WEB_MAX = 0.82D;

    /** 未知工具的保守基准。 */
    private static final double GENERIC_BASE = 0.65D;

    /** 未知工具上限。 */
    private static final double GENERIC_MAX = 0.80D;

    // ---------- 空结果与失败 ----------

    /** 平台查询成功但为空集：\"确实没有记录\"是事实，但支撑不了任何结论。 */
    private static final double EMPTY_PLATFORM_FACT = 0.45D;

    /** 案例库零命中：同理，且创作者业务里"没有同类案例"本身就削弱了建议的可信度。 */
    private static final double EMPTY_KNOWLEDGE = 0.35D;

    /** 联网搜索零命中。 */
    private static final double EMPTY_WEB = 0.35D;

    /** 其他工具的空结果。 */
    private static final double EMPTY_GENERIC = 0.40D;

    /** 工具自报失败/不可用：没有任何可用事实。 */
    private static final double FAILED = 0.30D;

    /** 返回体没有任何信息（ok / true / [] / {}）：等同于空。 */
    private static final double NO_INFORMATION = 0.45D;

    // ---------- 调整量 ----------

    private static final double HIT_RICH_BONUS = 0.06D;
    private static final double HIT_SINGLE_PENALTY = 0.04D;
    private static final double BENCHMARK_BONUS = 0.06D;
    private static final double SELF_HISTORY_ONLY_PENALTY = 0.08D;
    private static final double SQL_FALLBACK_PENALTY = 0.06D;
    private static final double AUDIENCE_QUOTE_BONUS = 0.03D;
    private static final double MULTI_SOURCE_BONUS = 0.04D;
    private static final double SNIPPET_ONLY_PENALTY = 0.04D;
    private static final double SINGLE_SOURCE_PENALTY = 0.02D;
    private static final double TRUNCATION_PENALTY = 0.05D;
    private static final double UNCERTAINTY_PENALTY = 0.06D;
    private static final double MISSING_DATA_PENALTY = 0.08D;
    private static final double CAUSE_PRESENT_BONUS = 0.04D;
    private static final double NO_CAUSE_PENALTY = 0.04D;

    /** 工具显式截断标记，优先于任何长度判断。 */
    private static final String TRUNCATION_MARK = "【结果已截断";

    /** 工具自报失败的引导语：错误文案总在开头，限定前 60 字避免正文干扰。 */
    private static final List<String> FAILURE_PREFIXES = List.of(
            "知识库检索失败", "知识库检索暂不可用", "联网搜索失败", "联网搜索不可用",
            "调用失败", "查询失败", "执行失败", "请求失败", "获取失败", "工具不可用"
    );

    private static final List<String> EMPTY_SIGNALS = List.of(
            "未找到", "没有找到", "未检索到", "未命中", "无匹配", "无结果", "结果为空",
            "暂无数据", "没有相关", "no result", "no results", "not found", "empty result"
    );

    private static final List<String> UNCERTAINTY_SIGNALS = List.of(
            "可能", "推测", "不确定", "无法确认", "未验证", "大概", "或许", "probably", "maybe", "unsure"
    );

    private static final List<String> MISSING_DATA_SIGNALS = List.of(
            "未找到", "没有找到", "无法获取", "缺少", "没有数据", "无相关", "数据不足"
    );

    /** 失败说明里是否讲清了原因，决定它能否帮用户理解缺口。 */
    private static final List<String> FAILURE_CAUSE_SIGNALS = List.of(
            "超时", "timeout", "权限", "不存在", "未配置", "限流", "rate limit", "超限",
            "参数", "网络", "连接", "解析", "状态码", "拒绝", "forbidden", "denied"
    );

    /** 平台查询的空集标记（JSON 键名来自 platform_query 的操作目录返回）。 */
    private static final List<String> PLATFORM_EMPTY_MARKERS = List.of(
            "\"total\":0", "\"count\":0", "\"items\":[]", "\"list\":[]", "\"records\":[]", "\"data\":[]"
    );

    /** 匹配知识库返回头部的"命中 N 条"。 */
    private static final Pattern KNOWLEDGE_HIT_PATTERN = Pattern.compile("命中\\s*(\\d+)\\s*条");

    /** 见 {@link #head(String)}。 */
    private static final int FAILURE_SCAN_CHARS = 60;

    private EvidenceConfidence() {
    }

    /**
     * 估算工具观察证据的置信度。
     *
     * @param toolName    Plan 步骤里的工具名（如 knowledge_search / platform_query），可为 null
     * @param observation 工具返回的原始观察文本，可为 null
     * @return [0.30, 0.90] 之间的两位小数
     */
    public static double forToolObservation(String toolName, String observation) {
        String text = TextUtil.collapseWhitespace(observation);
        if (TextUtil.isBlank(text)) {
            return MIN;
        }
        if (isFailureText(text)) {
            return FAILED;
        }
        if (isNoInformation(text)) {
            return NO_INFORMATION;
        }
        return switch (familyOf(toolName)) {
            case PLATFORM_FACT -> platformFact(text);
            case PLATFORM_DOC -> platformDoc(text);
            case KNOWLEDGE -> knowledge(text);
            case WEB -> web(text);
            case GENERIC -> generic(text);
        };
    }

    /**
     * 估算 Worker 推理证据的置信度。
     * <p>
     * 推理不是事实，因此只在基准 0.60 上做向下调整：出现"可能/推测"类措辞扣 0.06，
     * 摘要自己承认缺数据扣 0.08。不用长度做刻度——写得长不等于推断得对，
     * 写得短也可能是精确结论。
     *
     * @param summary Worker 结论摘要，可为 null
     * @return [0.30, 0.90] 之间的两位小数
     */
    public static double forWorkerReasoning(String summary) {
        String text = TextUtil.collapseWhitespace(summary);
        if (TextUtil.isBlank(text)) {
            return MIN;
        }
        double score = 0.60D;
        if (containsAny(text, UNCERTAINTY_SIGNALS)) {
            score -= UNCERTAINTY_PENALTY;
        }
        if (containsAny(text, MISSING_DATA_SIGNALS)) {
            score -= MISSING_DATA_PENALTY;
        }
        return round(score);
    }

    /**
     * 估算失败/受限说明的置信度。
     * <p>
     * 衡量的是"这条说明能否解释清楚缺口"，判据是含不含具体原因（超时、权限、限流、参数……），
     * 而不是字多字少：只有错误码的说明帮不上用户，写了原因的低档也有解释价值。
     *
     * @param message    错误信息，可为 null
     * @param workerSide 是否来自 Worker 侧（Worker 失败可能源于任务切分，基准分更低）
     * @return [0.25, 0.90] 之间的两位小数
     */
    public static double forSystemLimitation(String message, boolean workerSide) {
        double base = workerSide ? 0.35D : 0.40D;
        String text = TextUtil.collapseWhitespace(message);
        if (TextUtil.isBlank(text)) {
            return 0.25D;
        }
        double score = base + (containsAny(text, FAILURE_CAUSE_SIGNALS)
                ? CAUSE_PRESENT_BONUS : -NO_CAUSE_PENALTY);
        return round(score);
    }

    // ---------- 各来源族的打分 ----------

    /** 平台数据库事实：成功即 0.90；空集降为中档；显式截断略降，因为截断的列表不能支撑"只有这些"的结论。 */
    private static double platformFact(String text) {
        if (isPlatformEmpty(text)) {
            return EMPTY_PLATFORM_FACT;
        }
        double score = PLATFORM_FACT_BASE;
        if (text.contains(TRUNCATION_MARK)) {
            score -= TRUNCATION_PENALTY;
        }
        return round(score);
    }

    /** 平台官方文档：口径可信但可能滞后，上限低于数据库事实。 */
    private static double platformDoc(String text) {
        if (containsAny(text, EMPTY_SIGNALS)) {
            return EMPTY_GENERIC;
        }
        double score = PLATFORM_DOC_BASE;
        if (text.contains(TRUNCATION_MARK)) {
            score -= TRUNCATION_PENALTY;
        }
        return round(score);
    }

    /**
     * 案例库：基准 0.70，再按业务信号调整。
     * <ul>
     *   <li>命中 ≥3 条 +0.06，只命中 1 条 -0.04（孤例）；</li>
     *   <li>含 BENCHMARK/优品 +0.06（平台认证的优质样本）；</li>
     *   <li>只有 OWN_HISTORY/自历史 -0.08（自家旧作不构成外部参照）；</li>
     *   <li>检索模式落到 SQL 兜底 -0.06（语义召回不足，只是关键词凑出来的）；</li>
     *   <li>带观众原话 +0.03（有质性证据，可支撑"受众感受"这一维度）。</li>
     * </ul>
     */
    private static double knowledge(String text) {
        int hits = parseKnowledgeHits(text);
        if (hits == 0) {
            return EMPTY_KNOWLEDGE;
        }
        double score = KNOWLEDGE_BASE;
        if (hits >= 3) {
            score += HIT_RICH_BONUS;
        } else if (hits == 1) {
            score -= HIT_SINGLE_PENALTY;
        }
        boolean hasBenchmark = text.contains("BENCHMARK") || text.contains("优品");
        boolean hasCompetitor = text.contains("COMPETITOR") || text.contains("竞品");
        boolean selfHistoryOnly = !hasBenchmark && !hasCompetitor
                && (text.contains("OWN_HISTORY") || text.contains("自历史"));
        if (hasBenchmark) {
            score += BENCHMARK_BONUS;
        }
        if (selfHistoryOnly) {
            score -= SELF_HISTORY_ONLY_PENALTY;
        }
        if (text.contains("SQL_FALLBACK") || text.contains("检索模式：SQL")) {
            score -= SQL_FALLBACK_PENALTY;
        }
        if (text.contains("观众原话")) {
            score += AUDIENCE_QUOTE_BONUS;
        }
        if (text.contains(TRUNCATION_MARK)) {
            score -= TRUNCATION_PENALTY;
        }
        return round(Math.min(KNOWLEDGE_MAX, score));
    }

    /**
     * 联网搜索：基准 0.68。
     * 多来源 +0.04、单来源 -0.02；只拿到搜索摘要（未抓到正文）-0.04——
     * 摘要是搜索引擎的转述，正文才是原文。
     */
    private static double web(String text) {
        if (containsAny(head(text), EMPTY_SIGNALS)) {
            return EMPTY_WEB;
        }
        double score = WEB_BASE;
        int sources = countOccurrences(text, "来源：");
        if (sources >= 2) {
            score += MULTI_SOURCE_BONUS;
        } else if (sources == 1) {
            score -= SINGLE_SOURCE_PENALTY;
        }
        if (!text.contains("正文：") && text.contains("搜索摘要：")) {
            score -= SNIPPET_ONLY_PENALTY;
        }
        if (text.contains(TRUNCATION_MARK)) {
            score -= TRUNCATION_PENALTY;
        }
        return round(Math.min(WEB_MAX, score));
    }

    /** 未知工具：保守基准，只做空结果判定，不猜语义。 */
    private static double generic(String text) {
        if (containsAny(head(text), EMPTY_SIGNALS)) {
            return EMPTY_GENERIC;
        }
        double score = GENERIC_BASE;
        if (text.contains(TRUNCATION_MARK)) {
            score -= TRUNCATION_PENALTY;
        }
        return round(Math.min(GENERIC_MAX, score));
    }

    // ---------- 判定辅助 ----------

    /** 工具族划分。工具名来自 Plan 步骤的 action，未识别的一律走 GENERIC。 */
    private enum ToolFamily {
        PLATFORM_FACT,
        PLATFORM_DOC,
        KNOWLEDGE,
        WEB,
        GENERIC
    }

    private static ToolFamily familyOf(String toolName) {
        if (TextUtil.isBlank(toolName)) {
            return ToolFamily.GENERIC;
        }
        String name = toolName.trim().toLowerCase(Locale.ROOT);
        if (name.equals("platform_query") || name.equals("platform_run_context")
                || name.equals("creator_task_context") || name.equals("platform_operations")) {
            return ToolFamily.PLATFORM_FACT;
        }
        if (name.equals("platform_guide") || name.equals("platform_skill")) {
            return ToolFamily.PLATFORM_DOC;
        }
        if (name.equals("knowledge_search")) {
            return ToolFamily.KNOWLEDGE;
        }
        if (name.equals("web_search")) {
            return ToolFamily.WEB;
        }
        return ToolFamily.GENERIC;
    }

    /**
     * 是否工具自报失败。
     * <p>
     * 只看开头 60 字：工具的失败文案都写在返回体最前面，而正常的平台查询结果里
     * 完全可能出现 {@code "status":"FAILED"}（那描述的是任务状态，不是工具失败）。
     */
    private static boolean isFailureText(String text) {
        String head = head(text, FAILURE_SCAN_CHARS);
        for (String prefix : FAILURE_PREFIXES) {
            if (head.startsWith(prefix)) {
                return true;
            }
        }
        // platform_query 整体返回错误对象时形如 {"error":"..."}，此时没有任何业务数据可引用。
        // 注意不能把 {"code":0,"message":"ok",...} 这类正常信封当失败：平台查询大量返回带 code 的业务对象。
        String trimmed = text.trim();
        return trimmed.startsWith("{\"error\"") || trimmed.startsWith("{\"success\":false");
    }

    /** 返回体没有任何可引用信息（工具的执行确认，不是证据）。 */
    private static boolean isNoInformation(String text) {
        String normalized = text.trim().toLowerCase(Locale.ROOT);
        return normalized.equals("ok") || normalized.equals("success") || normalized.equals("true")
                || normalized.equals("false") || normalized.equals("null")
                || normalized.equals("[]") || normalized.equals("{}");
    }

    /** 平台查询的空集标记。 */
    private static boolean isPlatformEmpty(String text) {
        String compact = text.replace(" ", "");
        for (String marker : PLATFORM_EMPTY_MARKERS) {
            if (compact.contains(marker)) {
                return true;
            }
        }
        return compact.equals("[]") || compact.equals("{}") || containsAny(head(text), EMPTY_SIGNALS);
    }

    /** 解析知识库返回头部的命中条数；没有该头部说明不是标准检索返回，按 0 处理。 */
    private static int parseKnowledgeHits(String text) {
        Matcher matcher = KNOWLEDGE_HIT_PATTERN.matcher(head(text, 200));
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
    }

    /** 取开头一段用于信号匹配，避免正文内容造成误判。 */
    private static String head(String text) {
        return head(text, 200);
    }

    private static String head(String text, int limit) {
        return text.length() <= limit ? text : text.substring(0, limit);
    }

    private static boolean containsAny(String text, List<String> signals) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String signal : signals) {
            if (lower.contains(signal)) {
                return true;
            }
        }
        return false;
    }

    private static int countOccurrences(String text, String token) {
        int count = 0;
        int index = text.indexOf(token);
        while (index >= 0) {
            count++;
            index = text.indexOf(token, index + token.length());
        }
        return count;
    }

    /** 先夹到边界再保留两位小数，避免 0.8500000000000001 这类值进入提示词。 */
    private static double round(double score) {
        double clamped = Math.max(MIN, Math.min(MAX, score));
        return Math.round(clamped * 100D) / 100D;
    }
}
