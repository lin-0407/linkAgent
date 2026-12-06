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
     *
     * <p>分工必须固定，否则会漏算或翻倍：
     * <ul>
     *   <li>模板行负责「这一幕有哪些版本」——所有生成模式都算，否则纯 Agent 生成的幕根本不出现在列表里；</li>
     *   <li>token 与费用只取 LOOP 行。AGENT 行的钱记在 {@code creator_creation_agent_step}，
     *       这里再加一次就是重复计费（Agent 每轮、包括被拒绝的尝试，都已经记在步骤上）。</li>
     * </ul>
     */
    @Select("""
        SELECT scene_id, COUNT(*) versions,
               COALESCE(SUM(CASE WHEN generation_mode='LOOP' THEN prompt_tokens ELSE 0 END),0) prompt_tokens,
               COALESCE(SUM(CASE WHEN generation_mode='LOOP' THEN completion_tokens ELSE 0 END),0) completion_tokens,
               COALESCE(SUM(CASE WHEN generation_mode='LOOP' THEN llm_cost_cny ELSE 0 END),0) cost_cny,
               COALESCE(SUM(elapsed_ms),0) elapsed_ms
        FROM creator_creation_template
        WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND storyboard_id=#{storyboardId}
        GROUP BY scene_id
        """)
    List<SceneUsage> templateUsage(@Param("taskId") String taskId, @Param("ownerId") String ownerId,
            @Param("storyboardId") String storyboardId);

    /** 单幕生成的运行登记所属故事板：失败且没有产物时，这笔费用仍能按幕追溯。 */
    @Update("UPDATE creator_creation_agent_run SET storyboard_id=#{storyboardId} WHERE run_id=#{runId}")
    int bindBoard(@Param("runId") String runId, @Param("storyboardId") String storyboardId);

    /**
     * Agent 的 token 记在步骤上，模板行只记状态；按幕汇总时要把两边的费用合起来，且不能重复计。
     *
     * <p>归属优先看运行行登记的 storyboard_id：同一 task 下不同故事板版本会沿用同一个 sceneId，
     * 只按 sceneId 汇总会串版本；只按模板行归属又会漏掉「一次都没渲染出来」的失败费用。
     * 补列之前的历史运行没有 storyboard_id，仍按模板行反查归属，避免老数据在面板上突然归零。
     */
    @Select("""
        SELECT s.scene_id, COUNT(*) versions, COALESCE(SUM(s.prompt_tokens),0) prompt_tokens,
               COALESCE(SUM(s.completion_tokens),0) completion_tokens,
               COALESCE(SUM(s.cost_cny),0) cost_cny, COALESCE(SUM(s.elapsed_ms),0) elapsed_ms
        FROM creator_creation_agent_step s
        JOIN creator_creation_agent_run r ON r.run_id=s.run_id
        LEFT JOIN (SELECT DISTINCT agent_run_id AS run_id FROM creator_creation_template
                   WHERE task_id=#{taskId} AND owner_id=#{ownerId} AND storyboard_id=#{storyboardId}
                     AND agent_run_id IS NOT NULL) legacy ON legacy.run_id=s.run_id
        WHERE r.task_id=#{taskId} AND r.owner_id=#{ownerId} AND r.subject_type='TEMPLATE'
          AND s.scene_id IS NOT NULL
          AND (r.storyboard_id=#{storyboardId} OR (r.storyboard_id IS NULL AND legacy.run_id IS NOT NULL))
        GROUP BY s.scene_id
        """)
    List<SceneUsage> agentUsage(@Param("taskId") String taskId, @Param("ownerId") String ownerId,
            @Param("storyboardId") String storyboardId);
}
