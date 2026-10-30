package io.lisops.controlplane.registration.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.registration.dto.RegistrationTypes.Binding;

/** 定义一次性引导凭证的事务消费与主机绑定的调用合同，执行与事务由实现承担。 */
public interface RegistrationCredentialConsumer {

    /**
     * 锁定有效主机后原子消费凭证、建立唯一绑定并写入审计，失败可整体回滚。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param submittedCredential 需要消费的完整一次性注册凭证明文
     * @return 本次消费建立的注册绑定、主机标识与恢复代际
     * @throws io.lisops.foundation.http.ApiException 凭证不是当前代际、摘要不匹配、已失效或本次原子消费未成功
     */
    Binding consume(EntityId hostId, String submittedCredential);
}
