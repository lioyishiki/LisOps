package io.lisops.controlplane.agents.service;

import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.foundation.http.ApiException;

/** 定义请求幂等与恢复栅栏约束下的连接代际分配的调用合同，执行与事务由实现承担。 */
public interface AgentEpochAllocator {

    /**
     * 对请求标识加事务锁，幂等分配数据库代际后替换当前连接身份。
     *
     * @param request 带请求标识的连接分配请求，用于幂等重试
     * @return 本请求唯一持久化的连接代际与恢复代际
     * @throws ApiException 身份、恢复代际或数据库高水位不满足连接分配条件
     */
    AgentTypes.Allocated allocate(AgentTypes.Allocation request);
}
