package com.link.linkagent.creator.bilibili.model;

import com.link.linkagent.creator.media.upload.model.DraftVideoRecord;

/** 给作者核对发布文件所需的版本信息。 */
public record BindingVideoVersion(
        String versionId,
        Integer versionNo,
        String versionName,
        String originalFileName,
        Long durationMs
) {
    public static BindingVideoVersion from(DraftVideoRecord draft) {
        return draft == null ? null : new BindingVideoVersion(draft.versionId(), draft.versionNo(),
                draft.versionName(), draft.originalFileName(), draft.durationMs());
    }
}
