package io.lisops.controlplane.agents.service;

import io.lisops.controlplane.agents.dto.AgentTypes;

/** 定义当前连接租约与路由栅栏复核的调用合同，执行与事务由实现承担。 */
public interface AgentRouteVerifier {

    /**
     * 读取 Redis 路由并核对当前连接，缺失或损坏的租约一律视为无效。
     *
     * @param connection 探针、网关、连接、连接代际及恢复代际组成的栅栏
     * @return 路由存在、结构可解析且与未到期的当前连接匹配时为 true；缺失或损坏时为 false
     */
    boolean current(AgentTypes.Connection connection);
}
