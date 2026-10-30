package io.lisops.controlplane.registration.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.registration.dto.RegistrationTypes.Binding;
import io.lisops.controlplane.registration.repository.RegistrationCredentialRepository;
import io.lisops.controlplane.registration.service.RegistrationCredentialConsumer;
import io.lisops.controlplane.registration.validation.RegistrationCredentialParser;
import io.lisops.foundation.security.SecuritySecrets;
import io.lisops.foundation.security.TrustedRecovery;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 在单次事务内消费注册凭证、建立绑定并记录审计。 */
@Service("registrationCredentialConsumer")
public class RegistrationCredentialConsumerImpl implements RegistrationCredentialConsumer {
    private final RegistrationCredentialRepository credentials;
    private final TrustedRecovery recovery;
    private final AuditWriter audit;

    /**
     * 注入凭证存储、恢复权威和审计，统一单次消费事务。
     *
     * @param credentials 保存一次性凭证摘要与主机绑定的仓储
     * @param recovery 提供已验证签名清单与当前代际的恢复权威
     * @param audit 写入固定标识符事件的事务审计服务
     */
    public RegistrationCredentialConsumerImpl(RegistrationCredentialRepository credentials, TrustedRecovery recovery, AuditWriter audit) {
        this.credentials = credentials;
        this.recovery = recovery;
        this.audit = audit;
    }

    /**
     * 锁定有效主机后原子消费凭证、建立唯一绑定并写入审计，失败可整体回滚。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param submittedCredential 需要消费的完整一次性注册凭证明文
     * @return 本次消费建立的注册绑定、主机标识与恢复代际
     * @throws io.lisops.foundation.http.ApiException 凭证不是当前代际、摘要不匹配、已失效或本次原子消费未成功
     */
    @Transactional
    public Binding consume(EntityId hostId, String submittedCredential) {
        String generation = recovery.current().generation();
        var parsed = RegistrationCredentialParser.parse(submittedCredential);
        if (!SecuritySecrets.equal(generation, parsed.recoveryGeneration())) throw RegistrationCredentialParser.invalid();
        credentials.lockRegistrationHost(hostId);
        String submittedDigest = SecuritySecrets.sha256(parsed.secret());
        if (!SecuritySecrets.equal(credentials.digest(parsed.id(), hostId), submittedDigest)) throw RegistrationCredentialParser.invalid();
        var consumption = new RegistrationCredentialRepository.Consumption(parsed.id(), hostId, generation, submittedDigest);
        if (!credentials.consume(consumption)) throw RegistrationCredentialParser.invalid();
        EntityId bindingId = credentials.bind(parsed.id(), hostId, generation);
        audit.event("agent-bootstrap", "credential:consume", parsed.id().toString(), "SUCCESS");
        return new Binding(bindingId, hostId, generation);
    }

}
