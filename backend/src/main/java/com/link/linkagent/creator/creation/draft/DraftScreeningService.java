package com.link.linkagent.creator.creation.draft;

import com.link.linkagent.creator.creation.mapper.CreationWorkspaceMapper;
import com.link.linkagent.creator.creation.model.CreationWorkspaceRecord;
import com.link.linkagent.creator.media.config.CreatorMediaProperties;
import com.link.linkagent.creator.media.storage.MediaStorageException;
import com.link.linkagent.creator.media.storage.ObjectStorageService;
import com.link.linkagent.creator.media.storage.StoredObjectMetadata;
import com.link.linkagent.creator.media.upload.mapper.MediaUploadMapper;
import com.link.linkagent.creator.media.upload.model.DraftVideoRecord;
import com.link.linkagent.creator.task.mapper.CreatorTaskMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
public class DraftScreeningService {
    private static final Logger log = LoggerFactory.getLogger(DraftScreeningService.class);
    private static final String VIDEO_MP4 = "video/mp4";
    private static final Duration OBJECT_CHECK_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration COPY_TIMEOUT = Duration.ofSeconds(60);
    private static final Set<String> REGISTERED = Set.of("UPLOADED", "PROBING", "READY_FOR_REVIEW", "PROBE_FAILED");

    private final DraftScreeningMapper copies;
    private final MediaUploadMapper media;
    private final CreationWorkspaceMapper work;
    private final CreatorTaskMapper tasks;
    private final CreatorMediaProperties mediaProperties;
    private final ObjectStorageService storage;
    private final TransactionTemplate transactions;
    private final Set<Workspace> copying = ConcurrentHashMap.newKeySet();

