package com.link.linkagent.creator.creation.draft;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Optional;

@Mapper
public interface DraftScreeningMapper {
    record Source(int draftVersion, String bucketName, String objectKey, long bytes) {
    }

    record PendingCopy(String taskId, String ownerId, String versionId, String bucketName, String objectKey) {
    }

    /** 只允许复制该任务已完成初稿当前登记的 MP4。 */
    @Select("""
            SELECT d.version AS draft_version, o.bucket_name, o.object_key, o.bytes
            FROM creator_creation_draft d
            JOIN creator_creation_execution e ON e.execution_id=d.execution_id
                AND e.task_id=d.task_id AND e.owner_id=d.owner_id AND e.kind='DRAFT'
                AND e.status='COMPLETED' AND e.hidden=0
            JOIN creator_creation_execution_object o ON o.execution_id=e.execution_id
                AND o.adopted=1 AND o.deleted=0 AND o.file_name='video.mp4' AND o.content_type='video/mp4'
            WHERE d.task_id=#{taskId} AND d.owner_id=#{ownerId} AND d.draft_id=#{draftId}
                AND d.status='COMPLETED'
            ORDER BY o.generation DESC LIMIT 1
            """)
    Optional<Source> findSource(@Param("taskId") String taskId, @Param("ownerId") String ownerId,
                                @Param("draftId") String draftId);

    @Update("""
            UPDATE creator_draft_video SET status='COPYING', object_key=#{objectKey},
                update_time=CURRENT_TIMESTAMP
            WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND version_id=#{versionId}
                AND status IN ('COPYING', 'COPY_EXPIRED') AND is_deleted=0
            """)
    int resumeCopy(@Param("taskId") String taskId, @Param("ownerId") String ownerId,
                   @Param("versionId") String versionId, @Param("objectKey") String objectKey);

    @Update("""
            UPDATE creator_draft_video SET status='UPLOADED'
            WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND version_id=#{versionId}
                AND object_key=#{objectKey} AND status='COPYING' AND is_deleted=0
            """)
    int markCopied(@Param("taskId") String taskId, @Param("ownerId") String ownerId,
                   @Param("versionId") String versionId, @Param("objectKey") String objectKey);

    @Update("""
            UPDATE creator_video_version_context SET snapshot_json=JSON_SET(snapshot_json,
                '$.source', 'CREATION_DRAFT', '$.sourceDraftId', #{draftId}, '$.sourceDraftVersion', #{draftVersion})
            WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND version_id=#{versionId}
            """)
    int recordSource(@Param("taskId") String taskId, @Param("ownerId") String ownerId,
                     @Param("versionId") String versionId, @Param("draftId") String draftId,
                     @Param("draftVersion") int draftVersion);

    @Select("""
            SELECT task_id, owner_id, version_id, bucket_name, object_key
            FROM creator_draft_video WHERE status='COPY_CLEANUP'
                OR (status='COPYING' AND update_time < CURRENT_TIMESTAMP - INTERVAL 30 MINUTE)
            ORDER BY update_time LIMIT 30
            """)
    List<PendingCopy> expiredCopies();

    @Update("""
            UPDATE creator_draft_video SET status='COPY_CLEANUP', update_time=CURRENT_TIMESTAMP
            WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND version_id=#{versionId}
                AND object_key=#{objectKey} AND (status='COPY_CLEANUP'
                    OR (status='COPYING' AND update_time < CURRENT_TIMESTAMP - INTERVAL 30 MINUTE))
            """)
    int claimExpiredCopy(PendingCopy copy);

    @Update("""
            UPDATE creator_draft_video SET status='COPY_EXPIRED'
            WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND version_id=#{versionId}
                AND object_key=#{objectKey} AND status='COPY_CLEANUP'
            """)
    int expireCopy(PendingCopy copy);
}
