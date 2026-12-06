package com.link.linkagent.creator.creation.mapper;

import com.link.linkagent.creator.creation.model.CreationRuntimeModels.*;
import org.apache.ibatis.annotations.*;
import java.math.BigDecimal;
import java.util.Optional;

@Mapper
public interface CreationRuntimeMapper {
    String RUN_COLUMNS = "run_id, task_id, owner_id, kind, status, stage, parent_run_id, approval_id, authorization_limit_cny, input_fingerprint, request_json, idempotency_key, request_hash, run_revision, lease_owner, lease_generation, lease_expires_at, dependency_id, attempt_count, result_json, error_code, started_at, completed_at, create_time";
    String CHARGE_COLUMNS = "entry_id, charge_key, task_id, owner_id, run_id, approval_id, lease_generation, capability, reserved_cny, known_cost_cny, status, settlement_kind, evidence_ref, price_snapshot_json, sent_at";
    String TOTALS = """
            SELECT COALESCE(SUM(IF(status='SETTLED', known_cost_cny, 0)), 0) AS known_cny,
                COALESCE(SUM(IF(status='RESERVED', reserved_cny, 0)), 0) AS reserved_cny,
                COALESCE(SUM(IF(status='UNKNOWN', reserved_cny, 0)), 0) AS unknown_cny,
                COALESCE(SUM(IF(status='SETTLED' AND known_cost_cny > reserved_cny, 1, 0)), 0) AS overrun_count
            FROM creator_creation_cost_entry WHERE task_id=#{taskId} AND owner_id=#{ownerId}
            """;

    @Select("SELECT task_id, owner_id, workspace_revision, active_run_id, budget_limit_cny, budget_init_key, budget_init_hash, subtitle_size, visual_style, visual_style_prompt, visual_accent, visual_radius, visual_grid FROM creator_creation_workspace WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND is_deleted=0")
    Optional<Workspace> workspace(@Param("taskId") String taskId, @Param("ownerId") String ownerId);

    /** 画面风格是渲染设置：改风格不进简报版本，只让旧模板失效。 */
    @Update("UPDATE creator_creation_workspace SET visual_style=#{style}, visual_style_prompt=#{prompt}, visual_accent=#{accent}, visual_radius=#{radius}, visual_grid=#{grid}, workspace_revision=workspace_revision+1 WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND workspace_revision=#{revision} AND is_deleted=0")
    int visualStyle(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("style") String style,
            @Param("prompt") String prompt, @Param("accent") String accent, @Param("radius") Integer radius,
            @Param("grid") BigDecimal grid, @Param("revision") long revision);

    /** 字幕字号属于渲染设置，改它只动工作区，不产生新的简报版本。 */
    @Update("UPDATE creator_creation_workspace SET subtitle_size=#{size}, workspace_revision=workspace_revision+1 WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND workspace_revision=#{revision} AND is_deleted=0")
    int subtitleSize(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("size") int size,
            @Param("revision") long revision);

    @Update("UPDATE creator_creation_workspace SET budget_limit_cny=#{amount}, budget_init_key=#{key}, budget_init_hash=#{hash}, workspace_revision=workspace_revision+1 WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND budget_limit_cny IS NULL AND workspace_revision=#{revision} AND is_deleted=0")
    int initialize(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("amount") BigDecimal amount,
                   @Param("key") String key, @Param("hash") String hash, @Param("revision") long revision);

    @Update("UPDATE creator_creation_workspace SET budget_limit_cny=#{amount}, workspace_revision=workspace_revision+1 WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND workspace_revision=#{revision} AND is_deleted=0")
    int budget(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("amount") BigDecimal amount, @Param("revision") long revision);

    @Update("UPDATE creator_creation_workspace SET workspace_revision=workspace_revision+1 WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND workspace_revision=#{revision} AND is_deleted=0")
    int bump(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("revision") long revision);

    @Update("UPDATE creator_creation_workspace SET active_run_id=#{runId}, workspace_revision=workspace_revision+1 WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND active_run_id IS NULL AND workspace_revision=#{revision} AND is_deleted=0")
    int activate(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("runId") String runId, @Param("revision") long revision);

