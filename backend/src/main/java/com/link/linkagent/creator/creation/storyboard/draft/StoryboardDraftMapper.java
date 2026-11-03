package com.link.linkagent.creator.creation.storyboard.draft;

import org.apache.ibatis.annotations.*;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 逐幕草稿：生成一幕就落库一幕。
 *
 * <p>为什么不用内存里的列表：故事板准备可能跑十几分钟，进程重启、租约被回收、
 * 用户取消都会让内存丢失。草稿落库后，同一个运行可以跳过已完成幕继续，
 * 已花的钱不会因为一次重启全部作废。
 */
@Mapper
public interface StoryboardDraftMapper {

    record Draft(String runId, String taskId, String ownerId, String briefId, int sceneIndex, String sceneId,
            String status, String documentJson, int attempts, String errorCode,
            LocalDateTime createTime, LocalDateTime updateTime) { }

    @Select("""
        SELECT run_id,task_id,owner_id,brief_id,scene_index,scene_id,status,document_json,attempts,error_code,
               create_time,update_time
        FROM creator_creation_storyboard_draft WHERE run_id=#{runId} AND scene_id=#{sceneId}
        """)
    Optional<Draft> find(@Param("runId") String runId, @Param("sceneId") String sceneId);

    @Select("""
        SELECT run_id,task_id,owner_id,brief_id,scene_index,scene_id,status,document_json,attempts,error_code,
               create_time,update_time
        FROM creator_creation_storyboard_draft WHERE run_id=#{runId} ORDER BY scene_index
        """)
    List<Draft> byRun(@Param("runId") String runId);

    @Insert("""
        INSERT INTO creator_creation_storyboard_draft
            (run_id,task_id,owner_id,brief_id,scene_index,scene_id,status,document_json,attempts,error_code)
        VALUES
            (#{runId},#{taskId},#{ownerId},#{briefId},#{sceneIndex},#{sceneId},#{status},#{documentJson},
             #{attempts},#{errorCode})
        ON DUPLICATE KEY UPDATE
            scene_index=VALUES(scene_index),status=VALUES(status),document_json=VALUES(document_json),
            attempts=VALUES(attempts),error_code=VALUES(error_code)
        """)
    int upsert(Draft draft);

    @Delete("DELETE FROM creator_creation_storyboard_draft WHERE run_id=#{runId}")
    int clear(@Param("runId") String runId);
}
