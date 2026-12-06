package com.link.linkagent.agent.citation;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 证据置信度的业务信号回归测试。
 * <p>
 * 这里锁定的不是具体分值，而是三条容易被改坏的判据：
 * (1) 长度不代表可信度——平台返回的短 JSON 必须高于案例库的长列表；
 * (2) 知识库要按层级/命中数/检索模式分档，不能把"自历史 + SQL 兜底"当成优质样本；
 * (3) content 必须保留摘录之外的原文，否则审查器又退化成用摘录复查摘录。
 */
class EvidenceConfidenceTest {

    private static final String PLATFORM_TASK_JSON =
            "{\"taskId\":\"task-9\",\"status\":\"FAILED\",\"failedStage\":\"RENDER\",\"reason\":\"模板渲染超时\"}";

    private static final String KNOWLEDGE_RICH =
            "检索模式：HYBRID；命中 5 条同赛道案例：\n"
                    + "1. 《三分钟讲清一个概念》｜分区:知识｜层级:优品(BENCHMARK)｜播放:180000｜点赞:9200\n"
                    + "   观众原话：「开头三秒就抓住人了」\n"
                    + "2. 《同题对比实验》｜分区:知识｜层级:竞品(COMPETITOR)｜播放:76000\n";

    private static final String KNOWLEDGE_WEAK =
            "检索模式：VECTOR_WITH_SQL_FALLBACK；命中 1 条同赛道案例：\n"
                    + "1. 《去年的旧作》｜分区:生活｜层级:自历史(OWN_HISTORY)｜播放:1200\n";

    @Test
    void shortPlatformFactShouldOutrankLongKnowledgeList() {
        double platform = EvidenceConfidence.forToolObservation("platform_query", PLATFORM_TASK_JSON);
        double knowledge = EvidenceConfidence.forToolObservation("knowledge_search", KNOWLEDGE_RICH);

        assertThat(platform).isCloseTo(0.90D, within(0.001D));
        assertThat(knowledge).isCloseTo(0.85D, within(0.001D));
        assertThat(platform).isGreaterThan(knowledge);
    }

    @Test
    void tinyButAuthoritativePayloadShouldNotBeDowngraded() {
        // 12 个字符的平台事实，比三千字的外部网页更硬；按长度打分会把它压到最低档。
        assertThat(EvidenceConfidence.forToolObservation("platform_query", "{\"ok\":true}"))
                .isCloseTo(0.90D, within(0.001D));
    }

    @Test
    void platformEmptySetShouldFallToMidTier() {
        assertThat(EvidenceConfidence.forToolObservation("platform_query", "{\"list\":[],\"total\":0}"))
                .isCloseTo(0.45D, within(0.001D));
    }

    @Test
    void truncatedPlatformResultShouldLoseALittleNotCollapse() {
        String truncated = PLATFORM_TASK_JSON + "\n【结果已截断，请缩小查询范围；不要把截断内容当完整JSON】";

        assertThat(EvidenceConfidence.forToolObservation("platform_query", truncated))
                .isCloseTo(0.85D, within(0.001D));
    }

    @Test
    void knowledgeShouldRewardBenchmarkAndPunishSelfHistoryWithSqlFallback() {
        assertThat(EvidenceConfidence.forToolObservation("knowledge_search", KNOWLEDGE_RICH))
                .isCloseTo(0.85D, within(0.001D));
        assertThat(EvidenceConfidence.forToolObservation("knowledge_search", KNOWLEDGE_WEAK))
                .isCloseTo(0.52D, within(0.001D));
    }

    @Test
    void knowledgeZeroHitAndToolFailureShouldBeDistinguished() {
        assertThat(EvidenceConfidence.forToolObservation("knowledge_search", "知识库未检索到与「选题」相关的案例。"))
                .isCloseTo(0.35D, within(0.001D));
        assertThat(EvidenceConfidence.forToolObservation("knowledge_search", "知识库检索失败：请提供检索关键词。"))
                .isCloseTo(0.30D, within(0.001D));
    }

    @Test
    void webShouldCountSourcesAndPreferFullTextOverSnippet() {
        String twoSources = "联网搜索结果：\n"
                + "1. 甲\n   来源：https://a.example\n   正文：完整正文\n"
                + "2. 乙\n   来源：https://b.example\n   正文：完整正文\n";
        String snippetOnly = "联网搜索结果：\n1. 甲\n   来源：https://a.example\n   搜索摘要：一句话转述\n";

        assertThat(EvidenceConfidence.forToolObservation("web_search", twoSources))
                .isCloseTo(0.72D, within(0.001D));
        assertThat(EvidenceConfidence.forToolObservation("web_search", snippetOnly))
                .isCloseTo(0.62D, within(0.001D));
        assertThat(EvidenceConfidence.forToolObservation("web_search", "联网搜索未找到相关网页。"))
                .isCloseTo(0.35D, within(0.001D));
    }

