package io.lisops.controlplane.registration.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.registration.dto.CredentialMetadata;
import io.lisops.controlplane.registration.dto.RegistrationTypes;
import io.lisops.foundation.http.ApiException;

/** 定义注册凭证元数据查询与撤销的调用合同，执行与事务由实现承担。 */
public interface RegistrationCredentialService {

    /**
     * 验证主机授权和分页边界，归并过期状态后以可重复读事务查询分页。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param page 从 1 开始的请求页码
     * @param size 每页记录数，业务查询上限为 100
     * @return 指定主机的不含秘密凭证元数据当前页与总数
     * @throws ApiException 页码或每页数量超出注册凭证查询允许范围
     */
    RegistrationTypes.CredentialPage list(EntityId hostId, int page, int size);

    /**
     * 验证主机范围并归并过期状态，再返回凭证元数据。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param id 目标一次性注册凭证标识
     * @return 不含凭据秘密和摘要的生命周期元数据
     */
    CredentialMetadata detail(EntityId hostId, EntityId id);

    /**
     * 幂等处理已撤销凭证，只允许已签发状态转换，首次成功转换才记录审计。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param id 目标一次性注册凭证标识
     * @return 不含凭据秘密和摘要的生命周期元数据
     * @throws ApiException 凭证已经不能撤销，或并发变化使本次撤销未生效
     */
    CredentialMetadata revoke(EntityId hostId, EntityId id);
}
