package com.link.linkagent.creator.feedback.mapper;

import com.link.linkagent.creator.feedback.model.CreatorFeedbackClassificationResponse;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Optional;

@Mapper
public interface CreatorFeedbackClassificationMapper {
    @Insert("""
            INSERT INTO creator_feedback_classification (task_id, job_id, status, total_count)
            VALUES (#{taskId}, #{jobId}, 'QUEUED', #{totalCount})
            ON DUPLICATE KEY UPDATE job_id = #{jobId}, status = 'QUEUED',
                total_count = #{totalCount}, classified_count = 0, last_item_id = 0, lease_until = NULL,
                update_time = CURRENT_TIMESTAMP
            """)
    void enqueue(@Param("taskId") String taskId, @Param("jobId") String jobId, @Param("totalCount") int totalCount);

    @Delete("DELETE FROM creator_feedback_classification WHERE task_id = #{taskId}")
    void clear(@Param("taskId") String taskId);

    @Select("""
            SELECT job_id, status, classified_count, total_count
            FROM creator_feedback_classification WHERE task_id = #{taskId}
            """)
    Optional<CreatorFeedbackClassificationResponse> findStatus(@Param("taskId") String taskId);

    @Update("""
            UPDATE creator_feedback_classification
            SET job_id = #{jobId}, status = 'QUEUED', lease_until = NULL
            WHERE task_id = #{taskId} AND status = 'USING_RULES'
            """)
    int retry(@Param("taskId") String taskId, @Param("jobId") String jobId);

    @Select("""
            SELECT c.task_id, c.job_id, c.last_item_id, c.classified_count, c.total_count
            FROM creator_feedback_classification c
            JOIN creator_task t ON t.task_id = c.task_id AND t.is_deleted = 0
            WHERE c.status = 'QUEUED'
            ORDER BY c.update_time, c.task_id
            LIMIT 1
            """)
    Optional<Job> findNextQueued();

    @Update("""
            UPDATE creator_feedback_classification
            SET status = 'RUNNING', lease_until = DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 5 MINUTE)
            WHERE task_id = #{taskId} AND job_id = #{jobId} AND status = 'QUEUED'
            """)
    int claim(Job job);

    @Update("""
            UPDATE creator_feedback_classification
            SET status = 'USING_RULES', lease_until = NULL
            WHERE status = 'RUNNING' AND lease_until <= CURRENT_TIMESTAMP
            """)
    void expireRunning();

    @Select("""
            SELECT i.id, i.item_id, i.source_type, i.content
            FROM creator_feedback_item i
            JOIN creator_feedback_classification c ON c.task_id = i.task_id
                AND c.job_id = #{jobId} AND c.status = 'RUNNING' AND c.lease_until > CURRENT_TIMESTAMP
            JOIN creator_task t ON t.task_id = i.task_id AND t.is_deleted = 0
            WHERE i.task_id = #{taskId} AND i.id > #{afterId} AND i.is_deleted = 0 AND i.is_noise = 0
            ORDER BY i.id
            LIMIT #{limit}
            """)
    List<SourceItem> listBatch(@Param("taskId") String taskId, @Param("jobId") String jobId,
                               @Param("afterId") long afterId, @Param("limit") int limit);

    @Update("""
            UPDATE creator_feedback_classification
            SET last_item_id = #{lastItemId}, classified_count = #{classifiedCount},
                status = CASE WHEN #{classifiedCount} = total_count THEN 'COMPLETED' ELSE 'RUNNING' END,
                lease_until = CASE WHEN #{classifiedCount} = total_count THEN NULL
                                   ELSE DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 5 MINUTE) END
            WHERE task_id = #{taskId} AND job_id = #{jobId} AND status = 'RUNNING'
                AND lease_until > CURRENT_TIMESTAMP
            """)
    int recordBatch(@Param("taskId") String taskId, @Param("jobId") String jobId,
                    @Param("lastItemId") long lastItemId, @Param("classifiedCount") int classifiedCount);

    @Update("""
            UPDATE creator_feedback_classification
            SET status = 'USING_RULES', lease_until = NULL
            WHERE task_id = #{taskId} AND job_id = #{jobId} AND status = 'RUNNING'
            """)
    void useRules(Job job);

    @Update("""
            <script>
            UPDATE creator_feedback_item
            SET category = CASE item_id
                    <foreach collection="labels" item="label">WHEN #{label.itemId} THEN #{label.category}</foreach> END,
                sentiment = CASE item_id
                    <foreach collection="labels" item="label">WHEN #{label.itemId} THEN #{label.sentiment}</foreach> END,
                reason = CASE item_id
                    <foreach collection="labels" item="label">WHEN #{label.itemId} THEN #{label.reason}</foreach> END
            WHERE task_id = #{taskId} AND is_deleted = 0 AND is_noise = 0 AND item_id IN
                <foreach collection="labels" item="label" open="(" separator="," close=")">#{label.itemId}</foreach>
            </script>
            """)
    int updateLabels(@Param("taskId") String taskId, @Param("labels") List<Label> labels);

    record Job(String taskId, String jobId, long lastItemId, int classifiedCount, int totalCount) {}
    record SourceItem(long id, String itemId, String sourceType, String content) {}
    record Label(String itemId, String category, String sentiment, String reason) {}
}
