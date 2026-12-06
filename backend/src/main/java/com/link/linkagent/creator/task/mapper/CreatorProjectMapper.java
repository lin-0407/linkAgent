package com.link.linkagent.creator.task.mapper;

import com.link.linkagent.creator.feedback.model.CreatorFeedbackFetchJobResponse.Status;
import com.link.linkagent.creator.report.job.CreatorReviewJobResponse.Stage;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/** 项目列表只批量读取轻量状态，完整制作、试映和反馈仍由相应工作区读取。 */
@Mapper
public interface CreatorProjectMapper {

    // 成片与试映都读取明确指针。旧任务只有在没有工作区时才沿用 V1。
    String PROJECTS = """
            WITH project_facts AS (
                SELECT t.id, t.task_id, t.task_name, t.video_type, t.status,
                       t.planning_skipped, i.id IS NOT NULL AS interactive,
                       w.status AS planning_status, w.confirmed_result_id IS NOT NULL AS plan_confirmed,
                       d.status AS draft_status, d.draft_id, d.version AS draft_version,
                       EXISTS (
                           SELECT 1
                           FROM creator_creation_execution e
                           JOIN creator_creation_execution_object o ON o.execution_id=e.execution_id
                           WHERE e.execution_id=d.execution_id AND e.task_id=t.task_id
                             AND e.owner_id=t.user_id AND e.status='COMPLETED' AND e.hidden=0
                             AND o.file_name='video.mp4' AND o.adopted=1 AND o.deleted=0
                       ) AS playable,
                       u.status AS upload_status, m.status AS media_status,
                       p.status AS processing_status, p.progress_percent AS processing_percent,
                       r.status AS trial_status, r.progress_percent AS trial_percent,
                       b.binding_status, f.status AS feedback_fetch_status, j.stage AS review_stage, j.status AS review_status,
                       GREATEST(t.update_time, COALESCE(w.update_time,t.update_time),
                           COALESCE(d.update_time,t.update_time), COALESCE(u.update_time,t.update_time),
                           COALESCE(m.update_time,t.update_time), COALESCE(p.update_time,t.update_time),
                           COALESCE(r.update_time,t.update_time), COALESCE(b.update_time,t.update_time),
                           COALESCE(f.finished_at,f.create_time,t.update_time), COALESCE(j.create_time,t.update_time)
                       ) AS activity_at
                FROM creator_task t
                LEFT JOIN creator_interactive_session i ON i.task_id=t.task_id AND i.user_id=t.user_id AND i.is_deleted=0
                LEFT JOIN creator_workflow_session w ON w.id=(
                    SELECT s.id FROM creator_workflow_session s
                    WHERE s.task_id=t.task_id AND s.user_id=t.user_id AND s.stage='PRE_PUBLISH' AND s.is_deleted=0
                    ORDER BY s.id DESC LIMIT 1
                )
                LEFT JOIN creator_creation_draft d ON d.draft_id=(
                    SELECT v.draft_id FROM creator_creation_draft v
                    WHERE v.task_id=t.task_id AND v.owner_id=t.user_id
                    ORDER BY v.version DESC LIMIT 1
                )
                LEFT JOIN creator_creation_workspace c ON c.task_id=t.task_id AND c.owner_id=t.user_id AND c.is_deleted=0
                LEFT JOIN creator_draft_video m ON m.task_id=t.task_id AND m.owner_id=t.user_id AND m.is_deleted=0
                    AND m.version_id=COALESCE(c.current_video_version_id, (
                        SELECT l.version_id FROM creator_draft_video l
                        WHERE c.id IS NULL AND l.task_id=t.task_id AND l.owner_id=t.user_id
                          AND l.version_no=1 AND l.is_deleted=0
                    ))
                LEFT JOIN creator_media_upload u ON u.id=(
                    SELECT s.id FROM creator_media_upload s
                    WHERE s.task_id=t.task_id AND s.owner_id=t.user_id AND s.is_deleted=0
                      AND s.status IN ('CREATED','UPLOADING','VERIFYING')
                      AND (s.status='VERIFYING' OR s.expires_at > CURRENT_TIMESTAMP)
                    ORDER BY s.id DESC LIMIT 1
                )
                LEFT JOIN creator_media_processing_job p ON p.id=(
                    SELECT j.id FROM creator_media_processing_job j
                    WHERE j.task_id=t.task_id AND j.owner_id=t.user_id AND j.version_id=m.version_id AND j.is_deleted=0
                      AND m.status IN ('UPLOADED','PROBING','PROBE_FAILED','READY_FOR_REVIEW')
                    ORDER BY j.id DESC LIMIT 1
                )
                LEFT JOIN creator_preflight_review r ON r.review_id=m.current_review_id
                    AND r.task_id=t.task_id AND r.owner_id=t.user_id AND r.version_id=m.version_id AND r.is_deleted=0
                    AND r.processing_job_id=p.job_id AND p.status='COMPLETED'
                    AND EXISTS (
                        SELECT 1 FROM creator_preflight_step s WHERE s.review_id=r.review_id AND s.step_type='ANALYZE_VIDEO'
                    )
                LEFT JOIN creator_task_video_binding b ON b.task_id=t.task_id AND b.user_id=t.user_id AND b.is_deleted=0
                LEFT JOIN creator_feedback_fetch_job f ON f.task_id=t.task_id AND f.is_current=1
                    AND b.binding_status='BOUND' AND f.binding_id=b.binding_id AND f.bvid=b.bvid
                    AND (f.published_version_id=b.published_version_id
                        OR (f.published_version_id IS NULL AND b.published_version_id IS NULL))
                LEFT JOIN creator_review_job j ON j.id=(
                    SELECT a.id FROM creator_review_job a
                    WHERE a.task_id=t.task_id AND a.is_current=1 AND a.status IN ('QUEUED','RUNNING')
                    ORDER BY a.id DESC LIMIT 1
                )
                WHERE t.is_deleted=0
                <if test="legacyStatus != null">AND t.status=#{legacyStatus}</if>
                <if test="query != ''">
                    AND (LOCATE(LOWER(#{query}),LOWER(t.task_name)) > 0
                         OR LOCATE(LOWER(#{query}),LOWER(t.video_type)) > 0
                         OR LOCATE(LOWER(#{query}),LOWER(t.task_id)) > 0)
                </if>
            ), project_rows AS (
                SELECT project_facts.*,
                       CASE
                           WHEN status IN ('FEEDBACK_ANALYZED','COMPETITOR_ANALYZED','ANALYZED','ARCHIVED') THEN 'REPORT'
                           WHEN status='FEEDBACK_COLLECTING' OR binding_status='BOUND' THEN 'FEEDBACK'
                           WHEN status='DRAFT' AND interactive=1
                                AND draft_status IN ('PREPARING','EXECUTING','WAITING_USER','CANCEL_REQUESTED') THEN 'CREATION'
                           WHEN planning_skipped=1 OR upload_status IS NOT NULL OR media_status IS NOT NULL THEN 'SCREENING'
                           ELSE 'CREATION'
                       END AS phase
                FROM project_facts
            )
            """;

