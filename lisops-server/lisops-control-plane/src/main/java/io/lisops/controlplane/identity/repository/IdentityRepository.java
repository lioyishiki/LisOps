package io.lisops.controlplane.identity.repository;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.identity.entity.IdentitySessionEntity;
import io.lisops.controlplane.identity.entity.IdentityUserEntity;
import io.lisops.controlplane.identity.mapper.IdentitySessionMapper;
import io.lisops.controlplane.identity.mapper.IdentityUserMapper;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import io.lisops.foundation.security.BrowserSessions;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** 读取登录与授权所需的数据库权威状态，持久化会话和失败锁定信息。 */
@Repository
public class IdentityRepository {
    private final SnowflakeIds ids;
    private final IdentityUserMapper users;
    private final IdentitySessionMapper sessions;
    /**
     * 注入数据库访问入口，所有认证与权限查询都读取该持久化权威。
     *
     * @param users 账户及权限映射
     * @param sessions 数据库会话映射
     * @param ids 使用共享数据库租约的雪花实体发号组件
     */
    public IdentityRepository(IdentityUserMapper users, IdentitySessionMapper sessions, SnowflakeIds ids) {
        this.ids = ids; this.users = users; this.sessions = sessions; }
    /**
     * 承载认证使用的内部账户状态，文本输出不包含密码摘要。
     *
     * @param id 目标用户的唯一标识
     * @param username 符合平台账户编码约束的用户名
     * @param passwordHash 内部账户使用的密码摘要，不得进入公开响应
     * @param enabled 账户是否启用
     * @param permissionVersion 账户权限版本，授权变化时递增
     * @param authenticationVersion 账户当前认证版本，推进后旧会话失效
     * @param generation 目标身份或证明绑定的恢复代际
     * @param failures 账户已累计的失败登录次数
     * @param lockedUntil 账户锁定截止时刻；未锁定时为 null
     */
    public record Account(EntityId id, String username, String passwordHash, boolean enabled, long permissionVersion,
                          long authenticationVersion, String generation, int failures, Instant lockedUntil) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "Account[id=" + id + ", credentials=REDACTED]"; }
    }

    /**
     * 按用户标识读取未删除账户的认证权威状态。
     *
     * @param id 目标用户的唯一标识
     * @return 指定未删除账户的内部快照；按标识查询未命中时为 null
     */
    public Account account(EntityId id) {
        return account(users.findActive(id));
    }
    /**
     * 锁定登录账户行，使失败计数和锁定判断在并发登录下保持一致。
     *
     * @param username 符合平台账户编码约束的用户名
     * @return 已加行锁的未删除账户；用户名未命中时为 null
     */
    public Account accountForLogin(String username) {
        return account(users.lockForLogin(username));
    }
    /**
     * 从当前用户角色关系实时汇总去重的动作权限。
     *
     * @param userId 目标用户的唯一标识
     * @return 数据库当前角色关系中去重的动作权限集合；没有动作时为空集合
     */
    public Set<String> permissions(EntityId userId) {
        return new HashSet<>(users.permissions(userId));
    }
    /**
     * 仅返回当前恢复代际中直接或经角色显式授权的有效主机。
     *
     * @param userId 目标用户的唯一标识
     * @param generation 目标身份或证明绑定的恢复代际
     * @return 当前用户在当前恢复代际被显式授权的有效主机标识集合；没有授权时为空集合
     */
    public Set<EntityId> visibleHosts(EntityId userId, String generation) {
        return new HashSet<>(users.visibleHosts(userId, generation));
    }
    /**
     * 核对数据库会话归属、代际、认证版本和有效期，不单凭 Redis 令牌放行。
     *
     * @param subject 从 Redis 会话解析的用户、代际、认证版本和会话归属
     * @param now 平台用于时限判断与持久化的当前时刻
     * @return 数据库恰有一条归属、代际、认证版本和到期条件均匹配的有效会话时为 true
     */
    public boolean sessionActive(BrowserSessions.Subject subject, Instant now) {
        return sessions.countActive(UUID.fromString(subject.sessionId()), subject, now) == 1;
    }
    /**
     * 将新会话登记为数据库权威，使用服务端时间设置八小时有效期。
     *
     * @param issued 刚签发的会话令牌、CSRF 令牌和会话标识
     * @param account 需要验证或记录登录结果的内部账户快照
     * @param now 平台用于时限判断与持久化的当前时刻
     */
    public void createSession(BrowserSessions.Issued issued, Account account, Instant now) {
        sessions.insert(new IdentitySessionEntity(new EntityId(ids.generate()), issued.sessionId(), account.id(), account.generation(),
                account.authenticationVersion(), now, now.plusSeconds(28800), null));
    }
    /**
     * 累计失败次数，第五次及之后设置十五分钟账户锁定。
     *
     * @param account 需要验证或记录登录结果的内部账户快照
     * @param now 平台用于时限判断与持久化的当前时刻
     */
    public void failedLogin(Account account, Instant now) {
        Instant unlock = account.failures() + 1 >= 5 ? now.plusSeconds(900) : null;
        users.recordFailedLogin(account.id(), unlock, now);
    }
    /**
     * 清空账户失败计数和锁定时间。
     *
     * @param userId 目标用户的唯一标识
     */
    public void clearLoginFailures(EntityId userId) {
        users.clearLoginFailures(userId);
    }
    /**
     * 在锁定已过期后清空累计失败状态，开始新的尝试周期。
     *
     * @param userId 目标用户的唯一标识
     */
    public void resetExpiredLock(EntityId userId) { clearLoginFailures(userId); }
    /**
     * 撤销指定用户拥有且尚未撤销的会话，审计由调用方事务协调。
     *
     * @param sessionId 会话标识
     * @param userId 会话所属用户
     * @param now 服务端撤销时间
     */
    public void revokeSession(UUID sessionId, EntityId userId, Instant now) { sessions.revoke(sessionId, userId, now); }

    /**
     * 将持久化实体投影为现有认证合同，未找到时保留统一凭据失败语义。
     *
     * @param user 账户实体，未找到时为 null
     * @return 包含认证所需字段的快照；实体不存在时为 null
     */
    private static Account account(IdentityUserEntity user) {
        if (user == null) return null;
        return new Account(user.id(), user.username(), user.passwordHash(), user.enabled(), user.permissionVersion(),
                user.authenticationVersion(), user.recoveryGeneration(), user.loginFailures(), user.lockedUntil());
    }
}
