package com.link.linkagent.agent.multi;

import org.apache.ibatis.annotations.*;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Mapper
public interface MultiAgentRunMapper {
    record Row(String runId, String sessionId, String status, String snapshot, long revision,
               String leaseOwner, LocalDateTime leaseUntil, LocalDateTime createTime) { }

    String COLUMNS = "run_id,session_id,status,snapshot,revision,lease_owner,lease_until,create_time";

    @Select("SELECT COUNT(*) FROM t_multi_agent_run WHERE 1=0")
    int checkSchema();

    @Insert("""
            INSERT INTO t_multi_agent_run(run_id,session_id,status,snapshot,revision,lease_owner,lease_until)
            VALUES(#{id},#{session},'RUNNING',#{snapshot},0,#{owner},DATE_ADD(CURRENT_TIMESTAMP(6), INTERVAL 120 SECOND))
            """)
    int insert(@Param("id") String id, @Param("session") String session, @Param("snapshot") String snapshot,
               @Param("owner") String owner);

    @Select("SELECT " + COLUMNS + " FROM t_multi_agent_run WHERE run_id=#{id} AND session_id=#{session}")
    Optional<Row> find(@Param("id") String id, @Param("session") String session);

    @Select("SELECT " + COLUMNS + " FROM t_multi_agent_run WHERE session_id=#{session} ORDER BY create_time DESC LIMIT 20")
    List<Row> list(@Param("session") String session);

    @Update("""
            UPDATE t_multi_agent_run SET snapshot=#{snapshot},revision=revision+1,
              lease_until=DATE_ADD(CURRENT_TIMESTAMP(6), INTERVAL 120 SECOND),update_time=CURRENT_TIMESTAMP(6)
            WHERE run_id=#{id} AND status='RUNNING' AND lease_owner=#{owner} AND revision=#{revision}
              AND lease_until>CURRENT_TIMESTAMP(6)
            """)
    int checkpoint(@Param("id") String id, @Param("owner") String owner, @Param("revision") long revision,
                   @Param("snapshot") String snapshot);

    @Update("""
            UPDATE t_multi_agent_run SET lease_until=DATE_ADD(CURRENT_TIMESTAMP(6), INTERVAL 120 SECOND)
            WHERE run_id=#{id} AND status='RUNNING' AND lease_owner=#{owner} AND lease_until>CURRENT_TIMESTAMP(6)
            """)
    int heartbeat(@Param("id") String id, @Param("owner") String owner);

    @Update("""
            UPDATE t_multi_agent_run SET status=#{status},snapshot=#{snapshot},revision=revision+1,
              lease_owner=NULL,lease_until=NULL,update_time=CURRENT_TIMESTAMP(6)
            WHERE run_id=#{id} AND status='RUNNING' AND lease_owner=#{owner} AND revision=#{revision}
              AND lease_until>CURRENT_TIMESTAMP(6)
            """)
    int finish(@Param("id") String id, @Param("owner") String owner, @Param("revision") long revision,
               @Param("status") String status, @Param("snapshot") String snapshot);

    @Update("""
            UPDATE t_multi_agent_run SET status='INTERRUPTED',snapshot=#{snapshot},revision=revision+1,
              lease_owner=NULL,lease_until=NULL,update_time=CURRENT_TIMESTAMP(6)
            WHERE run_id=#{id} AND status='RUNNING' AND revision=#{revision} AND lease_until<=CURRENT_TIMESTAMP(6)
            """)
    int expire(@Param("id") String id, @Param("revision") long revision, @Param("snapshot") String snapshot);

    @Update("""
            UPDATE t_multi_agent_run SET status='RUNNING',snapshot=#{snapshot},revision=revision+1,
              lease_owner=#{owner},lease_until=DATE_ADD(CURRENT_TIMESTAMP(6), INTERVAL 120 SECOND),update_time=CURRENT_TIMESTAMP(6)
            WHERE run_id=#{id} AND session_id=#{session} AND revision=#{revision} AND status IN ('PARTIAL','INTERRUPTED')
            """)
    int claim(@Param("id") String id, @Param("session") String session, @Param("revision") long revision,
              @Param("owner") String owner, @Param("snapshot") String snapshot);
}
