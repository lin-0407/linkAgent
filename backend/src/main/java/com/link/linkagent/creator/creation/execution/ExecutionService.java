package com.link.linkagent.creator.creation.execution;

import com.link.linkagent.creator.creation.execution.ExecutionModels.*;
import com.link.linkagent.creator.creation.aivideo.model.VideoModels;
import com.link.linkagent.creator.creation.aivideo.service.CreationVideoService;
import com.link.linkagent.creator.creation.voice.model.VoiceModels;
import com.link.linkagent.creator.creation.voice.service.CreationVoiceService;
import com.link.linkagent.creator.creation.mapper.*;
import com.link.linkagent.creator.creation.model.*;
import com.link.linkagent.creator.creation.model.CreationRuntimeModels.*;
import com.link.linkagent.creator.creation.service.*;
import com.link.linkagent.creator.creation.storyboard.mapper.StoryboardMapper;
import com.link.linkagent.creator.creation.storyboard.service.StoryboardCodec;
import com.link.linkagent.creator.media.upload.mapper.MediaUploadMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.util.*;
import static com.link.linkagent.creator.creation.storyboard.service.StoryboardCodec.conflict;

/** 用户只确认一次范围；每次子运行受理、关系登记和检查点同事务提交。 */
@Service
@Transactional
@ConditionalOnProperty(prefix="creator.media",name="enabled",havingValue="true")
public class ExecutionService {
    private static final Set<String> TERMINAL=Set.of("COMPLETED","CANCELLED");
    private static final Set<String> DRAFT_RENDER_RETRYABLE = Set.of("ENVIRONMENT_MISSING", "FONT_MISSING", "FONT_INVALID",
            "FONT_GLYPH_MISSING", "DISK_SPACE_LOW", "TIMEOUT", "ENCODING_FAILED", "RENDER_FAILED", "SAMPLE_RENDER_FAILED",
            "SAMPLE_STORAGE_UNAVAILABLE", "SAMPLE_STORAGE_INVALID", "ATTEMPTS_EXHAUSTED", "DISPATCH_FAILED");
    private final ExecutionMapper executions;
    private final ExecutionPlanner planner;
    private final MediaUploadMapper media;
    private final CreationRuntimeMapper runs;
    private final CreationRuntimeService runtime;
    private final StoryboardMapper boards;
    private final StoryboardCodec codec;
    private final CreationVoiceService voice;
    private final CreationVideoService video;
    private final AutomaticProductionPlanService automatic;
    private final CreationMediaMapper links;
    private final CreationPackageMapper packages;
    private final com.link.linkagent.creator.media.storage.ObjectStorageService storage;
    /** 模板状态只用于展示；为空或读取失败时执行视图照常返回，不把一条读查询变成硬依赖。 */
    private final com.link.linkagent.creator.creation.template.TemplateRegistry templates;
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(ExecutionService.class);
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON=new com.fasterxml.jackson.databind.ObjectMapper();
    public ExecutionService(ExecutionMapper executions,ExecutionPlanner planner,MediaUploadMapper media,
            CreationRuntimeMapper runs,CreationRuntimeService runtime,StoryboardMapper boards,StoryboardCodec codec,
            CreationVoiceService voice,CreationVideoService video,AutomaticProductionPlanService automatic,
            CreationMediaMapper links,CreationPackageMapper packages,
            com.link.linkagent.creator.media.storage.ObjectStorageService storage,
            com.link.linkagent.creator.creation.template.TemplateRegistry templates) {
        this.executions=executions;this.planner=planner;this.media=media;this.runs=runs;this.runtime=runtime;
        this.boards=boards;this.codec=codec;this.voice=voice;this.video=video;this.automatic=automatic;
        this.links=links;this.packages=packages;this.storage=storage;this.templates=templates;
    }
    public Estimate estimate(String task,String owner,EstimateInput input) {
        var estimate=planner.estimate(task,owner,input.storyboardId(),input.kind());
        if(estimate.workspaceRevision()!=input.expectedWorkspaceRevision()) throw conflict("工作区已变化，请刷新后重新估算");
        return estimate;
    }
    public View start(String task,String owner,String key,Start input) {
        codec.valid(input);lock(task,owner);
        runtime.checkConfiguration();
        if(key==null || key.isBlank() || key.length()>128) throw conflict("制作确认需要非空幂等键，最多 128 字符");
        String hash=codec.hash(input);
        var replay=executions.byKey(task,owner,key);
        if(replay.isPresent()) {
            if(!hash.equals(replay.get().requestHash())) throw conflict("同一幂等键对应不同制作确认");
            return view(replay.get());
        }
        var snapshot=runtime.snapshot(task,owner);
        if(snapshot.workspaceRevision()!=input.expectedWorkspaceRevision() || snapshot.activeRun()!=null)
            throw conflict("工作区已变化或仍有运行，请刷新后再确认");
        if(executions.list(task,owner).stream().anyMatch(e->!TERMINAL.contains(e.status())))
            throw conflict("本任务仍有未结束的制作，请先查看或取消");
        var estimate=estimate(task,owner,new EstimateInput(input.expectedWorkspaceRevision(),input.storyboardId(),input.kind()));
        if(!input.storyboardHash().equals(estimate.storyboardHash())) throw conflict("故事板已变化，请重新确认制作范围");
        if(!input.providerFingerprint().equals(estimate.providerFingerprint()))throw conflict("制作配置已变化，请重新估算并确认");
        if(!estimate.blockers().isEmpty()) throw conflict(estimate.blockers().getFirst());
        if("REVISION".equals(input.kind()))requireRevisionBase(task,owner,input.storyboardId());
        if(input.maxAdditionalCostCny().compareTo(estimate.estimatedMaxAdditionalCostCny())<0)
            throw conflict("本次限额低于完整制作估算，请调整范围或明确限额");
        if(snapshot.budget()==null || input.maxAdditionalCostCny().compareTo(snapshot.budget().remainingCny())>0)
            throw conflict("本次限额超过任务可用预算，请先调整预算");
        var publishing=boards.publishing(task,owner).map(codec::read).orElse(null);
        String id=UUID.randomUUID().toString();
        var execution=new Execution(id,task,owner,input.kind(),"ACTIVE","QUEUED",input.storyboardId(),input.storyboardId(),
                codec.write(estimate.sceneIds()),publishing==null?null:publishing.path("publishingSessionId").asText(),
                publishing==null?null:publishing.path("publishingResultId").asText(),
                media.findMediaWorkspace(task,owner).orElseThrow().currentVideoVersionId(),input.maxAdditionalCostCny(),null,
                snapshot.workspaceRevision()+1,key,hash,estimate.providerFingerprint(),null,"[]",null);
        if(runs.bump(task,owner,snapshot.workspaceRevision())!=1) throw conflict("工作区已变化，请重新确认");
        executions.insert(execution);
        return view(require(task,owner,id));
    }
    @Transactional(readOnly=true)
    public List<View> list(String task,String owner) {
        requireTask(task,owner);return executions.list(task,owner).stream().map(this::view).toList();    }
    /**
     * 删除一次制作：只回收它的产物对象并把记录从列表隐藏。
     * 费用流水、运行台账和成片版本一律保留，删除不能让已经发生的扣费变成不可追溯。
     */
    public void delete(String task,String owner,String id) {
        lock(task,owner);
        var execution=require(task,owner,id);
        if(!TERMINAL.contains(execution.status())) throw conflict("制作还在进行，请先结束本次制作再删除");
        for(var object:executions.allOutputs(id)) {
            try {storage.deleteObject(object.bucketName(),object.objectKey());}
            catch(RuntimeException error) {log.info("制作产物等待后台回收，制作={}，类型={}",id,error.getClass().getSimpleName());}
        }
        executions.discardOutputs(id);
        executions.hide(task,owner,id);
    }
    @Transactional(readOnly=true)
    public View get(String task,String owner,String id) {requireTask(task,owner);return view(require(task,owner,id));}

