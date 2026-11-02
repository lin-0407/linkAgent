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
            attempts,elapsed_ms)
        VALUES(#{templateId},#{taskId},#{ownerId},#{storyboardId},#{storyboardRevision},#{sceneId},
            #{renderSpecHash},#{cacheKey},#{artifactSha256},#{kitHash},#{rendererVersion},#{styleId},#{status},
            #{videoAssetId},#{durationMs},#{frameCount},#{html},#{originalSceneJson},#{checkJson},#{qualityJson},
            #{visionJson},#{attempts},#{elapsedMs})
        """)
    int insert(CreationTemplate template);

    /** 生成结束：状态、产物素材与三份结论一次写入，避免出现「有素材但不知道过没过」的中间态。 */
    @Update("""
        UPDATE creator_creation_template SET status=#{status},video_asset_id=#{videoAssetId},
            artifact_sha256=#{artifactSha256},render_spec_hash=#{renderSpecHash},kit_hash=#{kitHash},
            renderer_version=#{rendererVersion},check_json=#{checkJson},quality_json=#{qualityJson},
            vision_json=#{visionJson},attempts=#{attempts},elapsed_ms=#{elapsedMs},
            failure_code=NULL,failure_message=NULL
        WHERE template_id=#{templateId} AND status='GENERATING'
        """)
    int finish(@Param("templateId") String templateId, @Param("status") String status,
            @Param("videoAssetId") String videoAssetId, @Param("artifactSha256") String artifactSha256,
            @Param("renderSpecHash") String renderSpecHash, @Param("kitHash") String kitHash,
            @Param("rendererVersion") String rendererVersion, @Param("checkJson") String checkJson,
            @Param("qualityJson") String qualityJson, @Param("visionJson") String visionJson,
            @Param("attempts") int attempts, @Param("elapsedMs") long elapsedMs);

    @Update("""
        UPDATE creator_creation_template SET status='FAILED',failure_code=#{code},failure_message=#{message},
            attempts=#{attempts},elapsed_ms=#{elapsedMs}
        WHERE template_id=#{templateId} AND status='GENERATING'
        """)
    int fail(@Param("templateId") String templateId, @Param("code") String code,
            @Param("message") String message, @Param("attempts") int attempts,
            @Param("elapsedMs") long elapsedMs);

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

    @Select("SELECT revision FROM creator_creation_storyboard WHERE storyboard_id=#{storyboardId}")
    Integer boardRevision(@Param("storyboardId") String storyboardId);

    @Update("UPDATE creator_creation_template SET confirmed=1,status='ACCEPTED' WHERE template_id=#{templateId} AND status IN ('WARNING','GENERATED')")
    int confirm(@Param("templateId") String templateId);

    @Update("UPDATE creator_creation_template SET status='DISABLED' WHERE template_id=#{templateId} AND status IN ('ACCEPTED','WARNING','GENERATED')")
    int disable(@Param("templateId") String templateId);

    @Update("UPDATE creator_creation_template SET status='ACCEPTED',confirmed=1 WHERE template_id=#{templateId} AND status='DISABLED'")
    int enable(@Param("templateId") String templateId);

    /** 同一份 HTML 之前失败过：把原记录重新打开，而不是再插一行撞唯一键。 */
    @Update("""
        UPDATE creator_creation_template SET status='GENERATING',failure_code=NULL,failure_message=NULL
        WHERE template_id=#{templateId} AND status IN ('FAILED','DISABLED')
        """)
    int reopen(@Param("templateId") String templateId);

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
