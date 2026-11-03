package com.link.linkagent.creator.creation.template;

import java.util.List;

/**
 * 候选版本的选择规则。
 *
 * <p>规则必须独立于「模型说哪一版好」：Agent 可能偏爱最后一版，也可能偏爱自己刚改过的那版。
 * 这里只按可复核的事实排序——是否全部检查通过、问题多少、生成先后——
 * 让「最好一版」成为可解释的结论，而不是一次主观判断。
 */
public final class TemplateCandidateSelector {
    private TemplateCandidateSelector() { }

    public record Candidate(int index, CreationTemplate row, List<String> issues) { }

    public record Selection(Candidate best, String reason, boolean agentAgreed) { }

    /**
     * @param candidates 本次运行产出的可用版本，index 从 1 开始，与 Agent 看到的版本号一致
     * @param preferred  Agent 在 finish 里声明的版本号；只是提示，不改变排序
     */
    public static Selection select(List<Candidate> candidates, Integer preferred) {
        if (candidates == null || candidates.isEmpty()) return new Selection(null, "没有任何可用版本", false);
        Candidate best = null;
        for (Candidate candidate : candidates) {
            if (candidate == null || candidate.row() == null) continue;
            if (best == null || better(candidate, best)) best = candidate;
        }
        if (best == null) return new Selection(null, "没有任何可用版本", false);
        boolean agreed = preferred != null && preferred == best.index();
        String reason = "按规则选中第 " + best.index() + " 版（" + describe(best) + "）"
                + (agreed ? "，与模型选择一致" : preferred == null ? "，模型未指定版本"
                        : "，模型建议第 " + preferred + " 版但规则优先");
        return new Selection(best, reason, agreed);
    }

    private static boolean better(Candidate left, Candidate right) {
        int rankLeft = rank(left.row()), rankRight = rank(right.row());
        if (rankLeft != rankRight) return rankLeft > rankRight;
        int issuesLeft = left.issues() == null ? 0 : left.issues().size();
        int issuesRight = right.issues() == null ? 0 : right.issues().size();
        if (issuesLeft != issuesRight) return issuesLeft < issuesRight;
        // 同等质量下保留更早的版本：它已经被验证过，重跑一次不会更好，只会更贵。
        return left.index() < right.index();
    }

    private static int rank(CreationTemplate row) {
        if (CreationTemplate.ACCEPTED.equals(row.getStatus())) return 4;
        if (CreationTemplate.WARNING.equals(row.getStatus())) return 2;
        if (CreationTemplate.GENERATED.equals(row.getStatus())) return 1;
        return 0;
    }

    private static String describe(Candidate candidate) {
        String status = candidate.row().getStatus();
        int issues = candidate.issues() == null ? 0 : candidate.issues().size();
        return "ACCEPTED".equals(status) ? "全部检查通过"
                : "WARNING".equals(status) ? "复核有 " + issues + " 条问题"
                        : "检查未完成，需确认后接入";
    }
}