    @Update("UPDATE creator_creation_workspace SET active_run_id=NULL, workspace_revision=workspace_revision+1 WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND active_run_id=#{runId} AND is_deleted=0")
    int deactivate(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("runId") String runId);

    @Select("SELECT * FROM creator_creation_approval WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND idempotency_key=#{key}")
    Optional<Approval> approvalByKey(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("key") String key);
    @Select("SELECT * FROM creator_creation_approval WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND approval_id=#{approvalId}")
    Optional<Approval> approval(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("approvalId") String approvalId);
    @Insert("INSERT INTO creator_creation_approval (approval_id, task_id, owner_id, approval_kind, input_fingerprint, max_additional_cost_cny, idempotency_key, request_hash) VALUES (#{approvalId}, #{taskId}, #{ownerId}, #{approvalKind}, #{inputFingerprint}, #{maxAdditionalCostCny}, #{idempotencyKey}, #{requestHash})")
    int insertApproval(Approval approval);
    @Update("UPDATE creator_creation_approval SET status='REVOKED' WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND approval_id=#{approvalId} AND status='ACTIVE'")
    int revoke(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("approvalId") String approvalId);

    @Select("SELECT " + RUN_COLUMNS + " FROM creator_creation_run WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND run_id=#{runId}")
    Optional<Run> run(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("runId") String runId);
    @Select("SELECT " + RUN_COLUMNS + " FROM creator_creation_run WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND idempotency_key=#{key}")
    Optional<Run> runByKey(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("key") String key);
    @Insert("""
            INSERT INTO creator_creation_run (run_id, task_id, owner_id, kind, parent_run_id, approval_id,
                authorization_limit_cny, input_fingerprint, request_json, idempotency_key, request_hash)
            VALUES (#{runId}, #{taskId}, #{ownerId}, #{kind}, #{parentRunId}, #{approvalId},
                #{authorizationLimitCny}, #{inputFingerprint}, #{requestJson}, #{idempotencyKey}, #{requestHash})
            """)
    int insertRun(Run run);

    @Update("""
            UPDATE creator_creation_run SET status=IF(status='CANCEL_REQUESTED','CANCEL_REQUESTED','RUNNING'),
                stage=IF(status='CANCEL_REQUESTED','CANCEL_REQUESTED','RUNNING'), lease_owner=#{worker},
                lease_generation=lease_generation+1, lease_expires_at=TIMESTAMPADD(SECOND,#{seconds},CURRENT_TIMESTAMP(6)),
                run_revision=run_revision+1, attempt_count=attempt_count+1, started_at=COALESCE(started_at,CURRENT_TIMESTAMP(6))
            WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND run_id=#{runId}
                AND (status='QUEUED' OR (status IN ('RUNNING','CANCEL_REQUESTED')
                    AND (lease_expires_at IS NULL OR lease_expires_at <= CURRENT_TIMESTAMP(6))))
            """)
    int claim(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("runId") String runId,
              @Param("worker") String worker, @Param("seconds") int seconds);

    @Select("SELECT COUNT(*) FROM creator_creation_run WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND run_id=#{runId} AND status=#{state} AND lease_owner=#{worker} AND lease_generation=#{generation} AND lease_expires_at>CURRENT_TIMESTAMP(6)")
    int liveLease(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("runId") String runId,
                  @Param("worker") String worker, @Param("generation") long generation, @Param("state") String state);
    @Update("UPDATE creator_creation_run SET lease_expires_at=TIMESTAMPADD(SECOND,#{seconds},CURRENT_TIMESTAMP(6)) WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND run_id=#{runId} AND status IN ('RUNNING','CANCEL_REQUESTED') AND lease_owner=#{worker} AND lease_generation=#{generation} AND lease_expires_at>CURRENT_TIMESTAMP(6)")
    int heartbeat(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("runId") String runId,
                  @Param("worker") String worker, @Param("generation") long generation, @Param("seconds") int seconds);
    @Update("""
            UPDATE creator_creation_run SET status=#{state}, stage=#{state}, dependency_id=#{dependency},
                lease_owner=NULL, lease_expires_at=NULL, run_revision=run_revision+1,
                completed_at=IF(#{state}='WAITING_DEPENDENCY',NULL,CURRENT_TIMESTAMP(6)),
                result_json=#{result}, error_code=#{error}
            WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND run_id=#{runId}
                AND status=#{expectedState} AND lease_owner=#{worker} AND lease_generation=#{generation}
                AND lease_expires_at>CURRENT_TIMESTAMP(6)
            """)
    int finish(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("runId") String runId,
               @Param("worker") String worker, @Param("generation") long generation, @Param("expectedState") String expectedState,
               @Param("state") String state, @Param("dependency") String dependency, @Param("result") String result, @Param("error") String error);
    @Update("UPDATE creator_creation_run SET status=IF(status='QUEUED','CANCELLED','CANCEL_REQUESTED'), stage=status, completed_at=IF(status='CANCELLED',CURRENT_TIMESTAMP(6),NULL), run_revision=run_revision+1 WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND run_id=#{runId} AND status IN ('QUEUED','RUNNING','WAITING_DEPENDENCY')")
    int cancel(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("runId") String runId);
    @Update("UPDATE creator_creation_run SET status='QUEUED', stage='QUEUED', dependency_id=NULL, run_revision=run_revision+1 WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND run_id=#{runId} AND status='WAITING_DEPENDENCY' AND run_revision=#{revision}")
    int wake(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("runId") String runId, @Param("revision") long revision);

