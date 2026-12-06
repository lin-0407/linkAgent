package com.link.linkagent.creator.creation.template.animation;

import com.link.linkagent.creator.creation.template.animation.AnimationModels.Revision;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 源码草稿版本与原子补丁。
 *
 * <p>补丁规则刻意严格：每段 old 必须在 base 里精确出现一次，区间不许重叠，全部定位成功才在副本上一次性替换。
 * 不做模糊匹配、不按行号改、不执行模型给的 JS 修改函数——三件事都会在真实项目里悄悄改错位置，
 * 而错位的 HTML 仍然能渲染，只是画面不对，排查成本比直接失败高得多。
 */
@Service
public class AnimationRevisionService {

    private final AnimationMapper mapper;

    public AnimationRevisionService(AnimationMapper mapper) {
        this.mapper = mapper;
    }

    /** 一段替换。old 必须非空且在 base 中唯一。 */
    public record Edit(String old, String replacement) { }

    /** 补丁结果：失败时 code 是稳定原因码，message 只带有限定位上下文。 */
    public record PatchResult(boolean ok, String code, String message, String source, int applied) {
        static PatchResult fail(String code, String message) { return new PatchResult(false, code, message, null, 0); }
    }

    /**
     * 纯函数：不碰数据库，便于用单元测试覆盖重叠、重复、找不到、无变化这些边界。
     *
     * @param base     不可变的基准源码
     * @param edits    替换清单
     * @param maxEdits 单次最多几段
     * @param maxChars 单次替换体积上限（按替换文本的字符数计）
     */
    public static PatchResult apply(String base, List<Edit> edits, int maxEdits, int maxChars) {
        if (base == null || base.isBlank()) return PatchResult.fail("NO_BASE", "没有可修改的基准源码");
        if (edits == null || edits.isEmpty()) return PatchResult.fail("EMPTY_PATCH", "补丁没有任何替换");
        if (edits.size() > maxEdits)
            return PatchResult.fail("PATCH_TOO_LARGE", "一次最多 " + maxEdits + " 段替换，本次 " + edits.size() + " 段");
        int volume = 0;
        List<Range> ranges = new ArrayList<>();
        for (int index = 0; index < edits.size(); index++) {
            Edit edit = edits.get(index);
            if (edit == null || edit.old() == null || edit.old().isEmpty())
                return PatchResult.fail("PATCH_INVALID", "第 " + (index + 1) + " 段替换的 old 为空");
            volume += edit.old().length() + (edit.replacement() == null ? 0 : edit.replacement().length());
            int at = base.indexOf(edit.old());
            if (at < 0)
                return PatchResult.fail("PATCH_NOT_FOUND", "第 " + (index + 1) + " 段在基准源码里找不到："
                        + excerpt(edit.old()));
            // 多处匹配时不能替模型猜「改哪一个」：直接拒绝，让它给出带上下文的更精确片段。
            if (base.indexOf(edit.old(), at + 1) >= 0)
                return PatchResult.fail("PATCH_NOT_UNIQUE", "第 " + (index + 1) + " 段在基准源码里出现多次："
                        + excerpt(edit.old()));
            ranges.add(new Range(at, at + edit.old().length(), index));
        }
        if (volume > maxChars)
            return PatchResult.fail("PATCH_TOO_LARGE", "补丁体积超过 " + maxChars + " 字符");
        ranges.sort(Comparator.comparingInt(Range::start));
        for (int index = 1; index < ranges.size(); index++) {
            if (ranges.get(index).start() < ranges.get(index - 1).end())
                return PatchResult.fail("PATCH_OVERLAP", "第 " + (ranges.get(index - 1).index() + 1) + " 段与第 "
                        + (ranges.get(index).index() + 1) + " 段重叠");
        }
        // 从后往前替换：前面的区间位移不会影响后面已定位的坐标。
        StringBuilder result = new StringBuilder(base);
        for (int index = ranges.size() - 1; index >= 0; index--) {
            Range range = ranges.get(index);
            Edit edit = edits.get(range.index());
            result.replace(range.start(), range.end(), edit.replacement() == null ? "" : edit.replacement());
        }
        String patched = result.toString();
        if (patched.equals(base)) return PatchResult.fail("NO_CHANGE", "补丁没有改变任何内容");
        return new PatchResult(true, "OK", null, patched, ranges.size());
    }

    private record Range(int start, int end, int index) { }

    private static String excerpt(String value) {
        String text = value.strip().replaceAll("\\s+", " ");
        return text.length() <= 60 ? text : text.substring(0, 60) + "…";
    }

    /** 写入一版完整源码。同一动作重放返回原版本，不会产生第二个版本。 */
    public Revision write(String sessionId, String runId, String taskId, String ownerId, String boardId,
            long inputEpoch, String sceneId, String parentRevisionId, String sourceHtml, String sourceFormat,
            String contractHash, String rendererVersion, String kitHash, String bundleVersion, String visualEventsJson,
            String actionId) {
        String hash = AnimationSessionService.sha256(sourceHtml);
        var existing = mapper.revisionByAction(sessionId, actionId);
        if (existing.isPresent()) {
            if (!existing.get().sourceHash().equals(hash))
                throw new IllegalStateException("同一动作已写入过不同内容，已停止以免覆盖原版本");
            return existing.get();
        }
        Revision revision = new Revision(UUID.randomUUID().toString(), sessionId, runId, taskId, ownerId, boardId,
                inputEpoch, sceneId, parentRevisionId, sourceHtml, hash, sourceFormat, contractHash,
                rendererVersion, kitHash, bundleVersion, visualEventsJson, actionId, null, null, null, null, null, null);
        try {
            mapper.insertRevision(revision);
        } catch (DuplicateKeyException race) {
            return mapper.revisionByAction(sessionId, actionId).orElseThrow(() ->
                    new IllegalStateException("版本写入冲突"));
        }
        return mapper.revision(revision.revisionId()).orElse(revision);
    }

    public Optional<Revision> byId(String revisionId) {
        return revisionId == null ? Optional.empty() : mapper.revision(revisionId);
    }

    public Optional<Revision> latest(String sessionId, String sceneId) {
        return mapper.latestRevision(sessionId, sceneId);
    }

    public Optional<Revision> byHash(String sessionId, String sceneId, String hash) {
        return mapper.revisionByHash(sessionId, sceneId, hash);
    }

    /** 检查报告必须与源码摘要一起写：改了代码还沿用旧报告，等于让未检查的画面进成片。 */
    public void saveCheck(String revisionId, String hash, String checkJson) {
        mapper.saveCheck(revisionId, hash, checkJson);
    }

    public void savePreview(String revisionId, String hash, String manifestJson, String visionJson) {
        mapper.savePreview(revisionId, hash, manifestJson, visionJson);
    }

    public void linkTemplate(String revisionId, String templateId) {
        mapper.linkTemplate(revisionId, templateId);
    }
}