    public DraftScreeningService(DraftScreeningMapper copies, MediaUploadMapper media, CreationWorkspaceMapper work,
                                 CreatorTaskMapper tasks, CreatorMediaProperties mediaProperties,
                                 ObjectStorageService storage, PlatformTransactionManager transactionManager) {
        this.copies = copies;
        this.media = media;
        this.work = work;
        this.tasks = tasks;
        this.mediaProperties = mediaProperties;
        this.storage = storage;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    public record ScreeningVersion(String versionId, String versionName) {
    }

    private record Workspace(String taskId, String ownerId) {
    }

    private record Reservation(DraftVideoRecord version, DraftScreeningMapper.Source source) {
    }

    public ScreeningVersion sendToScreening(String taskId, String ownerId, String draftId, long expectedRevision) {
        var workspace = new Workspace(taskId, ownerId);
        if (!copying.add(workspace)) throw conflict("这个项目正在准备试映视频，请稍后重试");
        try {
            // 同一初稿和工作区修订的重试会找回原版本。已完成的旧请求重放时也不切换当前版本。
            String versionId = UUID.nameUUIDFromBytes(
                    ("draft-screening:" + ownerId + ":" + taskId + ":" + draftId + ":" + expectedRevision)
                            .getBytes(StandardCharsets.UTF_8)).toString();
            Reservation reserved = Objects.requireNonNull(transactions.execute(
                    status -> reserve(workspace, draftId, versionId, expectedRevision)));
            if (reserved.source() != null) {
                copyVideo(reserved);
                transactions.executeWithoutResult(status -> activate(workspace, draftId, expectedRevision, reserved));
            }
            return new ScreeningVersion(reserved.version().versionId(), reserved.version().versionName());
        } finally {
            copying.remove(workspace);
        }
    }

    private Reservation reserve(Workspace scope, String draftId, String versionId, long expectedRevision) {
        lockTask(scope);
        var previous = media.findDraftVideoByVersion(scope.taskId(), scope.ownerId(), versionId).orElse(null);
        if (registered(previous)) return new Reservation(previous, null);
        if (media.findCurrentScreeningDraftId(scope.taskId(), scope.ownerId()).filter(draftId::equals).isPresent()) {
            // 工作区修订可能已变化。同一初稿已在试映时保留现有媒体和处理结果。
            return new Reservation(media.findDraftVideo(scope.taskId(), scope.ownerId()).orElseThrow(), null);
        }

        var workspace = requireWritableWorkspace(scope, expectedRevision);
        var source = requireSource(scope, draftId);
        if (previous != null) {
            if (!Set.of("COPYING", "COPY_EXPIRED").contains(previous.status())) {
                throw conflict("之前的试映副本正在清理，请稍后重试");
            }
            if (!source.bucketName().equals(previous.bucketName()) || source.bytes() != previous.fileSize()) {
                throw conflict("初稿文件已变化，请刷新项目后重试");
            }
            String target = "COPY_EXPIRED".equals(previous.status()) ? copyKey(scope, versionId) : previous.objectKey();
            if (copies.resumeCopy(scope.taskId(), scope.ownerId(), versionId, target) != 1) {
                throw conflict("试映副本状态已变化，请重试");
            }
            var renewed = media.findDraftVideoByVersion(scope.taskId(), scope.ownerId(), versionId).orElseThrow();
            return new Reservation(renewed, source);
        }
        if (workspace.nextVersionNo() == Integer.MAX_VALUE) throw conflict("成片版本序号已达到上限");
        var reserved = new DraftVideoRecord(null, versionId, scope.taskId(), scope.ownerId(),
                workspace.nextVersionNo(), "初稿 V" + source.draftVersion(), "LinkAgent-V" + source.draftVersion() + ".mp4",
                source.bucketName(), copyKey(scope, versionId), VIDEO_MP4, source.bytes(),
                null, null, null, null, null, null, null, null, "COPYING", null, null, null);
        // 先登记不可见的候选再发起复制，进程结束后仍能找到待恢复或待回收的对象。
        if (media.advanceMediaVersion(scope.taskId(), scope.ownerId(), workspace.nextVersionNo()) != 1
                || media.insertDraftVideo(reserved) != 1) {
            throw conflict("试映版本分配失败，请重试");
        }
        return new Reservation(reserved, source);
    }

    private void activate(Workspace scope, String draftId, long expectedRevision, Reservation reserved) {
        lockTask(scope);
        String versionId = reserved.version().versionId();
        if (registered(media.findDraftVideoByVersion(scope.taskId(), scope.ownerId(), versionId).orElse(null))) return;
        requireWritableWorkspace(scope, expectedRevision);
        var source = requireSource(scope, draftId);
        if (!source.equals(reserved.source())) throw conflict("初稿文件已变化，请重新选择");

        // 复制成功后才和正式媒体版本一起保存跳过策划的决定。
        if (media.countPlanningSkippedTask(scope.taskId(), scope.ownerId()) == 0
                && tasks.markPlanningSkipped(scope.taskId()) != 1) {
            throw conflict("项目已确认发布方案，请从制作蓝图继续");
        }
        if (copies.markCopied(scope.taskId(), scope.ownerId(), versionId, reserved.version().objectKey()) != 1
                || media.captureUploadVersionContext(scope.taskId(), scope.ownerId(), versionId) != 1
                || copies.recordSource(scope.taskId(), scope.ownerId(), versionId, draftId, source.draftVersion()) != 1
                || media.activateUploadedVersion(scope.taskId(), scope.ownerId(), versionId, expectedRevision) != 1) {
            throw conflict("当前成片已变化，请刷新后重试");
        }
    }

    private void copyVideo(Reservation reserved) {
        var source = reserved.source();
        String targetKey = reserved.version().objectKey();
        try {
            var metadata = storage.headObject(source.bucketName(), source.objectKey(), OBJECT_CHECK_TIMEOUT);
            if (!validVideo(metadata, source.bytes()) || metadata.etag() == null || metadata.etag().isBlank()) {
                throw conflict("初稿文件与制作记录不一致，请重新制作");
            }
            try {
                storage.copyObject(source.bucketName(), source.objectKey(), metadata.etag(), targetKey, COPY_TIMEOUT);
            } catch (MediaStorageException exception) {
                // 拷贝可能已成功但客户端未收到响应。目标路径仅对应这个初稿的这次选择。
                if (!confirmedCopy(source, targetKey)) throw exception;
                return;
            }
            if (!confirmedCopy(source, targetKey)) {
                throw new MediaStorageException("试映视频的存储校验尚未完成", null);
            }
        } catch (MediaStorageException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "暂时无法确认试映视频已准备好，可以重试。");
        }
    }

