package io.lisops.controlplane.registration.repository;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.registration.dto.CredentialMetadata;
import io.lisops.controlplane.registration.dto.RegistrationTypes.CredentialPage;
import io.lisops.controlplane.registration.mapper.RegistrationCredentialMapper;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;

/** 持久化一次性注册凭证及主机绑定，消费时重新校验签发者权限。 */
@Repository
public class RegistrationCredentialRepository {
    private final SnowflakeIds ids;
    private final RegistrationCredentialMapper mapper;
    private final Clock clock;

    /**
     * 注入 MyBatis 映射与可替换服务端时钟，统一凭证时效判断。
     *
     * @param mapper 参与当前业务事务的 MyBatis 映射
     * @param clock 统一提供当前时刻的可替换时钟
     * @param ids 官方协调的实体雪花发号器
     */
    public RegistrationCredentialRepository(RegistrationCredentialMapper mapper, Clock clock,SnowflakeIds ids) { this.ids=ids;
        this.mapper = mapper;
        this.clock = clock;
    }

    /**
     * 为本仓储的新实体申请官方协调雪花身份，算法与节点租约由 CosId 负责。
     * @return 正 long 范围的雪花实体身份
     */
    public EntityId newIdentity() { return new EntityId(ids.generate()); }

    /**
     * 使用服务端时钟保存仅含摘要的十分钟凭证，并返回安全元数据。
     *
     * @param credential 仅含秘密摘要及签发元数据的待创建凭证
     * @return 不含凭据秘密和摘要的生命周期元数据
     * @throws ApiException 当前主机或签发用户已失效
     */
    public CredentialMetadata insert(NewCredential credential) {
        Instant issuedAt = clock.instant();
        Instant expiresAt = issuedAt.plusSeconds(600);
        if (mapper.insert(credential,issuedAt,expiresAt)!=1) throw missing();
        return metadata(credential.id(), credential.hostId());
    }

    /**
     * 共享锁定有效主机，防止凭证读取或签发与主机删除交错。
     *
     * @param hostId 目标主机资产的唯一标识
     * @throws ApiException 目标主机不存在或已删除
     */
    public void requireActiveHost(EntityId hostId) {
        List<EntityId> active = mapper.activeHost(hostId);
        if (active.isEmpty()) throw missing();
    }

    /**
     * 消费前排他锁定主机，避免并发注册在更新登记状态时产生锁升级死锁。
     *
     * @param hostId 目标主机资产的唯一标识
     * @throws ApiException 目标主机不存在或已删除
     */
    public void lockRegistrationHost(EntityId hostId) {
        List<EntityId> active=mapper.registrationHost(hostId);
        if (active.isEmpty()) throw missing();
    }

    /**
     * 只读取属于指定主机的凭证公开元数据。
     *
     * @param id 目标一次性注册凭证标识
     * @param hostId 目标主机资产的唯一标识
     * @return 不含凭据秘密和摘要的生命周期元数据
     * @throws ApiException 目标主机下不存在指定凭证
     */
    public CredentialMetadata metadata(EntityId id, EntityId hostId) {
        List<CredentialMetadata> credentials = mapper.metadata(id,hostId);
        if (credentials.isEmpty()) throw missing();
        return credentials.getFirst();
    }

    /**
     * 按签发时间和稳定标识返回主机凭证分页。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param page 从 1 开始的请求页码
     * @param size 每页记录数，业务查询上限为 100
     * @return 指定主机的凭证元数据当前页、总数与分页边界
     */
    public CredentialPage list(EntityId hostId, int page, int size) {
        Long total = mapper.count(hostId);
        List<CredentialMetadata> credentials = mapper.page(hostId,size,(page-1)*size);
        return new CredentialPage(credentials, total, page, size);
    }

    /**
     * 仅将未过期且未消费的已签发凭证改为撤销状态。
     *
     * @param id 目标一次性注册凭证标识
     * @param hostId 目标主机资产的唯一标识
     * @return 本次确实将未过期的已签发凭证改为撤销时为 true；未命中条件时为 false
     */
    public boolean revoke(EntityId id, EntityId hostId) {
        return mapper.revoke(id,hostId,clock.instant(),clock.instant()) == 1;
    }

    /**
     * 按服务端时间将已到期的已签发凭证归并为过期状态。
     *
     * @param hostId 目标主机资产的唯一标识
     */
    public void expire(EntityId hostId) {
        mapper.expire(hostId,clock.instant());
    }

    /**
     * 以单条条件更新核对凭证时效、摘要、代际以及签发者当前动作和主机授权。
     *
     * @param consumption 必须同时匹配凭证、主机、代际和摘要的原子消费条件
     * @return 凭证时效、摘要、代际和签发者当前权限均匹配且本次消费成功时为 true
     */
    public boolean consume(Consumption consumption) {
        // 签发时的授权可能已被撤销，消费条件必须再次核对当前签发者和主机权限。
        return mapper.consume(consumption) == 1;
    }

    /**
     * 只读取指定主机凭证的内部摘要，缺失时返回空值供恒定时间比较拒绝。
     *
     * @param id 目标一次性注册凭证标识
     * @param hostId 目标主机资产的唯一标识
     * @return 指定主机凭证的秘密摘要；凭证不存在或不属于该主机时为 null
     */
    public String digest(EntityId id, EntityId hostId) {
        List<String> digests = mapper.digest(id,hostId);
        return digests.isEmpty() ? null : digests.getFirst();
    }

    /**
     * 建立凭证与主机的注册绑定，唯一约束阻止重复消费形成多个绑定。
     *
     * @param credentialId 目标一次性注册凭证标识
     * @param hostId 目标主机资产的唯一标识
     * @param generation 目标身份或证明绑定的恢复代际
     * @return 本事务新创建的唯一注册绑定标识
     * @throws ApiException 凭证、主机、消费状态或恢复代际不再匹配
     */
    public EntityId bind(EntityId credentialId, EntityId hostId, String generation) {
        EntityId bindingId = new EntityId(ids.generate());
        if (mapper.bind(bindingId,credentialId,hostId,generation)!=1) throw missing();
        return bindingId;
    }

    /**
     * 对不存在或不属于该主机的注册凭证返回统一未找到错误。
     *
     * @return 错误码为 {@code NOT_FOUND} 的业务异常对象，由调用方决定何时抛出
     */
    private static ApiException missing() {
        return new ApiException("NOT_FOUND", "主机或注册凭证不存在", HttpStatus.NOT_FOUND);
    }

    /**
     * 承载待持久化凭证的摘要、主机、代际和签发者。
     *
     * @param id 目标一次性注册凭证标识
     * @param hostId 目标主机资产的唯一标识
     * @param digest 持久化的凭据 SHA-256 摘要，不是凭据明文
     * @param generation 目标身份或证明绑定的恢复代际
     * @param issuedBy 签发注册凭证的用户标识，消费时会重查其权限
     */
    public record NewCredential(EntityId id, EntityId hostId, String digest, String generation, EntityId issuedBy) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "NewCredential[digest=REDACTED]"; }
    }

    /**
     * 承载原子消费凭证时必须匹配的身份与摘要条件。
     *
     * @param id 目标一次性注册凭证标识
     * @param hostId 目标主机资产的唯一标识
     * @param generation 目标身份或证明绑定的恢复代际
     * @param digest 持久化的凭据 SHA-256 摘要，不是凭据明文
     */
    public record Consumption(EntityId id, EntityId hostId, String generation, String digest) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "Consumption[digest=REDACTED]"; }
    }

}