    /**
     * 只允许失败/取消的故事板准备原地重开：沿用 run_id 才能继续读已落库的逐幕草稿和 Agent 大纲，
     * 同时继续使用原授权，不能借恢复扩大预算。
     */
    @Update("""
            UPDATE creator_creation_run SET status='QUEUED', stage='QUEUED', lease_owner=NULL,
                lease_expires_at=NULL, completed_at=NULL, error_code=NULL, run_revision=run_revision+1
            WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND run_id=#{runId}
                AND kind='PREPARE' AND status IN ('FAILED','CANCELLED')
            """)
    int resumeFailedPreparation(@Param("taskId") String taskId, @Param("ownerId") String ownerId,
            @Param("runId") String runId);

    // 手动重试重新计算自动恢复次数，租约代数仍递增，避免与上次计划上传的对象冲突。
    @Update("""
            UPDATE creator_creation_run SET status='QUEUED', stage='QUEUED', lease_owner=NULL,
                lease_expires_at=NULL, completed_at=NULL, error_code=NULL, quality_json=NULL,
                attempt_count=0, run_revision=run_revision+1
            WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND run_id=#{runId}
                AND kind='PREPARE' AND status='FAILED'
            """)
    int resumeFailedDraftRender(@Param("taskId") String taskId, @Param("ownerId") String ownerId,
            @Param("runId") String runId);

    @Select(TOTALS)
    Totals totals(@Param("taskId") String taskId, @Param("ownerId") String ownerId);

    /**
     * 单幕动画已经花掉的模型费用，供预算展示与预算下限校验使用。
     *
     * <p>三条来源不能重复也不能漏：
     * <ul>
     *   <li>Agent 运行行：每轮都会累加，包含「跑完但没有可用版本」的失败——模板行里没有这笔钱；</li>
     *   <li>固定循环与重渲的模板行：没有运行行，费用只落在 llm_cost_cny 上；AGENT 行与运行行是同一笔钱，排除；</li>
     *   <li>整片动画调用账本：新链路的钱只记在 animation_call，模板行显式标 ANIMATION_CALL 后不再重复计入。</li>
     * </ul>
     */
    @Select("""
            SELECT COALESCE((SELECT SUM(cost_cny) FROM creator_creation_agent_run
                             WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND subject_type='TEMPLATE'),0)
                 + COALESCE((SELECT SUM(llm_cost_cny) FROM creator_creation_template
                             WHERE task_id=#{taskId} AND owner_id=#{ownerId}
                               AND (generation_mode IS NULL OR generation_mode<>'AGENT')
                               AND (accounting_source IS NULL OR accounting_source<>'ANIMATION_CALL')),0)
                 + COALESCE((SELECT SUM(IF(status='SETTLED', COALESCE(settled_cny,0), reserved_cny))
                             FROM creator_creation_animation_call
                             WHERE task_id=#{taskId} AND owner_id=#{ownerId}
                               AND status IN ('SETTLED','RESERVED','SENT','UNKNOWN')),0)
            """)
    BigDecimal templateCost(@Param("taskId") String taskId, @Param("ownerId") String ownerId);

