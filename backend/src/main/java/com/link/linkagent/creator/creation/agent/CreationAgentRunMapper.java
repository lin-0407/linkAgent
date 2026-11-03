package com.link.linkagent.creator.creation.agent;

import com.link.linkagent.creator.creation.agent.CreationAgentModels.*;
import org.apache.ibatis.annotations.*;

import java.util.List;

/** Agent 运行与步骤日志。只追加步骤，运行行保存聚合用量与可续跑状态。 */
@Mapper
public interface CreationAgentRunMapper {

    @Select("""
        SELECT run_id,task_id,owner_id,subject_type,subject_id,scene_id,status,mode,round_count,
               prompt_tokens,completion_tokens,cost_cny,budget_json,state_json,stop_reason,
               create_time,update_time
        FROM creator_creation_agent_run WHERE subject_type=#{subjectType} AND subject_id=#{subjectId}
        """)
    Run find(@Param("subjectType") String subjectType, @Param("subjectId") String subjectId);

    @Select("""
        SELECT run_id,task_id,owner_id,subject_type,subject_id,scene_id,status,mode,round_count,
               prompt_tokens,completion_tokens,cost_cny,budget_json,state_json,stop_reason,
               create_time,update_time
        FROM creator_creation_agent_run WHERE run_id=#{runId}
        """)
    Run byId(@Param("runId") String runId);

    @Insert("""
        INSERT INTO creator_creation_agent_run
            (run_id,task_id,owner_id,subject_type,subject_id,scene_id,status,mode,round_count,
             prompt_tokens,completion_tokens,cost_cny,budget_json,state_json,stop_reason)
        VALUES
            (#{runId},#{taskId},#{ownerId},#{subjectType},#{subjectId},#{sceneId},#{status},#{mode},
             #{roundCount},#{promptTokens},#{completionTokens},#{costCny},#{budgetJson},#{stateJson},#{stopReason})
        """)
    int insert(Run run);

    /** 整行覆盖可变字段：每次只多写真实发生的变化，不做「先删再插」。 */
    @Update("""
        UPDATE creator_creation_agent_run
        SET status=#{status},mode=#{mode},round_count=#{roundCount},prompt_tokens=#{promptTokens},
            completion_tokens=#{completionTokens},cost_cny=#{costCny},budget_json=#{budgetJson},
            state_json=#{stateJson},stop_reason=#{stopReason},scene_id=#{sceneId}
        WHERE run_id=#{runId}
        """)
    int update(Run run);

    @Insert("""
        INSERT INTO creator_creation_agent_step
            (run_id,task_id,owner_id,subject_type,subject_id,scene_id,round_no,action,status,summary,
             detail_json,prompt_tokens,completion_tokens,cost_cny,elapsed_ms)
        VALUES
            (#{runId},#{taskId},#{ownerId},#{subjectType},#{subjectId},#{sceneId},#{roundNo},#{action},
             #{status},#{summary},#{detailJson},#{promptTokens},#{completionTokens},#{costCny},#{elapsedMs})
        """)
    int insertStep(Step step);

    @Select("""
        SELECT step_no,run_id,task_id,owner_id,subject_type,subject_id,scene_id,round_no,action,status,
               summary,detail_json,prompt_tokens,completion_tokens,cost_cny,elapsed_ms,create_time
        FROM creator_creation_agent_step WHERE run_id=#{runId} ORDER BY step_no
        """)
    List<Step> steps(@Param("runId") String runId);

    /**
     * 按幕汇总模板与 Agent 步骤的用量：同一幕重试多次会累加，界面看到的是这一幕真实花掉的钱。
     * 费用是配置单价折算值，不是供应商账单；未知 token 的调用按 0 计但 attempts 仍会增加。
     */
    @Select("""
        SELECT scene_id, COUNT(*) versions, COALESCE(SUM(prompt_tokens),0) prompt_tokens,
               COALESCE(SUM(completion_tokens),0) completion_tokens,
               COALESCE(SUM(llm_cost_cny),0) cost_cny, COALESCE(SUM(elapsed_ms),0) elapsed_ms
        FROM creator_creation_template
        WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND storyboard_id=#{storyboardId}
          AND generation_mode='LOOP'
        GROUP BY scene_id
        """)
    List<SceneUsage> templateUsage(@Param("taskId") String taskId, @Param("ownerId") String ownerId,
            @Param("storyboardId") String storyboardId);

    /** Agent 的 token 记在步骤上，模板行只记状态；按幕汇总时要把两边的费用合起来，且不能重复计。 */
    @Select("""
        SELECT scene_id, COUNT(*) versions, COALESCE(SUM(prompt_tokens),0) prompt_tokens,
               COALESCE(SUM(completion_tokens),0) completion_tokens,
               COALESCE(SUM(cost_cny),0) cost_cny, COALESCE(SUM(elapsed_ms),0) elapsed_ms
        FROM creator_creation_agent_step
        WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND scene_id IS NOT NULL
          AND subject_type='TEMPLATE'
        GROUP BY scene_id
        """)
    List<SceneUsage> agentUsage(@Param("taskId") String taskId, @Param("ownerId") String ownerId);
}
