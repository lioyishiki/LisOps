package io.lisops.controlplane.identity.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.identity.entity.IdentitySessionEntity;
import io.lisops.foundation.security.BrowserSessions;
import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 映射数据库会话权威，保留归属、代际、认证版本和绝对到期约束。 */
@Mapper
public interface IdentitySessionMapper extends BaseMapper<IdentitySessionEntity> {
    /**
     * 统计与 Redis 身份快照完全匹配的有效数据库会话。
     * @param sessionId 已解析会话标识
     * @param subject Redis 身份快照
     * @param now 服务端时间
     * @return 精确匹配的有效会话数
     */
    long countActive(@Param("sessionId") UUID sessionId, @Param("subject") BrowserSessions.Subject subject, @Param("now") Instant now);

    /**
     * 仅撤销归属指定用户且尚未撤销的会话。
     * @param sessionId 会话标识
     * @param userId 用户标识
     * @param now 服务端撤销时间
     * @return 实际变更行数
     */
    int revoke(@Param("sessionId") UUID sessionId, @Param("userId") EntityId userId, @Param("now") Instant now);
}