    String PHASE_FILTER = "<if test=\"phase != null\"> WHERE phase=#{phase}</if>";

    @Select("<script>" + PROJECTS + "SELECT COUNT(*) FROM project_rows" + PHASE_FILTER + "</script>")
    long countProjects(@Param("query") String query, @Param("phase") String phase,
                       @Param("legacyStatus") String legacyStatus);

    @Select("<script>" + PROJECTS + """
            SELECT task_id, task_name, video_type, status, phase, interactive, planning_status, plan_confirmed,
                   draft_status, draft_id, draft_version, playable, upload_status, media_status, processing_status,
                   processing_percent, trial_status, trial_percent, binding_status, feedback_fetch_status,
                   review_stage, review_status, activity_at
            FROM project_rows
            """ + PHASE_FILTER + """
            ORDER BY
            <choose>
                <when test="ascending">activity_at ASC, id ASC</when>
                <otherwise>activity_at DESC, id DESC</otherwise>
            </choose>
            LIMIT #{size} OFFSET #{offset}
            </script>
            """)
    List<Row> listProjects(@Param("query") String query, @Param("phase") String phase,
                           @Param("legacyStatus") String legacyStatus, @Param("ascending") boolean ascending,
                           @Param("size") int size, @Param("offset") long offset);

    record Row(String taskId, String taskName, String videoType, String status, String phase, boolean interactive,
               String planningStatus, boolean planConfirmed, String draftStatus, String draftId, Integer draftVersion,
               boolean playable, String uploadStatus, String mediaStatus, String processingStatus,
               Integer processingPercent, String trialStatus, Integer trialPercent, String bindingStatus,
               Status feedbackFetchStatus, Stage reviewStage, String reviewStatus, LocalDateTime activityAt) {
    }
}
