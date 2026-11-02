package com.link.linkagent.creator.creation.template;

import com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Asset;
import com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Candidate;

import java.util.List;

/**
 * 编译期把可用模板盖到故事板上。
 *
 * 放在编译器而不是某个调用方，是因为「工程摘要」必须在所有入口口径一致：
 * 估算、整片授权、实际渲染读到的必须是同一份投影结果，否则会出现授权对不上或者悄悄用错画面。
 */
public interface TemplateProjector {

    Projection project(String storyboardId, Candidate candidate, List<Asset> assets);

    record Projection(Candidate candidate, List<Asset> assets) {
        public static Projection plain(Candidate candidate, List<Asset> assets) {
            return new Projection(candidate, assets);
        }
    }
}
