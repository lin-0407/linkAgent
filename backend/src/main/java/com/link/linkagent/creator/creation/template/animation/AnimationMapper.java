package com.link.linkagent.creator.creation.template.animation;

import com.link.linkagent.creator.creation.template.animation.AnimationModels.Call;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.Message;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.Revision;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.Session;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/**
 * 整片动画的持久化入口：会话、消息、源码版本、调用账本。
 *
 * <p>这里刻意只做「单条 SQL 一件事」：事务边界放在 Service，因为锁的顺序（任务工作区 → 会话 → 消息序号）
 * 一旦分散到 Mapper 里就很难保证不互相等待。
 */
@Mapper
public interface AnimationMapper {

    String SESSION_COLUMNS = "session_id,task_id,owner_id,protocol_version,bundle_version,input_epoch,context_epoch,"
            + "input_snapshot_json,visual_bible_json,model_fingerprint,last_message_seq,row_version,active_run_id,"
            + "lease_owner,lease_generation,lease_expires_at";

    String MESSAGE_COLUMNS = "seq,session_id,run_id,input_epoch,context_epoch,scene_id,role,event_type,content,"
            + "call_id,action_id,content_hash,create_time";

    String REVISION_COLUMNS = "revision_id,session_id,run_id,task_id,owner_id,board_id,input_epoch,scene_id,"
            + "parent_revision_id,source_html,source_hash,source_format,contract_hash,renderer_version,kit_hash,"
            + "bundle_version,visual_events_json,created_by_action_id,check_json,check_source_hash,"
            + "preview_manifest_json,vision_report_json,linked_template_id,create_time";

    String CALL_COLUMNS = "call_id,session_id,run_id,task_id,owner_id,board_id,scene_id,kind,turn_no,attempt_no,"
            + "request_hash,input_message_end_seq,model_fingerprint,model_name,effort,max_output_tokens,"
            + "price_snapshot_json,status,result_code,finish_reason,provider_request_id,elapsed_ms,input_tokens,"
            + "cache_hit_tokens,cache_miss_tokens,completion_tokens,reasoning_tokens,visible_tokens,reserved_cny,"
            + "settled_cny,settlement_kind";

    // ------------------------------------------------------------ 会话

    @Select("SELECT " + SESSION_COLUMNS + " FROM creator_creation_animation_session "
            + "WHERE task_id=#{taskId} AND owner_id=#{ownerId}")
    Optional<Session> session(@Param("taskId") String taskId, @Param("ownerId") String ownerId);

    @Select("SELECT " + SESSION_COLUMNS + " FROM creator_creation_animation_session WHERE session_id=#{sessionId}")
    Optional<Session> sessionById(@Param("sessionId") String sessionId);

    /** 追踪记录之后的短事务用它锁住会话行：消息序号与 last_message_seq 必须一起推进。 */
    @Select("SELECT " + SESSION_COLUMNS + " FROM creator_creation_animation_session "
            + "WHERE session_id=#{sessionId} FOR UPDATE")
    Session lockSession(@Param("sessionId") String sessionId);

    @Insert("""
        INSERT INTO creator_creation_animation_session
            (session_id,task_id,owner_id,protocol_version,bundle_version,input_epoch,context_epoch,
             input_snapshot_json,visual_bible_json,model_fingerprint)
        VALUES
            (#{sessionId},#{taskId},#{ownerId},#{protocolVersion},#{bundleVersion},#{inputEpoch},#{contextEpoch},
             #{inputSnapshotJson},#{visualBibleJson},#{modelFingerprint})
        """)
    int insertSession(Session session);

    /** 输入变化时只递增代次并写入新快照，不改写旧消息；旧运行仍在安全边界暂停。 */
    @Update("""
        UPDATE creator_creation_animation_session
        SET input_epoch=#{inputEpoch}, input_snapshot_json=#{snapshot}, model_fingerprint=#{fingerprint},
            row_version=row_version+1
        WHERE session_id=#{sessionId} AND input_epoch<#{inputEpoch}
        """)
    int bumpInput(@Param("sessionId") String sessionId, @Param("inputEpoch") long inputEpoch,
            @Param("snapshot") String snapshot, @Param("fingerprint") String fingerprint);

