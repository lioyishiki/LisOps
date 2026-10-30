package io.lisops.controlplane.agents.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.foundation.http.ApiException;

/** 定义授权范围内的探针查询及身份维护的调用合同，执行与事务由实现承担。 */
public interface AgentManagementService {

    /**
     * 核对读取动作并归并失效在线记录，再按主机授权范围分页。
     *
     * @param filter 已校验页码、数量、状态和排序的探针过滤条件
     * @return 当前用户可见探针的当前页、过滤总数与分页边界
     */
    AgentTypes.Page page(AgentTypes.Filter filter);

    /**
     * 核对探针所属主机权限并刷新在线判定，返回最新公开状态。
     *
     * @param id 目标探针的唯一标识
     * @return 不含凭据秘密的当前探针资料及平台在线状态
     */
    AgentTypes.Agent find(EntityId id);

    /**
     * 在事务中校验主机权限和码点长度，保存名称并记录审计。
     *
     * @param id 目标探针的唯一标识
     * @param request 探针名称变更请求，名称按码点校验
     * @return 不含凭据秘密的当前探针资料及平台在线状态
     */
    AgentTypes.Agent rename(EntityId id,AgentTypes.Rename request);

    /**
     * 锁定当前身份并替换摘要和凭据版本，让旧连接失效且仅返回一次新明文。
     *
     * @param id 目标探针的唯一标识
     * @return 包含本次新凭据明文的身份响应，调用方应安全保存且不得记录日志
     * @throws ApiException 探针已撤销或不属于当前恢复代际
     */
    AgentTypes.Identity rotate(EntityId id);

    /**
     * 幂等撤销探针身份，首次变更同时记录状态事件与审计。
     *
     * @param id 目标探针的唯一标识
     * @return 不含凭据秘密的当前探针资料及平台在线状态
     */
    AgentTypes.Agent revoke(EntityId id);
}
