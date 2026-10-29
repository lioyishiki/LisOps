package io.lisops.controlplane.registration.dto;

import io.lisops.contracts.EntityId;
import java.util.List;

/** 保存注册凭证生命周期的数据合同。 */
public final class RegistrationTypes {
    /** 工具式数据合同不能实例化。 */
    private RegistrationTypes() {}

    /**
     * 记录一次性注册凭证消费后建立的主机与恢复代际绑定。
     *
     * @param id 目标一次性注册凭证标识
     * @param hostId 目标主机资产的唯一标识
     * @param recoveryGeneration 该身份或连接绑定的恢复代际
     */
    public record Binding(EntityId id, EntityId hostId, String recoveryGeneration) {}

    /**
     * 仅在签发响应携带一次性明文，文本输出须隐藏秘密。
     *
     * @param metadata 不含凭据明文或摘要的生命周期元数据
     * @param secret 只在本次签发响应公开的高熵凭据秘密
     */
    public record IssuedCredential(CredentialMetadata metadata, String secret) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "IssuedCredential[secret=REDACTED]"; }
    }

    /**
     * 承载不含秘密的注册凭证分页元数据。
     *
     * @param items 当前页的记录列表，当前页无匹配记录时为空列表
     * @param total 当前过滤范围内全部记录数量
     * @param page 从 1 开始的请求页码
     * @param size 每页记录数，业务查询上限为 100
     */
    public record CredentialPage(List<CredentialMetadata> items, long total, int page, int size) {}
}
