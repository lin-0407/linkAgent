package com.link.linkagent.creator.report.job;

import com.link.linkagent.creator.report.job.CreatorReviewJobResponse.Stage;
import com.link.linkagent.creator.report.job.CreatorReviewJobResponse.Status;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Mapper
public interface CreatorReviewJobMapper {
    String COLUMNS = """
            j.job_id, j.task_id, j.stage, j.request_key, j.input_key, j.input_json, j.status,
            j.result_report_id, j.error_message, j.finished_at
            """;

    @Select("SELECT " + COLUMNS + """
            FROM creator_review_job j
            WHERE j.task_id=#{taskId} AND j.is_current=1
            """)
    List<Job> listCurrent(@Param("taskId") String taskId);

    @Select("SELECT " + COLUMNS + """
            FROM creator_review_job j
            WHERE j.task_id=#{taskId} AND j.stage=#{stage} AND j.request_key=#{requestKey}
            """)
    Optional<Job> findByRequest(@Param("taskId") String taskId, @Param("stage") Stage stage,
                                @Param("requestKey") String requestKey);

    @Update("""
            UPDATE creator_review_job SET is_current=0
            WHERE task_id=#{taskId} AND stage=#{stage} AND is_current=1
            """)
    void dismiss(@Param("taskId") String taskId, @Param("stage") Stage stage);

    @Insert("""
            INSERT INTO creator_review_job (job_id, task_id, stage, request_key, input_key, input_json, status)
            VALUES (#{jobId}, #{taskId}, #{stage}, #{requestKey}, #{inputKey}, #{inputJson}, 'QUEUED')
            """)
    void enqueue(Job job);

    @Select("SELECT " + COLUMNS + """
            FROM creator_review_job j JOIN creator_task t ON t.task_id=j.task_id AND t.is_deleted=0
            WHERE j.status='QUEUED' AND j.is_current=1 ORDER BY j.id LIMIT 1
            """)
    Optional<Job> findNextQueued();

    @Update("""
            UPDATE creator_review_job
            SET status='RUNNING', lease_until=DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 45 SECOND)
            WHERE job_id=#{jobId} AND status='QUEUED' AND is_current=1
            """)
    int claim(@Param("jobId") String jobId);

    @Update("""
            UPDATE creator_review_job
            SET lease_until=DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 45 SECOND)
            WHERE job_id=#{jobId} AND status='RUNNING' AND is_current=1 AND lease_until > CURRENT_TIMESTAMP
            """)
    int renew(@Param("jobId") String jobId);

    @Select("""
            SELECT EXISTS (SELECT 1 FROM creator_review_job j
                JOIN creator_task t ON t.task_id=j.task_id AND t.is_deleted=0
                WHERE j.job_id=#{jobId} AND j.status='RUNNING' AND j.is_current=1
                  AND j.lease_until > CURRENT_TIMESTAMP)
            """)
    boolean isRunning(@Param("jobId") String jobId);

    @Update("""
            UPDATE creator_review_job
            SET status='COMPLETED', result_report_id=#{reportId}, finished_at=CURRENT_TIMESTAMP, lease_until=NULL
            WHERE job_id=#{jobId} AND status='RUNNING' AND is_current=1 AND lease_until > CURRENT_TIMESTAMP
            """)
    int complete(@Param("jobId") String jobId, @Param("reportId") String reportId);

    @Update("""
            UPDATE creator_review_job
            SET status=#{status}, error_message=#{message}, finished_at=CURRENT_TIMESTAMP, lease_until=NULL
            WHERE job_id=#{jobId} AND status='RUNNING' AND is_current=1 AND lease_until > CURRENT_TIMESTAMP
            """)
    void fail(@Param("jobId") String jobId, @Param("status") Status status, @Param("message") String message);

    @Update("""
            UPDATE creator_review_job
            SET status='FAILED', error_message='生成连接已中断，可以重新生成。',
                finished_at=CURRENT_TIMESTAMP, lease_until=NULL
            WHERE status='RUNNING' AND lease_until <= CURRENT_TIMESTAMP
            """)
    void expireRunning();

    record Job(String jobId, String taskId, Stage stage, String requestKey, String inputKey, String inputJson,
               Status status, String resultReportId, String errorMessage, LocalDateTime finishedAt) {
        CreatorReviewJobResponse response() {
            return new CreatorReviewJobResponse(jobId, stage, status, resultReportId, errorMessage, finishedAt);
        }
    }
}