    @Test
    void unknownToolShouldStayConservative() {
        assertThat(EvidenceConfidence.forToolObservation("some_new_tool", "返回了一段正常长度的结构化结果，包含三条记录。"))
                .isCloseTo(0.65D, within(0.001D));
        // 未登记的工具不能通过"写得多"拿到案例库/平台事实的分数
        assertThat(EvidenceConfidence.forToolObservation("some_new_tool", "记录".repeat(500)))
                .isCloseTo(0.65D, within(0.001D));
    }

    @Test
    void contentlessPayloadShouldBeTreatedAsEmpty() {
        assertThat(EvidenceConfidence.forToolObservation("platform_query", "ok"))
                .isCloseTo(0.45D, within(0.001D));
    }

    @Test
    void blankObservationShouldFallToFloor() {
        assertThat(EvidenceConfidence.forToolObservation("knowledge_search", "   "))
                .isCloseTo(0.30D, within(0.001D));
        assertThat(EvidenceConfidence.forToolObservation(null, null))
                .isCloseTo(0.30D, within(0.001D));
    }

    @Test
    void reasoningShouldDropOnUncertaintyAndSelfReportedGaps() {
        assertThat(EvidenceConfidence.forWorkerReasoning("该选题在知识区表现稳定，建议沿用开场结构。"))
                .isCloseTo(0.60D, within(0.001D));
        assertThat(EvidenceConfidence.forWorkerReasoning("可能有影响，但无法确认具体范围。"))
                .isCloseTo(0.54D, within(0.001D));
        assertThat(EvidenceConfidence.forWorkerReasoning("没有找到足够数据，暂不能判断该分区表现。"))
                .isCloseTo(0.52D, within(0.001D));
    }

    @Test
    void failureMessageShouldBeValuedByCauseNotLength() {
        assertThat(EvidenceConfidence.forSystemLimitation("error", false))
                .isCloseTo(0.36D, within(0.001D));
        assertThat(EvidenceConfidence.forSystemLimitation("工具 knowledge_search 调用超时，30 秒未返回", false))
                .isCloseTo(0.44D, within(0.001D));
        assertThat(EvidenceConfidence.forSystemLimitation("工具 knowledge_search 调用超时，30 秒未返回", true))
                .isCloseTo(0.39D, within(0.001D));
    }

    @Test
    void evidenceShouldCarryToolAwareConfidence() {
        AgentEvidence platform = AgentEvidence.fromPlanStep(1, "platform_query", PLATFORM_TASK_JSON);
        AgentEvidence knowledge = AgentEvidence.fromPlanStep(2, "knowledge_search", KNOWLEDGE_RICH);
        AgentEvidence empty = AgentEvidence.fromPlanStep(3, "knowledge_search", "知识库未检索到与「选题」相关的案例。");

        assertThat(platform.confidence()).isCloseTo(0.90D, within(0.001D));
        assertThat(knowledge.confidence()).isCloseTo(0.85D, within(0.001D));
        assertThat(empty.confidence()).isCloseTo(0.35D, within(0.001D));
    }

    @Test
    void contentShouldKeepMoreThanQuoteSoAuditorSeesOutsideExcerpt() {
        String observation = KNOWLEDGE_RICH.repeat(12);

        AgentEvidence evidence = AgentEvidence.fromPlanStep(7, "knowledge_search", observation);

        assertThat(evidence.quote().length()).isEqualTo(303);
        assertThat(evidence.content().length()).isEqualTo(703);
        assertThat(evidence.content().length()).isGreaterThan(evidence.quote().length());
    }

    @Test
    void missingConfidenceShouldNotBeTreatedAsTrusted() {
        AgentEvidence evidence = new AgentEvidence("E-1", EvidenceSourceType.TOOL_OBSERVATION, "ref", "内容", "内容", null);

        assertThat(evidence.confidence()).isCloseTo(EvidenceConfidence.UNKNOWN, within(0.001D));
        assertThat(evidence.confidence())
                .isLessThan(EvidenceConfidence.forToolObservation("platform_query", PLATFORM_TASK_JSON));
    }
}
