package com.link.linkagent.creator.creation.template;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Optional;

/** 模板版本表；只做精确读写，状态语义留给服务层，避免 SQL 里再藏一套规则。 */
@Mapper
public interface CreationTemplateMapper {

    @Insert("""
        INSERT INTO creator_creation_template(template_id,task_id,owner_id,storyboard_id,storyboard_revision,
            scene_id,render_spec_hash,cache_key,artifact_sha256,kit_hash,renderer_version,style_id,status,
            video_asset_id,duration_ms,frame_count,html,original_scene_json,check_json,quality_json,vision_json,
            attempts,elapsed_ms,generation_mode,agent_run_id,agent_rounds,prompt_tokens,completion_tokens,llm_cost_cny)
        VALUES(#{templateId},#{taskId},#{ownerId},#{storyboardId},#{storyboardRevision},#{sceneId},
            #{renderSpecHash},#{cacheKey},#{artifactSha256},#{kitHash},#{rendererVersion},#{styleId},#{status},
            #{videoAssetId},#{durationMs},#{frameCount},#{html},#{originalSceneJson},#{checkJson},#{qualityJson},
            #{visionJson},#{attempts},#{elapsedMs},#{generationMode},#{agentRunId},#{agentRounds},
            #{promptTokens},#{completionTokens},#{llmCostCny})
        """)
    int insert(CreationTemplate template);

    /** 生成结束：状态、产物素材与三份结论一次写入，避免出现「有素材但不知道过没过」的中间态。 */
    @Update("""
        UPDATE creator_creation_template SET status=#{status},video_asset_id=#{videoAssetId},
            artifact_sha256=#{artifactSha256},render_spec_hash=#{renderSpecHash},kit_hash=#{kitHash},
            renderer_version=#{rendererVersion},check_json=#{checkJson},quality_json=#{qualityJson},
            vision_json=#{visionJson},attempts=#{attempts},elapsed_ms=#{elapsedMs},
            generation_mode=#{generationMode},agent_run_id=#{agentRunId},agent_rounds=#{agentRounds},
            prompt_tokens=#{promptTokens},completion_tokens=#{completionTokens},llm_cost_cny=#{llmCostCny},
            failure_code=NULL,failure_message=NULL
        WHERE template_id=#{templateId} AND status='GENERATING'
        """)
    int finish(@Param("templateId") String templateId, @Param("status") String status,
            @Param("videoAssetId") String videoAssetId, @Param("artifactSha256") String artifactSha256,
            @Param("renderSpecHash") String renderSpecHash, @Param("kitHash") String kitHash,
            @Param("rendererVersion") String rendererVersion, @Param("checkJson") String checkJson,
            @Param("qualityJson") String qualityJson, @Param("visionJson") String visionJson,
            @Param("attempts") int attempts, @Param("elapsedMs") long elapsedMs,
            @Param("generationMode") String generationMode, @Param("agentRunId") String agentRunId,
            @Param("agentRounds") int agentRounds, @Param("promptTokens") int promptTokens,
            @Param("completionTokens") int completionTokens,
            @Param("llmCostCny") java.math.BigDecimal llmCostCny);

    @Update("""
        UPDATE creator_creation_template SET status='FAILED',failure_code=#{code},failure_message=#{message},
            attempts=#{attempts},elapsed_ms=#{elapsedMs},generation_mode=#{generationMode},
            agent_run_id=#{agentRunId},agent_rounds=#{agentRounds},prompt_tokens=#{promptTokens},
            completion_tokens=#{completionTokens},llm_cost_cny=#{llmCostCny}
        WHERE template_id=#{templateId} AND status='GENERATING'
        """)
    int fail(@Param("templateId") String templateId, @Param("code") String code,
            @Param("message") String message, @Param("attempts") int attempts,
            @Param("elapsedMs") long elapsedMs, @Param("generationMode") String generationMode,
            @Param("agentRunId") String agentRunId, @Param("agentRounds") int agentRounds,
            @Param("promptTokens") int promptTokens, @Param("completionTokens") int completionTokens,
            @Param("llmCostCny") java.math.BigDecimal llmCostCny);

    @Select("SELECT * FROM creator_creation_template WHERE template_id=#{templateId} AND task_id=#{taskId} AND owner_id=#{ownerId}")
    Optional<CreationTemplate> find(@Param("taskId") String taskId, @Param("ownerId") String ownerId,
            @Param("templateId") String templateId);