    @Update("""
        UPDATE creator_creation_animation_session
        SET context_epoch=context_epoch+1, visual_bible_json=COALESCE(#{bible},visual_bible_json),
            bundle_version=COALESCE(#{bundle},bundle_version), row_version=row_version+1
        WHERE session_id=#{sessionId}
        """)
    int bumpContext(@Param("sessionId") String sessionId, @Param("bible") String bible,
            @Param("bundle") String bundle);

    /**
     * 获取写入权：没有活动运行，或上一个持有者的租约已经过期。
     * 过期只代表可以接管本地状态，不代表远程调用没发生，因此调用方还必须检查 UNKNOWN。
     */
    @Update("""
        UPDATE creator_creation_animation_session
        SET active_run_id=#{runId}, lease_owner=#{owner}, lease_generation=lease_generation+1,
            lease_expires_at=TIMESTAMPADD(SECOND,#{seconds},CURRENT_TIMESTAMP(6)), row_version=row_version+1
        WHERE session_id=#{sessionId}
          AND (active_run_id IS NULL OR active_run_id=#{runId} OR lease_expires_at IS NULL
               OR lease_expires_at<=CURRENT_TIMESTAMP(6))
        """)
    int acquireLease(@Param("sessionId") String sessionId, @Param("runId") String runId,
            @Param("owner") String owner, @Param("seconds") long seconds);

    @Select("SELECT lease_generation FROM creator_creation_animation_session WHERE session_id=#{sessionId}")
    Long leaseGeneration(@Param("sessionId") String sessionId);

    @Update("""
        UPDATE creator_creation_animation_session
        SET lease_expires_at=TIMESTAMPADD(SECOND,#{seconds},CURRENT_TIMESTAMP(6))
        WHERE session_id=#{sessionId} AND lease_owner=#{owner} AND lease_generation=#{generation}
          AND lease_expires_at>CURRENT_TIMESTAMP(6)
        """)
    int renewLease(@Param("sessionId") String sessionId, @Param("owner") String owner,
            @Param("generation") long generation, @Param("seconds") long seconds);

    @Update("""
        UPDATE creator_creation_animation_session
        SET active_run_id=NULL, lease_owner=NULL, lease_expires_at=NULL, row_version=row_version+1
        WHERE session_id=#{sessionId} AND lease_owner=#{owner} AND lease_generation=#{generation}
        """)
    int releaseLease(@Param("sessionId") String sessionId, @Param("owner") String owner,
            @Param("generation") long generation);

    // ------------------------------------------------------------ 消息

    @Insert("""
        INSERT INTO creator_creation_animation_message
            (session_id,seq,run_id,input_epoch,context_epoch,scene_id,role,event_type,content,call_id,
             action_id,content_hash)
        VALUES
            (#{sessionId},#{seq},#{runId},#{inputEpoch},#{contextEpoch},#{sceneId},#{role},#{eventType},
             #{content},#{callId},#{actionId},#{contentHash})
        """)
    int insertMessage(Message message);

    @Update("UPDATE creator_creation_animation_session SET last_message_seq=#{seq}, row_version=row_version+1 "
            + "WHERE session_id=#{sessionId}")
    int advanceSeq(@Param("sessionId") String sessionId, @Param("seq") long seq);

    @Select("SELECT " + MESSAGE_COLUMNS + " FROM creator_creation_animation_message "
            + "WHERE session_id=#{sessionId} AND seq>#{afterSeq} ORDER BY seq LIMIT #{limit}")
    List<Message> messages(@Param("sessionId") String sessionId, @Param("afterSeq") long afterSeq,
            @Param("limit") int limit);

    @Select("SELECT " + MESSAGE_COLUMNS + " FROM creator_creation_animation_message "
            + "WHERE session_id=#{sessionId} ORDER BY seq DESC LIMIT #{limit}")
    List<Message> tail(@Param("sessionId") String sessionId, @Param("limit") int limit);

