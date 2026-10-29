package io.lisops.controlplane.agents.service;

import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.foundation.http.ApiException;

/** 定义探针注册和当前凭据认证的调用合同，执行与事务由实现承担。 */
public interface AgentCredentialService {

    /**
     * 原子消费一次性引导凭证并创建探针；数据库只保存新凭据摘要。
     *
     * @param request 一次性引导注册请求，包含目标主机、平台和声明能力
     * @return 包含本次新凭据明文的身份响应，调用方应安全保存且不得记录日志
     */
    AgentTypes.Identity register(AgentTypes.Registration request);

    /**
     * 校验凭据规范格式、当前恢复代际、撤销状态和恒定时间摘要比对。
     *
     * @param request 待验证探针标识及完整身份凭据
     * @return 已通过当前代际与摘要校验的探针身份及凭据版本
     * @throws ApiException 探针凭据格式、摘要、恢复代际或撤销状态不满足认证要求
     */
    AgentTypes.Authenticated authenticate(AgentTypes.Authentication request);
}