    @Select("SELECT * FROM creator_creation_template WHERE storyboard_id=#{storyboardId} AND scene_id=#{sceneId} AND render_spec_hash=#{specHash}")
    Optional<CreationTemplate> bySpec(@Param("storyboardId") String storyboardId, @Param("sceneId") String sceneId,
            @Param("specHash") String specHash);

    /** 同一批输入最近一次的产物：用于重复点击时直接复用，不再调用模型。 */
    @Select("""
        SELECT * FROM creator_creation_template
        WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND storyboard_id=#{storyboardId}
          AND scene_id=#{sceneId} AND cache_key=#{cacheKey}
          AND status IN ('ACCEPTED','WARNING','GENERATED','GENERATING')
        ORDER BY create_time DESC,template_id DESC LIMIT 1
        """)
    Optional<CreationTemplate> latestByCache(@Param("taskId") String taskId, @Param("ownerId") String ownerId,
            @Param("storyboardId") String storyboardId, @Param("sceneId") String sceneId,
            @Param("cacheKey") String cacheKey);

    @Select("""
        SELECT * FROM creator_creation_template
        WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND storyboard_id=#{storyboardId}
        ORDER BY scene_id,create_time DESC
        """)
    List<CreationTemplate> byBoard(@Param("taskId") String taskId, @Param("ownerId") String ownerId,
            @Param("storyboardId") String storyboardId);

    /**
     * 当前故事板修订号下允许接入的模板。
     * 修订号在 SQL 里直接比对：故事板一变，旧模板连候选都不是，不会等到投影时才被过滤掉。
     */
    @Select("""
        SELECT t.* FROM creator_creation_template t
        JOIN creator_creation_storyboard b ON b.storyboard_id=t.storyboard_id
            AND b.task_id=t.task_id AND b.owner_id=t.owner_id
        WHERE t.storyboard_id=#{storyboardId} AND b.revision=t.storyboard_revision
          AND (t.status='ACCEPTED' OR (t.confirmed=1 AND t.status IN ('WARNING','GENERATED')))
        ORDER BY t.scene_id,t.create_time DESC,t.template_id DESC
        """)
    List<CreationTemplate> bindable(@Param("storyboardId") String storyboardId);

    /**
     * 同一任务里所有可接入的模板，不限定故事板版本。
     *
     * <p>故事板每次保存都会生成新的 storyboard_id 与修订号，按版本号绑定意味着「改一个字，
     * 整片已生成的画面全部作废」。改为带出同任务的候选，由 TemplateRegistry 逐幕比对场景内容：
     * 内容没变的继续用，变了的才回落到原场景。
     *
     * <p>风格换过就不再接入：旧模板是按旧皮肤渲染的，继续用会让用户以为换风格没生效。
     */
    @Select("""
        SELECT t.* FROM creator_creation_template t
        JOIN creator_creation_storyboard b ON b.storyboard_id=#{storyboardId}
        WHERE t.task_id=b.task_id AND t.owner_id=b.owner_id AND t.video_asset_id IS NOT NULL
          AND (t.status='ACCEPTED' OR (t.confirmed=1 AND t.status IN ('WARNING','GENERATED')))
          AND (t.style_id IS NULL OR t.style_id = COALESCE(
                (SELECT w.visual_style FROM creator_creation_workspace w
                  WHERE w.task_id=t.task_id AND w.owner_id=t.owner_id), t.style_id))
        ORDER BY t.create_time DESC, t.template_id DESC
        """)
    List<CreationTemplate> projectable(@Param("storyboardId") String storyboardId);

    @Select("SELECT revision FROM creator_creation_storyboard WHERE storyboard_id=#{storyboardId}")
    Integer boardRevision(@Param("storyboardId") String storyboardId);

    @Update("UPDATE creator_creation_template SET confirmed=1,status='ACCEPTED' WHERE template_id=#{templateId} AND status IN ('WARNING','GENERATED')")
    int confirm(@Param("templateId") String templateId);

    @Update("UPDATE creator_creation_template SET status='DISABLED' WHERE template_id=#{templateId} AND status IN ('ACCEPTED','WARNING','GENERATED')")
    int disable(@Param("templateId") String templateId);