    /**
     * 工具结果按 (session, action, eventType) 幂等：重放同一动作时先查这里，
     * 已经执行过就补回原结果，绝不再改一次源码。
     */
    @Select("SELECT " + MESSAGE_COLUMNS + " FROM creator_creation_animation_message "
            + "WHERE session_id=#{sessionId} AND action_id=#{actionId} AND event_type=#{eventType}")
    Optional<Message> actionMessage(@Param("sessionId") String sessionId, @Param("actionId") String actionId,
            @Param("eventType") String eventType);

    @Select("SELECT COALESCE(MAX(seq),0) FROM creator_creation_animation_message WHERE session_id=#{sessionId}")
    long lastSeq(@Param("sessionId") String sessionId);

    // ------------------------------------------------------------ 源码版本

    @Insert("""
        INSERT INTO creator_creation_animation_revision
            (revision_id,session_id,run_id,task_id,owner_id,board_id,input_epoch,scene_id,parent_revision_id,
             source_html,source_hash,source_format,contract_hash,renderer_version,kit_hash,bundle_version,
             visual_events_json,created_by_action_id)
        VALUES
            (#{revisionId},#{sessionId},#{runId},#{taskId},#{ownerId},#{boardId},#{inputEpoch},#{sceneId},
             #{parentRevisionId},#{sourceHtml},#{sourceHash},#{sourceFormat},#{contractHash},#{rendererVersion},
             #{kitHash},#{bundleVersion},#{visualEventsJson},#{createdByActionId})
        """)
    int insertRevision(Revision revision);

    @Select("SELECT " + REVISION_COLUMNS + " FROM creator_creation_animation_revision WHERE revision_id=#{revisionId}")
    Optional<Revision> revision(@Param("revisionId") String revisionId);

    @Select("SELECT " + REVISION_COLUMNS + " FROM creator_creation_animation_revision "
            + "WHERE session_id=#{sessionId} AND created_by_action_id=#{actionId}")
    Optional<Revision> revisionByAction(@Param("sessionId") String sessionId, @Param("actionId") String actionId);

    @Select("SELECT " + REVISION_COLUMNS + " FROM creator_creation_animation_revision "
            + "WHERE session_id=#{sessionId} AND scene_id=#{sceneId} ORDER BY create_time DESC, revision_id DESC LIMIT 1")
    Optional<Revision> latestRevision(@Param("sessionId") String sessionId, @Param("sceneId") String sceneId);

    @Update("""
        UPDATE creator_creation_animation_revision
        SET check_json=#{check}, check_source_hash=#{hash}
        WHERE revision_id=#{revisionId} AND source_hash=#{hash}
        """)
    int saveCheck(@Param("revisionId") String revisionId, @Param("hash") String hash, @Param("check") String check);

    @Update("""
        UPDATE creator_creation_animation_revision
        SET preview_manifest_json=#{manifest}, vision_report_json=#{vision}
        WHERE revision_id=#{revisionId} AND source_hash=#{hash}
        """)
    int savePreview(@Param("revisionId") String revisionId, @Param("hash") String hash,
            @Param("manifest") String manifest, @Param("vision") String vision);

    @Update("UPDATE creator_creation_animation_revision SET linked_template_id=#{templateId} WHERE revision_id=#{revisionId}")
    int linkTemplate(@Param("revisionId") String revisionId, @Param("templateId") String templateId);

    @Select("SELECT " + REVISION_COLUMNS + " FROM creator_creation_animation_revision "
            + "WHERE session_id=#{sessionId} AND scene_id=#{sceneId} AND source_hash=#{hash} LIMIT 1")
    Optional<Revision> revisionByHash(@Param("sessionId") String sessionId, @Param("sceneId") String sceneId,
            @Param("hash") String hash);

    // ------------------------------------------------------------ 调用账本

