package io.lisops.controlplane.agents.service;

import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskTransportTypes;
import io.lisops.controlplane.agents.dto.TaskAgentRoute;

/** 任务使用探针业务公开的身份与路由合同，不跨业务读取探针仓储。 */
public interface TaskAgentAccess {
    /**
     * 提交前检查平台支持，允许暂时离线。
     * @param host 主机
     * @param generation 可信代际
     */
    void requireLinux(EntityId host,String generation);
    /**
     * 查找当前在线且路由有效的 Linux 探针。
     * @param host 主机
     * @param generation 可信代际
     * @return 离线时为空
     */
    TaskAgentRoute route(EntityId host,String generation);
    /**
     * 核对当前身份、凭据版本及连接租约。
     * @param report 网关可信上下文
     * @return 是否匹配当前连接
     */
    boolean currentReport(TaskTransportTypes.Report report);
}