    @Transactional(readOnly=true)
    public String draftResumeBlocker(String task, String owner, String id, Snapshot snapshot) {
        return draftResumeBlocker(require(task, owner, id), snapshot);
    }

    private String draftResumeBlocker(Execution execution, Snapshot snapshot) {
        if (!"DRAFT".equals(execution.kind()) || !"WAITING_USER".equals(execution.status()))
            return "当前制作状态已变化，请刷新后查看。";
        boolean beforeRender = "QUEUED".equals(execution.stage()) && execution.currentRunId() == null;
        String error = execution.errorCode();
        if (error == null || (beforeRender
                ? !Set.of("MATERIALS_NEED_ATTENTION", "DISPATCH_FAILED").contains(error)
                : !"SAMPLE".equals(execution.stage()) || execution.currentRunId() == null || !DRAFT_RENDER_RETRYABLE.contains(error)))
            return "可以保留原要求，结束本次制作后调整并重做。";
        long expected = execution.expectedWorkspaceRevision() + (beforeRender ? 0 : 1);
        if (snapshot.activeRun() != null || snapshot.workspaceRevision() != expected)
            return "工作区已变化，请结束本次制作，核对要求后重新制作。";
        if (!Objects.equals(execution.providerFingerprint(), planner.fingerprint()))
            return message("PROVIDER_CONFIGURATION_CHANGED");
        var costs = executions.costs(execution.executionId());
        if (costs.unknownCny().signum() > 0 || costs.overrunCount() > 0)
            return "本版费用还需要核对，已暂停继续制作。";
        if (beforeRender) return null;

        var run = runs.run(execution.taskId(), execution.ownerId(), execution.currentRunId()).orElse(null);
        if (run == null || !"FAILED".equals(run.status()) || !"PREPARE".equals(run.kind()))
            return "原合成任务暂时无法恢复。";
        var request = codec.read(run.requestJson());
        if (!"DRAFT".equals(request.path("purpose").asText())
                || !execution.executionId().equals(request.path("executionId").asText())
                || !execution.storyboardId().equals(request.path("storyboardId").asText()))
            return "原合成任务与本版分镜不一致，请重新确认制作。";
        var approval = runs.approval(execution.taskId(), execution.ownerId(), run.approvalId()).orElse(null);
        return approval != null && "ACTIVE".equals(approval.status()) ? null : "本版合成授权已失效，请结束后重新确认制作。";
    }