    @Insert("""
        INSERT INTO creator_creation_animation_call
            (call_id,session_id,run_id,task_id,owner_id,board_id,scene_id,kind,turn_no,attempt_no,request_hash,
             input_message_end_seq,model_fingerprint,model_name,effort,max_output_tokens,price_snapshot_json,
             status,reserved_cny)
        VALUES
            (#{callId},#{sessionId},#{runId},#{taskId},#{ownerId},#{boardId},#{sceneId},#{kind},#{turnNo},
             #{attemptNo},#{requestHash},#{inputMessageEndSeq},#{modelFingerprint},#{modelName},#{effort},
             #{maxOutputTokens},#{priceSnapshotJson},#{status},#{reservedCny})
        """)
    int insertCall(Call call);

    @Select("SELECT " + CALL_COLUMNS + " FROM creator_creation_animation_call WHERE call_id=#{callId}")
    Optional<Call> call(@Param("callId") String callId);

    @Select("SELECT " + CALL_COLUMNS + " FROM creator_creation_animation_call "
            + "WHERE run_id=#{runId} AND turn_no=#{turnNo} AND kind=#{kind}")
    Optional<Call> callByTurn(@Param("runId") String runId, @Param("turnNo") int turnNo, @Param("kind") String kind);

    @Select("SELECT COALESCE(MAX(turn_no),0) FROM creator_creation_animation_call WHERE run_id=#{runId}")
    int maxTurn(@Param("runId") String runId);

    @Select("SELECT " + CALL_COLUMNS + " FROM creator_creation_animation_call WHERE run_id=#{runId} ORDER BY turn_no")
    List<Call> callsByRun(@Param("runId") String runId);

    @Update("UPDATE creator_creation_animation_call SET status='SENT', sent_at=CURRENT_TIMESTAMP(6) "
            + "WHERE call_id=#{callId} AND status='RESERVED'")
    int markSent(@Param("callId") String callId);

    @Update("""
        UPDATE creator_creation_animation_call
        SET status='SETTLED', result_code=#{code}, finish_reason=#{finish}, provider_request_id=#{requestId},
            elapsed_ms=#{elapsedMs}, input_tokens=#{input}, cache_hit_tokens=#{hit}, cache_miss_tokens=#{miss},
            completion_tokens=#{completion}, reasoning_tokens=#{reasoning}, visible_tokens=#{visible},
            settled_cny=#{amount}, settlement_kind=#{kind}, completed_at=CURRENT_TIMESTAMP(6)
        WHERE call_id=#{callId} AND status IN ('RESERVED','SENT','UNKNOWN')
        """)
    int settle(@Param("callId") String callId, @Param("code") String code, @Param("finish") String finish,
            @Param("requestId") String requestId, @Param("elapsedMs") Long elapsedMs,
            @Param("input") Integer input, @Param("hit") Integer hit, @Param("miss") Integer miss,
            @Param("completion") Integer completion, @Param("reasoning") Integer reasoning,
            @Param("visible") Integer visible, @Param("amount") BigDecimal amount, @Param("kind") String kind);

    @Update("UPDATE creator_creation_animation_call SET status='UNKNOWN', settlement_kind='UNKNOWN', "
            + "completed_at=CURRENT_TIMESTAMP(6), result_code=#{code} WHERE call_id=#{callId} AND status='SENT'")
    int markUnknown(@Param("callId") String callId, @Param("code") String code);

    @Update("UPDATE creator_creation_animation_call SET status='RELEASED', settlement_kind='RELEASED', "
            + "completed_at=CURRENT_TIMESTAMP(6), result_code=#{code} WHERE call_id=#{callId} AND status='RESERVED'")
    int release(@Param("callId") String callId, @Param("code") String code);

    @Select("SELECT COUNT(*) FROM creator_creation_animation_call WHERE session_id=#{sessionId} AND status='UNKNOWN'")
    int unknownCount(@Param("sessionId") String sessionId);

    /** 待人工确认的未知调用：这是解除阻断的唯一入口，必须能逐条查出来。 */
    @Select("SELECT " + CALL_COLUMNS + " FROM creator_creation_animation_call "
            + "WHERE session_id=#{sessionId} AND status='UNKNOWN' ORDER BY create_time")
    List<Call> unknownCalls(@Param("sessionId") String sessionId);