    /**
     * 锁住任务工作区行，作为「动画预留与媒体预留共用同一份余额」的短事务锁。
     * 没有工作区行时返回 null：此时任务没有预算上限，动画仍受本次运行授权与单幕上限约束。
     */
    @Select("SELECT budget_limit_cny FROM creator_creation_workspace "
            + "WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND is_deleted=0 FOR UPDATE")
    BigDecimal lockBudget(@Param("taskId") String taskId, @Param("ownerId") String ownerId);
    @Select(TOTALS + " AND approval_id=#{approvalId}")
    Totals approvalTotals(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("approvalId") String approvalId);
    @Select("SELECT " + CHARGE_COLUMNS + " FROM creator_creation_cost_entry WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND charge_key=#{key}")
    Optional<Charge> charge(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("key") String key);
    @Insert("INSERT INTO creator_creation_cost_entry (entry_id,charge_key,task_id,owner_id,run_id,approval_id,lease_generation,capability,reserved_cny,price_snapshot_json) VALUES (#{entryId},#{chargeKey},#{taskId},#{ownerId},#{runId},#{approvalId},#{leaseGeneration},#{capability},#{reservedCny},#{priceSnapshotJson})")
    int insertCharge(Charge charge);
    @Update("UPDATE creator_creation_cost_entry SET sent_at=CURRENT_TIMESTAMP(6) WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND charge_key=#{key} AND status='RESERVED' AND sent_at IS NULL")
    int sent(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("key") String key);
    /** 领取新执行代时会释放未发送的预留；证明从未发送后，同一调用标识按当前执行代重新占用。 */
    @Update("UPDATE creator_creation_cost_entry SET status='RESERVED', evidence_ref=NULL, lease_generation=#{generation} "
            + "WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND charge_key=#{key} AND status='RELEASED' AND sent_at IS NULL")
    int rearm(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("key") String key,
              @Param("generation") long generation);
    @Update("UPDATE creator_creation_cost_entry SET status='SETTLED', known_cost_cny=#{actual}, settlement_kind=#{kind}, evidence_ref=#{evidence} WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND charge_key=#{key} AND status IN ('RESERVED','UNKNOWN') AND sent_at IS NOT NULL")
    int settle(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("key") String key,
               @Param("actual") BigDecimal actual, @Param("kind") String kind, @Param("evidence") String evidence);
    @Update("UPDATE creator_creation_cost_entry SET status='UNKNOWN', evidence_ref='USAGE_UNKNOWN' WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND charge_key=#{key} AND status='RESERVED' AND sent_at IS NOT NULL")
    int unknown(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("key") String key);
    @Update("UPDATE creator_creation_cost_entry SET status=IF(sent_at IS NULL,'RELEASED','UNKNOWN'), evidence_ref=IF(sent_at IS NULL,'NOT_SENT','LEASE_OR_RUN_ENDED') WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND run_id=#{runId} AND status='RESERVED'")
    int closeReservations(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("runId") String runId);

    // 失败或取消的半成品蓝图不能遮住原人工蓝图，步骤证据和已登记成片仍作为历史事实保留。
    @Update("""
            UPDATE creator_production_plan p
            JOIN creator_creation_auto_step e ON e.production_plan_id=p.plan_id AND e.task_id=p.task_id
                AND e.owner_id=p.owner_id AND e.step_code='APPROVED'
            JOIN creator_creation_run r ON r.run_id=e.run_id AND r.task_id=e.task_id AND r.owner_id=e.owner_id
            SET p.status='STALE',p.update_time=CURRENT_TIMESTAMP
            WHERE r.task_id=#{taskId} AND r.owner_id=#{ownerId} AND r.run_id=#{runId}
                AND r.kind='FULL' AND r.status IN ('FAILED','CANCELLED') AND p.status='READY' AND p.is_deleted=0
                AND EXISTS (SELECT 1 FROM creator_production_step s WHERE s.plan_id=p.plan_id
                    AND s.task_id=p.task_id AND s.is_deleted=0 AND s.status NOT IN ('COMPLETED','SKIPPED'))
                AND NOT EXISTS (SELECT 1 FROM creator_creation_render_attempt a WHERE a.run_id=r.run_id
                    AND a.task_id=r.task_id AND a.owner_id=r.owner_id AND a.status='REGISTERED')
            """)
    int retireUnfinishedAutomaticPlan(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("runId") String runId);