    @Update("UPDATE creator_creation_template SET status='ACCEPTED',confirmed=1 WHERE template_id=#{templateId} AND status='DISABLED'")
    int enable(@Param("templateId") String templateId);

    /**
     * 标记这一版模板的费用来自哪条链路。新动画链路只把金额记在 animation_call，
     * 模板行不能再被当成第二份费用来源累加到任务余额里。
     */
    @Update("UPDATE creator_creation_template SET accounting_source=#{source} WHERE template_id=#{templateId}")
    int accountingSource(@Param("templateId") String templateId, @Param("source") String source);

    /**
     * 同一幕只允许一个「当前版本」。多轮生成后，没被选中的合格版本降级为 SUPERSEDED：
     * 记录与产物都留着，但不能再被投影、也不能再被确认。
     */
    @Update("""
        UPDATE creator_creation_template SET status='SUPERSEDED'
        WHERE storyboard_id=#{storyboardId} AND scene_id=#{sceneId} AND template_id<>#{keep}
          AND status IN ('ACCEPTED','WARNING','GENERATED')
        """)
    int supersede(@Param("storyboardId") String storyboardId, @Param("sceneId") String sceneId,
            @Param("keep") String keep);

    /** 同一份 HTML 之前失败过：把原记录重新打开，而不是再插一行撞唯一键。 */
    @Update("""
        UPDATE creator_creation_template SET status='GENERATING',failure_code=NULL,failure_message=NULL
        WHERE template_id=#{templateId} AND status IN ('FAILED','DISABLED')
        """)
    int reopen(@Param("templateId") String templateId);

    /**
     * 生成进程崩溃会留下没有产物的 GENERATING 行。
     * 超过恢复窗口后先标失败，再由 reopen 重新占用；只更新仍处于 GENERATING 的原行，避免覆盖并发完成。
     */
    @Update("""
        UPDATE creator_creation_template SET status='FAILED',failure_code='GENERATION_STALE',
            failure_message='生成进程中断，已超过恢复窗口'
        WHERE template_id=#{templateId} AND status='GENERATING' AND update_time < #{cutoff}
        """)
    int failStaleGenerating(@Param("templateId") String templateId,
            @Param("cutoff") java.time.LocalDateTime cutoff);

    /** Agent 的用量记在账本里；选中的版本把整轮费用与决策轮次回填，列表才能显示真实成本。 */
    @Update("""
        UPDATE creator_creation_template SET agent_rounds=#{rounds},llm_cost_cny=#{cost},
            generation_mode='AGENT'
        WHERE template_id=#{templateId}
        """)
    int recordAgentOutcome(@Param("templateId") String templateId, @Param("rounds") int rounds,
            @Param("cost") java.math.BigDecimal cost);

    /** 只在原状态仍是预期值时迁移，避免并发确认把失败记录改成可用。 */
    @Update("UPDATE creator_creation_template SET status=#{next} WHERE template_id=#{templateId} AND status=#{expected}")
    int transition(@Param("templateId") String templateId, @Param("expected") String expected,
            @Param("next") String next);

    /**
     * 模板派生的视频没有浏览器上传过程，直接登记为 READY。
     * 调用方已在事务外跑过 ffprobe 与落盘核对，这里只保存已验证的事实；
     * 它与用户上传共用同一张素材表，但幂等键带 template- 前缀，不会被当成用户素材。
     */
    @Insert("""
        INSERT INTO creator_creation_asset(asset_id,task_id,owner_id,idempotency_key,kind,file_name,content_type,
            expected_bytes,expected_sha256,bucket_name,source_key,status,source_sha256,metadata_json,objects_json)
        VALUES(#{assetId},#{taskId},#{ownerId},#{key},'VIDEO_CLIP',#{fileName},'video/mp4',
            #{bytes},#{sha256},#{bucket},#{objectKey},'READY',#{sha256},#{metadata},#{objects})
        """)
    int insertDerivedVideo(@Param("assetId") String assetId, @Param("taskId") String taskId,
            @Param("ownerId") String ownerId, @Param("key") String key, @Param("fileName") String fileName,
            @Param("bytes") long bytes, @Param("sha256") String sha256, @Param("bucket") String bucket,
            @Param("objectKey") String objectKey, @Param("metadata") String metadata,
            @Param("objects") String objects);
}