    /** 继续原制作检查点，已进入合成时只重开本地运行。 */
    public View resumeDraft(String task, String owner, String id, long expectedRevision) {
        lock(task, owner);
        var execution = require(task, owner, id);
        var snapshot = runtime.snapshot(task, owner);
        if (snapshot.workspaceRevision() != expectedRevision) throw conflict("工作区已变化，请刷新后继续制作");
        String blocker = draftResumeBlocker(execution, snapshot);
        if (blocker != null) throw conflict(blocker);
        var estimate = estimate(task, owner, new EstimateInput(expectedRevision, execution.storyboardId(), "DRAFT"));
        if (!estimate.blockers().isEmpty()) throw conflict(estimate.blockers().getFirst());
        if (!estimate.sceneIds().equals(sceneIds(execution))) throw conflict("本版分镜已变化，请重新确认制作");

        String runId = execution.currentRunId();
        if (runId == null) {
            if (runs.bump(task, owner, expectedRevision) != 1) throw conflict("工作区已变化，请刷新后重试");
        } else {
            if (!estimate.voiceSceneIds().isEmpty() || !estimate.videoSceneIds().isEmpty())
                throw conflict("本版的合成素材已变化，请重新确认制作");
            runtime.resumeDraftRender(task, owner, runId, expectedRevision);
        }
        update(execution, "ACTIVE", execution.stage(), execution.storyboardId(), runId,
                runtime.snapshot(task, owner).workspaceRevision(), null);
        return view(require(task, owner, id));
    }

