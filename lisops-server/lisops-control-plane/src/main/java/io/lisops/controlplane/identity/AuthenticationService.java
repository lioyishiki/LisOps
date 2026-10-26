package io.lisops.controlplane.identity;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.SecuritySecrets;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 协调密码验证、登录限流、数据库会话权威和登录审计。 */
@Service
public class AuthenticationService {
    private final IdentityRepository identities;
    private final PasswordHasher hasher;
    private final LoginRateLimiter limiter;
    private final LoginDependencies dependencies;
    private final String unknownHash;

    /**
     * 注入认证依赖并生成未知账户替代摘要，使不存在账户同样执行密码派生。
     *
     * @param identities 实时读取账户、会话及权限权威的仓储
     * @param hasher 执行密码策略与 Argon2id 摘要验证的组件
     * @param limiter 按账户与来源原子预留登录名额的限流器
     * @param dependencies 登录流程共享的恢复权威、会话、审计和时钟依赖
     */
    public AuthenticationService(IdentityRepository identities, PasswordHasher hasher, LoginRateLimiter limiter, LoginDependencies dependencies) {
        this.identities = identities; this.hasher = hasher; this.limiter = limiter; this.dependencies = dependencies;
        unknownHash = hasher.hash(SecuritySecrets.randomToken());
    }
    /**
     * 承载服务端登录校验所需的账户、密码与来源，避免凭据进入日志。
     *
     * @param username 符合平台账户编码约束的用户名
     * @param password 待按密码策略校验或验证的密码明文，禁止记录日志
     * @param source 登录请求来源，用于独立的来源维度限流
     */
    public record LoginIdentity(String username, String password, String source) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "LoginIdentity[REDACTED]"; }
    }
    /**
     * 携带新会话与认证主体供 HTTP 边界设置 Cookie，禁止直接输出敏感文本。
     *
     * @param session 新签发会话的令牌、CSRF 信息和数据库会话标识
     * @param principal 当前请求已通过权威认证的用户、动作和恢复代际
     */
    public record LoginResult(BrowserSessions.Issued session, SecurityAccess.Principal principal) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "LoginResult[REDACTED]"; }
    }
    /** 统一公开登录失败原因，防止暴露账户存在性和锁定细节。 */
    public static class LoginRejected extends ApiException {
        /** 创建固定认证失败响应，避免区分未知账户、错密、禁用或锁定。 */
        public LoginRejected() { super("AUTH_FAILED", "账号或密码错误，或当前无法登录", HttpStatus.UNAUTHORIZED); }
    }

    /**
     * 预留限流名额并验证密码，原子保存数据库会话和审计；失败计数按拒绝异常保留。
     *
     * @param request 需要认证的用户名、密码明文和请求来源
     * @return 新签发会话及经当前权限读取形成的认证主体
     * @throws LoginRejected 账户未知、密码错误、账户不可用或仍处于锁定期
     */
    @Transactional(noRollbackFor = LoginRejected.class)
    public LoginResult login(LoginIdentity request) {
        String generation = dependencies.recovery().current().generation();
        var reservation = limiter.reserve(request.username(), request.source());
        var account = identities.accountForLogin(request.username());
        // 未知账户也执行真实派生，减少通过认证耗时推断账户是否存在的差异。
        boolean passwordMatches = hasher.matches(request.password(), account == null ? unknownHash : account.passwordHash());
        if (!eligible(account, generation) || !passwordMatches) {
            reject(account, generation);
            limiter.failed(reservation);
            throw new LoginRejected();
        }
        identities.clearLoginFailures(account.id());
        var issued = dependencies.sessions().issue(account.id(), generation, account.authenticationVersion());
        revokeIfRolledBack(issued);
        identities.createSession(issued, account, dependencies.clock().instant());
        dependencies.audit().event(account.id().toString(), "auth:login", "session", "SUCCESS");
        limiter.succeeded(reservation);
        return new LoginResult(issued, new SecurityAccess.Principal(account.id(), account.username(),
                java.util.Set.copyOf(identities.permissions(account.id())), generation));
    }

    /**
     * 校验启用状态、恢复代际与锁定边界，到达解锁时间才重置失败计数。
     *
     * @param account 指定认证状态、版本和锁定信息的内部账户快照
     * @param generation 目标身份或证明绑定的恢复代际
     * @return 账户属于当前代际、已启用且当前不处于锁定期时为 true
     */
    private boolean eligible(IdentityRepository.Account account, String generation) {
        if (account == null || !account.enabled() || !account.generation().equals(generation)) return false;
        if (account.lockedUntil() == null) return true;
        if (dependencies.clock().instant().isBefore(account.lockedUntil())) return false;
        identities.resetExpiredLock(account.id());
        return true;
    }
    /**
     * 仅对当前有效且未锁定账户累计失败，并独立记录不暴露账户存在性的拒绝审计。
     *
     * @param account 指定认证状态、版本和锁定信息的内部账户快照
     * @param generation 目标身份或证明绑定的恢复代际
     */
    private void reject(IdentityRepository.Account account, String generation) {
        if (account != null && account.enabled() && account.generation().equals(generation)
                && (account.lockedUntil() == null || !dependencies.clock().instant().isBefore(account.lockedUntil()))) {
            var refreshed = identities.accountForLogin(account.username());
            identities.failedLogin(refreshed, dependencies.clock().instant());
        }
        dependencies.audit().denied("anonymous", "auth:login", "session", "FAILURE");
    }

    /**
     * 登记事务回调，避免数据库回滚后遗留的 Redis 会话继续占用资源。
     *
     * @param issued 刚签发的会话令牌、CSRF 令牌和会话标识
     */
    private void revokeIfRolledBack(BrowserSessions.Issued issued) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            /**
             * 事务未提交时撤销新 Redis 令牌；撤销暂失败仍由缺失数据库权威阻断认证。
             *
             * @param status Spring 事务完成状态，只有 STATUS_COMMITTED 表示提交成功
             */
            @Override public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) return;
                try { dependencies.sessions().revoke(issued.token()); }
                catch (ApiException unavailable) {
                    // 数据库中缺失会话权威已足以拒绝该令牌，Redis 残留可等待有限 TTL 到期清理。
                    org.slf4j.LoggerFactory.getLogger(AuthenticationService.class).warn("event=orphan_session_cleanup_pending");
                }
            }
        });
    }
}