    // 终态由当前权威执行者提交；只清理本运行精确成片上的自动探测，不触碰人工探测。
    @Update("""
            UPDATE creator_draft_video d
            JOIN creator_creation_render_attempt a ON a.version_id=d.version_id AND a.task_id=d.task_id
                AND a.owner_id=d.owner_id AND a.status='REGISTERED'
            JOIN creator_creation_run r ON r.run_id=a.run_id AND r.task_id=a.task_id AND r.owner_id=a.owner_id
            SET d.status='PROBE_FAILED',d.probe_attempt_id=NULL,d.update_time=CURRENT_TIMESTAMP
            WHERE r.task_id=#{taskId} AND r.owner_id=#{ownerId} AND r.run_id=#{runId}
                AND r.kind='FULL' AND r.status IN ('FAILED','CANCELLED')
                AND d.status='PROBING' AND d.probe_attempt_id LIKE 'creation-%'
                AND d.media_deleted_at IS NULL AND d.is_deleted=0
            """)
    int closeGeneratedProbe(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("runId") String runId);

    @Update("""
            UPDATE creator_creation_run SET stage=#{stage},run_revision=run_revision+1
            WHERE task_id=#{lease.taskId} AND owner_id=#{lease.ownerId} AND run_id=#{lease.runId} AND status='RUNNING'
                AND lease_owner=#{lease.worker} AND lease_generation=#{lease.generation} AND lease_expires_at>CURRENT_TIMESTAMP(6)
            """)
    int sourceProbeStage(@Param("lease") com.link.linkagent.creator.creation.model.GeneratedDraftLease lease, @Param("stage") String stage);
    @Select("SELECT COUNT(*) FROM creator_creation_cost_entry WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND run_id=#{runId} AND status='RESERVED'")
    int pendingReservations(@Param("taskId") String taskId, @Param("ownerId") String ownerId, @Param("runId") String runId);

    @Update("""
            UPDATE creator_creation_run SET stage='ARTIFACT_READY',run_revision=run_revision+1
            WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND run_id=#{runId} AND status='RUNNING'
                AND lease_owner=#{worker} AND lease_generation=#{generation} AND lease_expires_at>CURRENT_TIMESTAMP(6)
            """)
    int artifactReady(com.link.linkagent.creator.creation.model.GeneratedDraftLease lease);

    /**
     * 依赖已落库但无法继续自动推进时，保留活动运行和已登记成片，只把阶段标成待用户处理。
     * 不写成 FAILED，避免把“需要作者决定重试或取消”误报成制作失败。
     */
    /** 质量门结论随运行落库：一个 run 一次渲染，前端不必再从对象存储取清单。 */
    @Update("UPDATE creator_creation_run SET quality_json=#{json} WHERE run_id=#{runId} AND owner_id=#{ownerId}")
    int saveQuality(@Param("runId") String runId, @Param("ownerId") String ownerId, @Param("json") String json);

    @Select("SELECT quality_json FROM creator_creation_run WHERE run_id=#{runId} AND owner_id=#{ownerId}")
    Optional<String> quality(@Param("runId") String runId, @Param("ownerId") String ownerId);

    @Update("""
            UPDATE creator_creation_run SET status='WAITING_DEPENDENCY', stage='MEDIA_BLOCKED',
                dependency_id=#{dependency}, error_code=#{code}, lease_owner=NULL, lease_expires_at=NULL,
                run_revision=run_revision+1, completed_at=NULL
            WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND run_id=#{runId} AND status='RUNNING'
                AND lease_owner=#{worker} AND lease_generation=#{generation} AND lease_expires_at>CURRENT_TIMESTAMP(6)
            """)
    int holdForUser(@Param("taskId") String taskId, @Param("ownerId") String ownerId,
                    @Param("runId") String runId, @Param("worker") String worker,
                    @Param("generation") long generation, @Param("dependency") String dependency,
                    @Param("code") String code);
}