    /**
     * 人工确认「确实产生了费用」：按预留额结算（最坏情况上界），宁可多记不漏记。
     * 只动 UNKNOWN 行，避免覆盖并发结算。
     */
    @Update("""
        UPDATE creator_creation_animation_call
        SET status='SETTLED', settled_cny=#{amount}, settlement_kind='CONFIRMED_CHARGED',
            result_code='CONFIRMED_CHARGED', completed_at=CURRENT_TIMESTAMP(6)
        WHERE call_id=#{callId} AND status='UNKNOWN'
        """)
    int confirmCharged(@Param("callId") String callId, @Param("amount") BigDecimal amount);

    /** 人工确认「供应商没有计费」：释放预留，同样只动 UNKNOWN 行。 */
    @Update("""
        UPDATE creator_creation_animation_call
        SET status='RELEASED', settled_cny=0, settlement_kind='CONFIRMED_RELEASED',
            result_code='CONFIRMED_RELEASED', completed_at=CURRENT_TIMESTAMP(6)
        WHERE call_id=#{callId} AND status='UNKNOWN'
        """)
    int confirmReleased(@Param("callId") String callId);

    /**
     * 一次运行已占用的金额：已结算按实际、预留与未知按预留。
     * 这是「本次授权还剩多少」的唯一依据，不能拿模板行或运行行再算一遍。
     */
    @Select("""
        SELECT COALESCE(SUM(IF(status='SETTLED', COALESCE(settled_cny,0), reserved_cny)),0)
        FROM creator_creation_animation_call
        WHERE run_id=#{runId} AND status IN ('SETTLED','RESERVED','SENT','UNKNOWN')
        """)
    BigDecimal occupiedByRun(@Param("runId") String runId);

    /** 按幕费用：新链路的钱在调用账本上，界面按幕汇总时读这里，不再读模板行。 */
    @Select("""
        SELECT scene_id, COALESCE(SUM(IF(status='SETTLED', COALESCE(settled_cny,0), reserved_cny)),0) cost_cny,
               COALESCE(SUM(COALESCE(input_tokens,0)),0) prompt_tokens,
               COALESCE(SUM(COALESCE(completion_tokens,0)),0) completion_tokens
        FROM creator_creation_animation_call
        WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND board_id=#{boardId} AND scene_id IS NOT NULL
        GROUP BY scene_id
        """)
    List<SceneCostRow> sceneCosts(@Param("taskId") String taskId, @Param("ownerId") String ownerId,
            @Param("boardId") String boardId);

    record SceneCostRow(String sceneId, BigDecimal costCny, long promptTokens, long completionTokens) { }

    // ------------------------------------------------------------ 运行（复用 agent_run）

    String RUN_COLUMNS = "run_id,task_id,owner_id,subject_type,subject_id,scene_id,storyboard_id,status,mode,"
            + "round_count,prompt_tokens,completion_tokens,cost_cny,budget_json,state_json,stop_reason,"
            + "session_id,request_id,request_hash,create_time,update_time";

    @Select("SELECT " + RUN_COLUMNS + " FROM creator_creation_agent_run WHERE run_id=#{runId} "
            + "AND subject_type='TEMPLATE_VIDEO'")
    Optional<AnimRun> run(@Param("runId") String runId);

    @Select("SELECT " + RUN_COLUMNS + " FROM creator_creation_agent_run "
            + "WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND request_id=#{requestId}")
    Optional<AnimRun> runByRequest(@Param("taskId") String taskId, @Param("ownerId") String ownerId,
            @Param("requestId") String requestId);

    @Select("SELECT " + RUN_COLUMNS + " FROM creator_creation_agent_run "
            + "WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND subject_type='TEMPLATE_VIDEO' "
            + "AND status IN ('QUEUED','RUNNING','CANCELLING','PAUSED') ORDER BY create_time DESC LIMIT 1")
    Optional<AnimRun> activeRun(@Param("taskId") String taskId, @Param("ownerId") String ownerId);

