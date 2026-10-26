package io.lisops.controlplane.registration;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.SecurityAccess;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecurityRedis;
import io.lisops.foundation.security.SecuritySecrets;
import java.util.List;
import java.util.UUID;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 为已授权主机签发限时一次性凭证，持久化时只保留摘要。 */
@Service
public class RegistrationCredentialIssuer {
    private static final DefaultRedisScript<Long> RATE = new DefaultRedisScript<>("""
            local attempts=redis.call('INCR',KEYS[1]);
            if attempts==1 then redis.call('PEXPIRE',KEYS[1],60000); end;
            return attempts;
            """, Long.class);
    private final RegistrationCredentialRepository credentials;
    private final SecurityAccess access;
    private final SecurityRedis redis;
    private final AuditWriter audit;

    /**
     * 注入主机授权、凭证存储、Redis 限流和事务审计依赖。
     *
     * @param credentials 保存一次性凭证摘要与主机绑定的仓储
     * @param access 逐请求读取权威状态的动作与主机资源授权组件
     * @param redis 使用当前运行环境命名空间的 Redis 安全存储
     * @param audit 写入固定标识符事件的事务审计服务
     */
    public RegistrationCredentialIssuer(RegistrationCredentialRepository credentials, SecurityAccess access,
                                        SecurityRedis redis, AuditWriter audit) {
        this.credentials = credentials;
        this.access = access;
        this.redis = redis;
        this.audit = audit;
    }

    /**
     * 验证动作与主机范围后生成随机凭证，数据库仅存摘要，明文仅本次返回。
     *
     * @param hostId 目标主机资产的唯一标识
     * @return 含生命周期元数据及本次唯一公开明文的签发响应
     */
    @Transactional
    public IssuedCredential issue(UUID hostId) {
        access.requireAction("credential:issue");
        credentials.requireActiveHost(hostId);
        access.requireHost(hostId);
        String generation = access.current().recoveryGeneration();
        requireRate(hostId, generation);
        UUID id = UUID.randomUUID();
        String secret = SecuritySecrets.randomToken();
        var requested = new RegistrationCredentialRepository.NewCredential(id, hostId,
                SecuritySecrets.sha256(secret), generation, access.current().userId());
        CredentialMetadata metadata = credentials.insert(requested);
        audit.event(access.current().userId().toString(), "credential:issue", id.toString(), "SUCCESS");
        return new IssuedCredential(metadata, "lisreg1." + generation + "." + id + "." + secret);
    }

    /**
     * 以恢复代际和主机为维度限制每分钟签发次数，限流服务失效时拒绝签发。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param generation 目标身份或证明绑定的恢复代际
     * @throws ApiException 限流结果不可用，或该主机在当前窗口的签发次数超过上限
     */
    private void requireRate(UUID hostId, String generation) {
        Long attempts = redis.eval(RATE, List.of("credential-limit:" + generation + ":" + hostId));
        if (attempts == null) throw new ApiException("AUTH_UNAVAILABLE", "身份服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE);
        if (attempts > 10) {
            audit.denied(access.current().userId().toString(), "credential:issue", hostId.toString(), "DENIED");
            throw new ApiException("CREDENTIAL_RATE_LIMITED", "注册凭证签发过于频繁，请稍后重试", HttpStatus.TOO_MANY_REQUESTS);
        }
    }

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
}
