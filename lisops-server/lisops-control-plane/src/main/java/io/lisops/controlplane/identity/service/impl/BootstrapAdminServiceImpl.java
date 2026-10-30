package io.lisops.controlplane.identity.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.identity.repository.IdentityManagementRepository;
import io.lisops.controlplane.identity.service.BootstrapAdminService;
import io.lisops.controlplane.identity.validation.PasswordHasher;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import io.lisops.foundation.security.TrustedRecovery;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 在数据库锁内仅为尚无账户的平台创建首位管理员。 */
@Service("bootstrapAdminService")
public class BootstrapAdminServiceImpl implements BootstrapAdminService {
    private final SnowflakeIds ids;
    private final IdentityManagementRepository identities;
    private final PasswordHasher passwords;
    private final TrustedRecovery recovery;
    private final AuditWriter audit;
    /**
     * 注入身份持久化、密码派生、恢复权威和审计服务。
     *
     * @param identities 账户初始化及全局身份变更锁仓储
     * @param passwords 执行密码校验、随机盐派生和摘要生成的组件
     * @param recovery 提供已验证签名清单与当前代际的恢复权威
     * @param audit 写入固定标识符事件的事务审计服务
     * @param ids 使用共享数据库租约的雪花实体发号组件
     */
    public BootstrapAdminServiceImpl(IdentityManagementRepository identities, PasswordHasher passwords, TrustedRecovery recovery, AuditWriter audit, SnowflakeIds ids) {
        this.ids = ids;
        this.identities = identities; this.passwords = passwords; this.recovery = recovery; this.audit = audit;
    }
    /**
     * 仅当用户表完全为空时允许执行首次管理员初始化。
     *
     * @return 用户表完全为空、允许创建首位管理员时为 true
     */
    public boolean requiresInitialization() { return identities.requiresInitialization(); }

    /**
     * 以事务级锁串行化初始化，防止多实例重复创建首位管理员或覆盖已有账户。
     *
     * @param username 符合平台账户编码约束的用户名
     * @param password 待按密码策略校验或验证的密码明文，禁止记录日志
     * @return 本事务实际创建首位管理员时为 true；已有账户时为 false 且不覆盖原账户
     * @throws IllegalArgumentException 首次管理员用户名不符合平台编码约束
     */
    @Transactional public boolean initialize(String username, String password) {
        identities.lockChanges();
        if (!requiresInitialization()) return false;
        if (username == null || !username.matches("[a-z0-9][a-z0-9_.-]{2,63}")) throw new IllegalArgumentException("bootstrap username invalid");
        EntityId userId = new EntityId(ids.generate());
        String generation = recovery.current().generation();
        identities.insertUser(userId, username, passwords.hash(password), generation);
        identities.assignAdministrator(userId);
        audit.event(userId.toString(), "identity:bootstrap", userId.toString(), "SUCCESS");
        return true;
    }
}
