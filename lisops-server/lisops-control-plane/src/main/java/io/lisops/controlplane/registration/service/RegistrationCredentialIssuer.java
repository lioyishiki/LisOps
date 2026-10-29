package io.lisops.controlplane.registration.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.registration.dto.RegistrationTypes.IssuedCredential;

/** 定义主机授权范围内的一次性凭证签发的调用合同，执行与事务由实现承担。 */
public interface RegistrationCredentialIssuer {

    /**
     * 验证动作与主机范围后生成随机凭证，数据库仅存摘要，明文仅本次返回。
     *
     * @param hostId 目标主机资产的唯一标识
     * @return 含生命周期元数据及本次唯一公开明文的签发响应
     */
    IssuedCredential issue(EntityId hostId);
}
