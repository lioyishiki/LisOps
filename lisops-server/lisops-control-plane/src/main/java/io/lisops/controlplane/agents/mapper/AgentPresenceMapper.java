package io.lisops.controlplane.agents.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.entity.AgentPresenceEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 复用框架写入在线事务事件，连接替换事件保留数据库采样时间。 */
@Mapper
public interface AgentPresenceMapper extends BaseMapper<AgentPresenceEntity> {
    /**
     * 为被新连接替换的在线身份写入离线事件。
     * @param eventId 事件标识
     * @param agentId 探针标识
     * @param epoch 替换后的连接代际
     * @return 实际新增行数
     */
    int insertReplacement(@Param("eventId") EntityId eventId, @Param("agentId") EntityId agentId, @Param("epoch") long epoch);
}
