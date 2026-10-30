package io.lisops.controlplane.agents.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.lisops.controlplane.agents.entity.AgentEpochEntity;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 复用框架新增分配记录，并在 SQL 中保持请求咨询锁与全局高水位行锁。 */
@Mapper
public interface AgentEpochMapper extends BaseMapper<AgentEpochEntity> {
    /**
     * 串行化同一个幂等请求。
     * @param lockKey 请求 UUID 两半异或得到的原锁键
     * @return PostgreSQL 咨询锁结果
     */
    Object lockRequest(@Param("lockKey") long lockKey);
    /**
     * 查询请求已有分配。
     * @param requestId 请求标识
     * @return 原分配；尚未分配时为 null
     */
    AgentEpochEntity findAllocation(@Param("requestId") UUID requestId);
    /**
     * 锁定全局分配器高水位。
     * @return 当前高水位；行缺失时为 null
     */
    Long lockHighWater();
    /**
     * 推进已锁定的全局分配器。
     * @param epoch 新连接代际
     * @return 实际变更行数
     */
    int advanceHighWater(@Param("epoch") long epoch);
}
