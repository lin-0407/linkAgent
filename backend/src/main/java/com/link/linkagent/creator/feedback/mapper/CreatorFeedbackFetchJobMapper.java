package com.link.linkagent.creator.feedback.mapper;

import com.link.linkagent.creator.feedback.model.CreatorFeedbackFetchJobResponse.Status;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.Optional;

@Mapper
public interface CreatorFeedbackFetchJobMapper {
    String COLUMNS = """
            j.job_id, j.task_id, j.request_key, j.bvid, j.binding_id, j.published_version_id,
            j.request_json, j.status, j.result_json, j.error_message, j.finished_at
            """;

    @Select("SELECT " + COLUMNS + """
            FROM creator_feedback_fetch_job j
            WHERE j.task_id = #{taskId} AND j.is_current = 1 ORDER BY j.id DESC LIMIT 1
            """)
    Optional<Job> findCurrent(@Param("taskId") String taskId);

    @Select("SELECT " + COLUMNS + """
            FROM creator_feedback_fetch_job j
            WHERE j.task_id = #{taskId} AND j.request_key = #{requestKey}
            """)
    Optional<Job> findByRequest(@Param("taskId") String taskId, @Param("requestKey") String requestKey);

    @Select("SELECT " + COLUMNS + """
            FROM creator_feedback_fetch_job j
            WHERE j.task_id = #{taskId} AND j.job_id = #{jobId}
            """)
    Optional<Job> findById(@Param("taskId") String taskId, @Param("jobId") String jobId);

    @Update("""
            UPDATE creator_feedback_fetch_job
            SET is_current = 0,
                finished_at = CASE WHEN status IN ('QUEUED', 'RUNNING', 'IMPORTING') THEN CURRENT_TIMESTAMP ELSE finished_at END,
                status = CASE WHEN status IN ('QUEUED', 'RUNNING', 'IMPORTING') THEN 'CANCELED' ELSE status END,
                lease_until = NULL
            WHERE task_id = #{taskId} AND is_current = 1
            """)
    void dismissCurrent(@Param("taskId") String taskId);

    @Insert("""
            INSERT INTO creator_feedback_fetch_job
                (job_id, task_id, request_key, bvid, binding_id, published_version_id, request_json, status)
            VALUES (#{jobId}, #{taskId}, #{requestKey}, #{bvid}, #{bindingId}, #{publishedVersionId}, #{requestJson}, 'QUEUED')
            """)
    void enqueue(Job job);

    @Select("SELECT " + COLUMNS + """
            FROM creator_feedback_fetch_job j
            JOIN creator_task t ON t.task_id = j.task_id AND t.is_deleted = 0
            WHERE j.status = 'QUEUED' AND j.is_current = 1 ORDER BY j.id LIMIT 1
            """)
    Optional<Job> findNextQueued();

    @Update("""
            UPDATE creator_feedback_fetch_job
            SET status = 'RUNNING', lease_until = DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 4 MINUTE)
            WHERE job_id = #{jobId} AND status = 'QUEUED' AND is_current = 1
            """)
    int claim(@Param("jobId") String jobId);

    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM creator_feedback_fetch_job j
                JOIN creator_task t ON t.task_id = j.task_id AND t.is_deleted = 0
                WHERE j.job_id = #{jobId} AND j.is_current = 1
                    AND j.status IN ('RUNNING', 'IMPORTING') AND j.lease_until > CURRENT_TIMESTAMP
            )
            """)
    boolean isRunning(@Param("jobId") String jobId);

    @Update("""
            UPDATE creator_feedback_fetch_job SET status = 'IMPORTING'
            WHERE job_id = #{jobId} AND status = 'RUNNING' AND is_current = 1 AND lease_until > CURRENT_TIMESTAMP
            """)
    int beginImport(@Param("jobId") String jobId);

    @Update("""
            UPDATE creator_feedback_fetch_job
            SET status = 'COMPLETED', result_json = #{resultJson}, finished_at = CURRENT_TIMESTAMP, lease_until = NULL
            WHERE job_id = #{jobId} AND status = 'IMPORTING' AND is_current = 1 AND lease_until > CURRENT_TIMESTAMP
            """)
    int complete(@Param("jobId") String jobId, @Param("resultJson") String resultJson);

    @Update("""
            UPDATE creator_feedback_fetch_job
            SET status = 'CANCELED', finished_at = CURRENT_TIMESTAMP, lease_until = NULL
            WHERE task_id = #{taskId} AND job_id = #{jobId} AND is_current = 1
                AND status IN ('QUEUED', 'RUNNING', 'IMPORTING')
            """)
    void cancel(@Param("taskId") String taskId, @Param("jobId") String jobId);

    @Update("""
            UPDATE creator_feedback_fetch_job
            SET status = 'FAILED', error_message = #{errorMessage}, finished_at = CURRENT_TIMESTAMP, lease_until = NULL
            WHERE job_id = #{jobId} AND is_current = 1 AND status IN ('RUNNING', 'IMPORTING')
                AND lease_until > CURRENT_TIMESTAMP
            """)
    void fail(@Param("jobId") String jobId, @Param("errorMessage") String errorMessage);

    @Update("""
            UPDATE creator_feedback_fetch_job
            SET status = 'FAILED', error_message = '读取中断，可以重新读取。', finished_at = CURRENT_TIMESTAMP, lease_until = NULL
            WHERE status IN ('RUNNING', 'IMPORTING') AND lease_until <= CURRENT_TIMESTAMP
            """)
    void expireRunning();

    record Job(String jobId, String taskId, String requestKey, String bvid, String bindingId,
               String publishedVersionId, String requestJson, Status status, String resultJson,
               String errorMessage, LocalDateTime finishedAt) {}
}