    public View cancel(String task,String owner,String id) {
        lock(task,owner);var e=require(task,owner,id);
        if(TERMINAL.contains(e.status()))return view(e);
        String state="CANCELLED";
        if(e.currentRunId()!=null) {
            var result=runtime.cancel(task,owner,e.currentRunId());
            if(!Set.of("COMPLETED","CANCELLED","FAILED").contains(result.status())) state="CANCEL_REQUESTED";
        }
        // 尚未收尾时保留原阶段，失联样片仍需派发样片执行器确认取消。
        update(e,state,"CANCEL_REQUESTED".equals(state)?e.stage():state,e.storyboardId(),e.currentRunId(),runtime.snapshot(task,owner).workspaceRevision(),null);
        return view(require(task,owner,id));
    }
    /** 返回需要事务外执行的动作；后台重启后再次从同一个子运行恢复。 */
    public record Work(Execution execution,String action) { }
    public Work advance(String task,String owner,String id) {
        lock(task,owner);var e=require(task,owner,id);
        if(TERMINAL.contains(e.status()) || "WAITING_USER".equals(e.status()))return null;
        if("CANCEL_REQUESTED".equals(e.status())) {
            if(e.currentRunId()==null || Set.of("COMPLETED","CANCELLED","FAILED").contains(runtime.getRun(task,owner,e.currentRunId()).status()))
                update(e,"CANCELLED","CANCELLED",e.storyboardId(),e.currentRunId(),runtime.snapshot(task,owner).workspaceRevision(),null);
            else if(cancelledSample(e))return new Work(e,"SAMPLE");
            return null;
        }
        if(!e.providerFingerprint().equals(planner.fingerprint())) {
            if(e.currentRunId()!=null)runtime.cancel(task,owner,e.currentRunId());
            waitForUser(e,"PROVIDER_CONFIGURATION_CHANGED");return null;
        }
        if(e.currentRunId()!=null) {
            var run=runtime.getRun(task,owner,e.currentRunId());
            if(Set.of("FAILED","CANCELLED").contains(run.status())) {waitForUser(e,run.errorCode()==null?"PREPARATION_FAILED":run.errorCode());return null;}
            if(!"COMPLETED".equals(run.status())) {
                if("MEDIA_BLOCKED".equals(run.stage())) {waitForUser(e,run.errorCode());return null;}
                return new Work(e,"FULL".equals(e.stage())?"ATTACH":"SAMPLE".equals(e.stage())?"SAMPLE":"WAIT");
            }
            if("FULL".equals(e.stage())) {update(e,"COMPLETED","COMPLETED",e.storyboardId(),e.currentRunId(),runtime.snapshot(task,owner).workspaceRevision(),null);return null;}
            String board;
            if("VOICE".equals(e.stage())) {
                var result=voice.view(task,owner,e.currentRunId());
                if(result.requiresUserDecision()) {waitForUser(e,"TIMING_NEEDS_DECISION");return null;}
                board=result.storyboardId();
            } else if("VIDEO".equals(e.stage())) {
                var result=video.view(task,owner,e.currentRunId());
                if(result.requiresUserDecision()) {waitForUser(e,"TIMING_NEEDS_DECISION");return null;}
                board=result.storyboardResultId();
            } else return null;
            if(board==null) {waitForUser(e,"PREPARATION_RESULT_MISSING");return null;}
            long revision=runtime.snapshot(task,owner).workspaceRevision();
            if(revision!=e.expectedWorkspaceRevision()+1) {waitForUser(e,"WORKSPACE_CHANGED");return null;}
            update(e,"ACTIVE","QUEUED",board,null,revision,null);
            e=require(task,owner,id);
        }
        var snapshot=runtime.snapshot(task,owner);
        if(snapshot.workspaceRevision()!=e.expectedWorkspaceRevision() || snapshot.activeRun()!=null) {
            waitForUser(e,"WORKSPACE_CHANGED");return null;
        }
        var estimate=planner.estimate(task,owner,e.storyboardId(),e.kind());
        if(!estimate.sceneIds().equals(sceneIds(e))) {waitForUser(e,"WORKSPACE_CHANGED");return null;}
        if(!estimate.blockers().isEmpty()) {waitForUser(e,"MATERIALS_NEED_ATTENTION");return null;}
        var costs=executions.costs(id);
        BigDecimal remaining=e.maxAdditionalCostCny().subtract(costs.occupied());
        if(costs.unknownCny().signum()>0 || costs.overrunCount()>0) {waitForUser(e,"COST_UNKNOWN");return null;}
        if(remaining.compareTo(estimate.estimatedMaxAdditionalCostCny())<0) {waitForUser(e,"LIMIT_INSUFFICIENT");return null;}
        String stage,run;
        String key="execution-"+e.executionId();
        if(!estimate.voiceSceneIds().isEmpty()) {
            stage="VOICE";run=voice.generate(task,owner,key+"-voice",e.storyboardId(),
                    new VoiceModels.Generate(snapshot.workspaceRevision(),remaining,estimate.voiceSceneIds())).runId();
        } else if(!estimate.videoSceneIds().isEmpty()) {
            stage="VIDEO";run=video.generate(task,owner,key+"-video",e.storyboardId(),
                    new VideoModels.Generate(snapshot.workspaceRevision(),remaining,"SELECTED",false,estimate.videoSceneIds())).runId();
        } else if(!Set.of("SAMPLE","DRAFT").contains(e.kind())) {
            stage="FULL";
            run=automatic.start(task,owner,key+"-full",snapshot.workspaceRevision(),
                    new AutomaticProductionRequest(e.publishingSessionId(),e.publishingResultId(),e.baseVersionId(),
                            e.storyboardId(),estimate.renderContentHash(),estimate.durationMs()),remaining).runId();
        } else {
            stage="SAMPLE";
            var request=codec.read("{}").deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode)request).put("purpose",e.kind()).put("executionId",id).put("storyboardId",e.storyboardId());
            run=runtime.startPreparation(task,owner,"PREPARE",key+"-sample",snapshot.workspaceRevision(),codec.write(request),remaining).runId();
        }
        executions.link(id,run,stage);
        update(e,"ACTIVE",stage,e.storyboardId(),run,runtime.snapshot(task,owner).workspaceRevision(),null);
        return new Work(require(task,owner,id),"FULL".equals(stage)?"ATTACH":"SAMPLE".equals(stage)?"SAMPLE":"WAIT");
    }
    public void attention(String task,String owner,String id,String code) {lock(task,owner);var e=require(task,owner,id);if("ACTIVE".equals(e.status()))waitForUser(e,code);}
    public void dispatchFailed(String task,String owner,String id){lock(task,owner);require(task,owner,id);executions.dispatchFailed(id);}
    private void requireRevisionBase(String task,String owner,String boardId) {
        String version=media.findMediaWorkspace(task,owner).orElseThrow().currentVideoVersionId();
        var link=version==null?null:links.byVersion(task,owner,version).orElse(null);
        if(link==null)throw conflict("局部修改制作需要本系统工程生成的真实基准成片");
        var base=runs.run(task,owner,link.runId()).orElseThrow();
        String source=codec.read(base.requestJson()).path("storyboardId").asText();
        String parent=boards.board(task,owner,boardId).orElseThrow().parentStoryboardId();
        for(int depth=0;parent!=null && depth<100;depth++) {
            if(source.equals(parent))return;
            parent=boards.board(task,owner,parent).orElseThrow().parentStoryboardId();
        }
        throw conflict("修改工程不继承当前基准成片，请选回对应版本后再确认");
    }
    public void completeSample(String task,String owner,String id,Run lease,String worker) {
        lock(task,owner);var e=require(task,owner,id);
        if(!"ACTIVE".equals(e.status()) || !Objects.equals(e.currentRunId(),lease.runId()) || !"SAMPLE".equals(e.stage()))
            throw conflict("样片已取消或执行权已变化");
        var names=executions.generationOutputs(id,lease.leaseGeneration()).stream().map(Output::fileName).collect(java.util.stream.Collectors.toSet());
        if(!names.equals(Set.of("video.mp4","subtitles.srt","cover.png","frame-start.png","frame-middle.png","frame-end.png","render.log","manifest.json")))
            throw conflict("样片缺少本次尝试的完整产物清单，不能标为完成");
        runtime.complete(task,owner,lease.runId(),worker,lease.leaseGeneration(),codec.write(Map.of("executionId",id,"sample","SAMPLE".equals(e.kind()),"draft","DRAFT".equals(e.kind()),"published",false)));
        executions.adopt(id,lease.leaseGeneration());
        update(e,"COMPLETED","COMPLETED",e.storyboardId(),lease.runId(),runtime.snapshot(task,owner).workspaceRevision(),null);
    }
    public Execution require(String task,String owner,String id) {requireTask(task,owner);return executions.find(task,owner,id).orElseThrow(()->conflict("制作记录不存在或不属于本任务"));}
    public List<String> sceneIds(Execution e) {var ids=new ArrayList<String>();codec.read(e.sceneIdsJson()).forEach(n->ids.add(n.asText()));return List.copyOf(ids);}
    private boolean cancelledSample(Execution e) {
        if("SAMPLE".equals(e.stage()))return true;
        if(!Set.of("SAMPLE","DRAFT").contains(e.kind()) || !"CANCEL_REQUESTED".equals(e.stage()))return false;
        // 旧记录可能已丢失阶段；只按冻结的样片用途补收尾，不能把配音或视频准备误当样片。
        return runs.run(e.taskId(),e.ownerId(),e.currentRunId())
                .map(run->e.kind().equals(codec.read(run.requestJson()).path("purpose").asText())).orElse(false);
    }
    private void waitForUser(Execution e,String code) {update(e,"WAITING_USER",e.stage(),e.storyboardId(),e.currentRunId(),e.expectedWorkspaceRevision(),code);}
    private void update(Execution e,String status,String stage,String board,String run,long revision,String error) {
        if(executions.update(e.executionId(),status,stage,board,run,revision,error)!=1)throw conflict("制作状态已变化，请刷新");
    }
    private View view(Execution e) {
        var run=e.currentRunId()==null?null:runtime.getRun(e.taskId(),e.ownerId(),e.currentRunId());
        var link=e.currentRunId()==null?null:links.find(e.currentRunId()).orElse(null);
        var pkg=e.currentRunId()==null?null:packages.find(e.currentRunId()).orElse(null);
        boolean preview=Set.of("SAMPLE","DRAFT").contains(e.kind())?!executions.outputs(e.executionId()).isEmpty():link!=null;
        var quality=quality(e.currentRunId(),e.ownerId());
        return new View(e.executionId(),e.kind(),e.status(),e.stage(),e.storyboardId(),sceneIds(e),e.maxAdditionalCostCny(),
                executions.costs(e.executionId()),run,link==null?null:link.versionId(),preview,
                pkg!=null && "READY".equals(pkg.status()) && link!=null && link.versionId().equals(pkg.versionId()),e.errorCode(),
                executionMessage(e),e.createTime(),quality.passed(),quality.issues(),
                templateStatus(e.taskId(),e.ownerId(),e.storyboardId()));
    }
    /** 与故事板卡片、模板接口同一份数据：不在这里另算一套「能不能用」。 */
    private List<SceneTemplateStatus> templateStatus(String task,String owner,String storyboardId) {
        if(templates==null || storyboardId==null)return List.of();
        try {
            // 每一幕只留一条：优先当前接入的那个，否则留最新一次尝试；历史失败不进执行视图。
            Map<String,SceneTemplateStatus> picked=new java.util.LinkedHashMap<>();
            for(var row:templates.view(task,owner,storyboardId)) {
                var status=new SceneTemplateStatus(row.sceneId(),row.status(),row.confirmed(),row.bound(),
                        row.qualityChecked(),row.qualityPassed(),row.visionChecked(),row.visionPassed());
                var existing=picked.get(row.sceneId());
                if(existing==null || (!existing.bound() && status.bound())) picked.put(row.sceneId(),status);
            }
            return List.copyOf(picked.values());
        } catch (RuntimeException error) {
            log.info("执行视图读取模板状态失败 故事板={}",storyboardId);
            return List.of();
        }
    }
    /** 质量结论随 run 落库；老执行没有这一段，按「未检查」处理而不是假定通过。 */
    private Quality quality(String runId,String owner) {
        var json=runtime.quality(runId,owner);
        if(json==null||json.isBlank())return new Quality(false,List.of());
        try {
            var node=JSON.readTree(json);
            var issues=new ArrayList<QualityIssue>();
            for(var item:node.path("issues"))
                issues.add(new QualityIssue(item.path("code").asText(),item.path("severity").asText("warn"),
                        item.path("message").asText()));
            return new Quality(node.path("passed").asBoolean(false),List.copyOf(issues));
        } catch (java.io.IOException error) {
            log.info("质量结论解析失败，运行={}",runId);
            return new Quality(false,List.of());
        }
    }
    private record Quality(boolean passed,List<QualityIssue> issues) { }

    private static String executionMessage(Execution execution) {
        String code = execution.errorCode();
        if (code != null && "DRAFT".equals(execution.kind())) {
            if ("QUEUED".equals(execution.stage())) {
                if ("MATERIALS_NEED_ATTENTION".equals(code)) return "本版的素材、字幕或渲染配置需要检查。";
                if ("DISPATCH_FAILED".equals(code)) return "本地制作暂时无法启动，请检查后端日志。";
            }
            if ("SAMPLE".equals(execution.stage())) return switch (code) {
                case "SAMPLE_STORAGE_UNAVAILABLE", "SAMPLE_STORAGE_INVALID" -> "初稿产物暂时无法保存或核验，请检查媒体存储。";
                case "ENVIRONMENT_MISSING", "FONT_MISSING", "FONT_INVALID", "FONT_GLYPH_MISSING" -> "本地渲染环境暂不可用，请检查 Python、中文字体和 FFmpeg。";
                case "DISK_SPACE_LOW" -> "合成工作目录的磁盘空间不足。";
                case "TIMEOUT" -> "本地合成超时。";
                case "ENCODING_FAILED", "RENDER_FAILED", "SAMPLE_RENDER_FAILED", "ATTEMPTS_EXHAUSTED", "DISPATCH_FAILED" -> "本地合成未完成，请检查后端日志。";
                default -> message(code);
            };
        }
        return message(code);
    }

    public static String message(String code) {
        if(code==null)return null;
        return switch(code) {
            case "WORKSPACE_CHANGED" -> "任务内容或预算已变化，本次自动推进已停止。请结束本次制作，核对内容后重新确认。";
            case "COST_UNKNOWN" -> "存在尚未核实的费用，已暂停新增付费调用。";
            case "PROVIDER_CONFIGURATION_CHANGED" -> "制作配置已变化，已停止继续调用。请结束本次制作，重新估算并确认。";
            case "LIMIT_INSUFFICIENT" -> "后续步骤的估算超过本次剩余限额，已停止。调整范围后重新确认。";
            case "TIMING_NEEDS_DECISION" -> "实际素材时长与场景不符，请查看时长建议后调整。";
            case "MATERIALS_NEED_ATTENTION" -> "素材、字幕或配置尚未就绪，请查看故事板中的具体问题。";
            case "DISPATCH_FAILED" -> "本地制作连续恢复失败，已停止自动重试。请查看后端运行日志，处理后结束本次制作并重新确认。";
            case "VOICE_TTS_REJECTED" -> "配音供应商拒绝了本次合成请求，通常是接口地址、模型或音色配置不匹配。请核对配音配置后重新确认。";
            case "VOICE_PROVIDER_NOT_CONFIGURED" -> "配音供应商的密钥或地址未配置，本次没有发出调用。请先在设置页补全配音配置。";
            case "VOICE_AUDIO_PREPARE_FAILED" -> "配音音频已生成，但规范化转码失败，本次没有写入素材。请查看后端运行日志里的 ffmpeg 原因。";
            case "VOICE_STORAGE_UNAVAILABLE" -> "配音音频已生成，但写入对象存储失败。请检查媒体存储的密钥、Bucket 与网络后重新确认。";
            case "SAMPLE_STORAGE_UNAVAILABLE" -> "连接对象存储失败（网络中断或超时），本次没有产生费用。请检查网络或配置 MEDIA_S3_PROXY 后重新确认。";
            case "TEXT_OVERFLOW" -> "画面文字超出安全区域：字幕超过 2 行或正文过长。请缩短该幕字幕/正文，或把字幕字号调小后重新确认。";
            case "VOICE_PERSIST_FAILED" -> "配音音频已生成，但素材登记落库失败，通常是运行执行权或状态已变化。请查看后端运行日志后重新确认。";
            default -> stageFallback(code);
        };
    }
    /** 子运行的错误码带阶段前缀；按前缀给出可定位原因，避免全部落到同一句通用文案。 */
    private static String stageFallback(String code) {
        if (code.startsWith("VOICE_")) return "配音准备未完成（" + code + "），已保留运行和素材。请查看步骤结果后调整或重新确认。";
        if (code.startsWith("VIDEO_")) return "视频准备未完成（" + code + "），已保留运行和素材。请查看步骤结果后调整或重新确认。";
        return "制作需要处理，已保留运行和素材。请查看步骤结果，结束本次制作后调整或重新确认。";
    }
    private void requireTask(String task,String owner) {if(media.countTaskByOwner(task,owner)!=1)throw conflict("创作任务不存在");}
    private void lock(String task,String owner) {if(media.lockMediaTask(task,owner).isEmpty())throw conflict("创作任务不存在");media.lockTaskDraftVersions(task,owner);}
}