    private boolean confirmedCopy(DraftScreeningMapper.Source source, String targetKey) {
        try {
            return validVideo(storage.headObject(source.bucketName(), targetKey, OBJECT_CHECK_TIMEOUT), source.bytes());
        } catch (MediaStorageException exception) {
            return false;
        }
    }

    private boolean validVideo(StoredObjectMetadata object, long bytes) {
        return bytes == object.contentLength() && VIDEO_MP4.equalsIgnoreCase(object.contentType());
    }

    private DraftScreeningMapper.Source requireSource(Workspace scope, String draftId) {
        var source = copies.findSource(scope.taskId(), scope.ownerId(), draftId)
                .orElseThrow(() -> conflict("这版初稿还没有可用于试映的视频"));
        if (source.bytes() <= 0 || source.bytes() > mediaProperties.getMaxFileBytes()) {
            throw conflict("这版初稿超出可试映文件大小范围");
        }
        return source;
    }

    private CreationWorkspaceRecord requireWritableWorkspace(Workspace scope, long expectedRevision) {
        if (media.countPublishingFacts(scope.taskId(), scope.ownerId()) > 0) {
            throw conflict("项目已关联发布视频，请为新的成片创建项目");
        }
        if (work.countActiveWork(scope.taskId(), scope.ownerId()) > 0
                || media.findDraftVideo(scope.taskId(), scope.ownerId()).filter(video -> "PROBING".equals(video.status())).isPresent()) {
            throw conflict("请先完成当前制作或媒体操作，再将初稿送去试映");
        }
        var workspace = media.findMediaWorkspace(scope.taskId(), scope.ownerId())
                .orElseThrow(() -> conflict("制作工作区不存在"));
        if (workspace.workspaceRevision() != expectedRevision) throw conflict("项目状态已变化，请刷新后重试");
        if (tasks.findTaskByTaskId(scope.taskId()).filter(task -> "DRAFT".equals(task.getStatus())).isEmpty()) {
            throw conflict("项目已确认发布方案，请从制作蓝图继续");
        }
        return workspace;
    }

    private void lockTask(Workspace scope) {
        media.lockMediaTask(scope.taskId(), scope.ownerId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "创作任务不存在"));
    }

    private boolean registered(DraftVideoRecord version) {
        if (version == null || !REGISTERED.contains(version.status())) return false;
        if (version.mediaDeletedAt() != null) throw conflict("这次试映的媒体已删除，请刷新项目");
        return true;
    }

    private String copyKey(Workspace scope, String versionId) {
        return "users/" + scope.ownerId() + "/tasks/" + scope.taskId() + "/versions/" + versionId
                + "/draft-intake/" + UUID.randomUUID() + "/source.mp4";
    }

    /** 只清理从未登记为可用媒体的试映副本。已采纳版本仍由用户主动管理。 */
    @Scheduled(fixedDelay = 300_000, initialDelay = 300_000)
    public void cleanExpiredCopies() {
        for (var candidate : copies.expiredCopies()) {
            var scope = new Workspace(candidate.taskId(), candidate.ownerId());
            if (!copying.add(scope)) continue;
            try {
                if (copies.claimExpiredCopy(candidate) != 1) continue;
                storage.deleteObject(candidate.bucketName(), candidate.objectKey());
                copies.expireCopy(candidate);
            } catch (RuntimeException exception) {
                log.info("未使用的试映副本等待清理，版本={}，错误类型={}",
                        candidate.versionId(), exception.getClass().getSimpleName());
            } finally {
                copying.remove(scope);
            }
        }
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
