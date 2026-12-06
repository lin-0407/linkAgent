package com.link.linkagent.agent.multi;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import java.util.Optional;

@Mapper
public interface MultiAgentRetrySessionMapper {
    @Select("SELECT user_id FROM t_conversation_session WHERE session_id=#{sessionId} AND is_deleted=0")
    Optional<String> findUserId(@Param("sessionId") String sessionId);
}