    @Insert("""
        INSERT INTO creator_creation_agent_run
            (run_id,task_id,owner_id,subject_type,subject_id,scene_id,storyboard_id,status,mode,round_count,
             prompt_tokens,completion_tokens,cost_cny,budget_json,state_json,session_id,request_id,request_hash)
        VALUES
            (#{runId},#{taskId},#{ownerId},'TEMPLATE_VIDEO',#{runId},NULL,#{boardId},'QUEUED','ANIMATION',0,
             0,0,0,#{budgetJson},#{stateJson},#{sessionId},#{requestId},#{requestHash})
        """)
    int insertRun(@Param("runId") String runId, @Param("taskId") String taskId, @Param("ownerId") String ownerId,
            @Param("boardId") String boardId, @Param("budgetJson") String budgetJson,
            @Param("stateJson") String stateJson, @Param("sessionId") String sessionId,
            @Param("requestId") String requestId, @Param("requestHash") String requestHash);

    @Update("UPDATE creator_creation_agent_run SET status=#{status}, stop_reason=#{reason}, state_json=#{state} "
            + "WHERE run_id=#{runId} AND subject_type='TEMPLATE_VIDEO'")
    int updateRun(@Param("runId") String runId, @Param("status") String status, @Param("reason") String reason,
            @Param("state") String state);

    @Update("UPDATE creator_creation_agent_run SET state_json=#{state} WHERE run_id=#{runId}")
    int updateState(@Param("runId") String runId, @Param("state") String state);

    /** 运行行只做派生展示：金额来自调用账本，不能在这里再累加一次。 */
    @Update("""
        UPDATE creator_creation_agent_run SET
            prompt_tokens=(SELECT COALESCE(SUM(COALESCE(input_tokens,0)),0) FROM creator_creation_animation_call
                           WHERE run_id=#{runId}),
            completion_tokens=(SELECT COALESCE(SUM(COALESCE(completion_tokens,0)),0) FROM creator_creation_animation_call
                               WHERE run_id=#{runId}),
            cost_cny=(SELECT COALESCE(SUM(IF(status='SETTLED', COALESCE(settled_cny,0), reserved_cny)),0)
                      FROM creator_creation_animation_call WHERE run_id=#{runId}
                        AND status IN ('SETTLED','RESERVED','SENT','UNKNOWN')),
            round_count=(SELECT COUNT(*) FROM creator_creation_animation_call WHERE run_id=#{runId})
        WHERE run_id=#{runId} AND subject_type='TEMPLATE_VIDEO'
        """)
    int refreshDerived(@Param("runId") String runId);

    @Select("SELECT run_id FROM creator_creation_agent_run WHERE subject_type='TEMPLATE_VIDEO' AND status='QUEUED' "
            + "ORDER BY create_time LIMIT #{limit}")
    List<String> queuedRuns(@Param("limit") int limit);

    /** 重启恢复：RUNNING 但会话租约已过期的运行可以接管；有 UNKNOWN 调用的运行不在此列。 */
    @Select("""
        SELECT r.run_id FROM creator_creation_agent_run r
        JOIN creator_creation_animation_session s ON s.session_id=r.session_id
        WHERE r.subject_type='TEMPLATE_VIDEO' AND r.status='RUNNING'
          AND (s.lease_expires_at IS NULL OR s.lease_expires_at<=CURRENT_TIMESTAMP(6))
        ORDER BY r.create_time LIMIT #{limit}
        """)
    List<String> orphanRuns(@Param("limit") int limit);

    record AnimRun(String runId, String taskId, String ownerId, String subjectType, String subjectId, String sceneId,
            String storyboardId, String status, String mode, int roundCount, int promptTokens, int completionTokens,
            BigDecimal costCny, String budgetJson, String stateJson, String stopReason, String sessionId,
            String requestId, String requestHash, java.time.LocalDateTime createTime,
            java.time.LocalDateTime updateTime) { }
}
