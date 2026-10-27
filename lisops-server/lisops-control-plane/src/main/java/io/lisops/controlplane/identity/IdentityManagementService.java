package io.lisops.controlplane.identity;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.foundation.http.ApiException;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 协调用户与角色变更、越权授予防护、会话失效和事务审计。 */
@Service
public class IdentityManagementService {
    private final IdentityManagementRepository repository;
    private final SecurityAccess access;
    private final PasswordHasher passwords;
    private final AuditWriter audit;
    /**
     * 注入身份仓储、当前权限、密码派生与审计，协调维护规则。
     *
     * @param repository 用于账户、角色和最后管理员约束的身份维护仓储
     * @param access 逐请求读取权威状态的动作与主机资源授权组件
     * @param passwords 执行密码校验、随机盐派生和摘要生成的组件
     * @param audit 写入固定标识符事件的事务审计服务
     */
    public IdentityManagementService(IdentityManagementRepository repository, SecurityAccess access, PasswordHasher passwords, AuditWriter audit) {
        this.repository = repository; this.access = access; this.passwords = passwords; this.audit = audit;
    }
    /**
     * 核对身份管理动作后查询当前恢复代际的用户。
     *
     * @return 当前恢复代际未删除用户的公开视图列表；没有用户时为空列表
     */
    public java.util.List<IdentityDtos.UserView> users() { access.requireAction("identity:manage"); return repository.users(access.current().recoveryGeneration()); }
    /**
     * 核对身份管理动作后查询角色及动作权限。
     *
     * @return 按编码稳定排序的角色和动作列表；没有角色时为空列表
     */
    public java.util.List<IdentityDtos.RoleView> roles() { access.requireAction("identity:manage"); return repository.roles(); }

    /**
     * 串行校验可授予角色，创建密码摘要、账户及角色关系并原子记录审计。
     *
     * @param submitted 新用户名、密码明文和完整角色集合
     * @return 不含密码摘要的用户状态、角色关系与权限版本视图
     * @throws ApiException 用户名已被使用
     */
    @Transactional public IdentityDtos.UserView createUser(IdentityDtos.CreateUser submitted) {
        access.requireAction("identity:manage");
        repository.lockChanges();
        validateRoleAssignment(submitted.roleIds());
        UUID id = UUID.randomUUID();
        String generation = access.current().recoveryGeneration();
        try {
            repository.jdbc().update("INSERT INTO iam_users(id,username,password_hash,recovery_generation) VALUES (?,?,?,?)",
                    id, submitted.username(), passwords.hash(submitted.password()), generation);
        } catch (DuplicateKeyException duplicate) { throw IdentityManagementRepository.conflict("用户名已存在"); }
        repository.replaceUserRoles(id, submitted.roleIds());
        event("identity:user-create", id);
        return repository.user(id, generation);
    }
    /**
     * 串行更新账户状态与角色，禁用时推进认证版本，并保护最后管理员约束。
     *
     * @param userId 目标用户的唯一标识
     * @param submitted 账户启用状态与完整角色集合
     * @return 不含密码摘要的用户状态、角色关系与权限版本视图
     */
    @Transactional public IdentityDtos.UserView updateUser(UUID userId, IdentityDtos.UpdateUser submitted) {
        access.requireAction("identity:manage");
        repository.lockChanges();
        String generation = access.current().recoveryGeneration();
        repository.user(userId, generation);
        validateRoleAssignment(submitted.roleIds());
        repository.jdbc().update("""
                UPDATE iam_users SET enabled=?,permission_version=permission_version+1,
                    authentication_version=authentication_version+CASE WHEN enabled AND NOT ? THEN 1 ELSE 0 END,
                    updated_at=CURRENT_TIMESTAMP WHERE id=?
                """, submitted.enabled(), submitted.enabled(), userId);
        repository.replaceUserRoles(userId, submitted.roleIds());
        repository.requireAdministrator(generation);
        event("identity:user-update", userId);
        return repository.user(userId, generation);
    }
    /**
     * 校验账户范围后替换密码摘要，递增认证版本使已有会话失效。
     *
     * @param userId 目标用户的唯一标识
     * @param password 待按密码策略校验或验证的密码明文，禁止记录日志
     */
    @Transactional public void resetPassword(UUID userId, String password) {
        access.requireAction("identity:manage");
        repository.lockChanges();
        repository.user(userId, access.current().recoveryGeneration());
        repository.jdbc().update("""
                UPDATE iam_users SET password_hash=?,authentication_version=authentication_version+1,
                    permission_version=permission_version+1,login_failures=0,locked_until=NULL,updated_at=CURRENT_TIMESTAMP WHERE id=?
                """, passwords.hash(password), userId);
        event("identity:password-reset", userId);
    }
    /**
     * 逻辑删除并撤销用户角色，保护最后管理员约束且与审计一起提交。
     *
     * @param userId 目标用户的唯一标识
     */
    @Transactional public void deleteUser(UUID userId) {
        access.requireAction("identity:manage");
        repository.lockChanges();
        String generation = access.current().recoveryGeneration();
        repository.user(userId, generation);
        repository.jdbc().update("""
                UPDATE iam_users SET enabled=false,deleted_at=CURRENT_TIMESTAMP,authentication_version=authentication_version+1,
                    permission_version=permission_version+1,updated_at=CURRENT_TIMESTAMP WHERE id=?
                """, userId);
        repository.replaceUserRoles(userId, Set.of());
        repository.requireAdministrator(generation);
        event("identity:user-delete", userId);
    }
    /**
     * 仅允许授予自身已有动作，创建角色与动作关系并记录审计。
     *
     * @param submitted 新角色编码、名称和完整动作集合
     * @return 指定角色的编码、名称及当前完整动作权限视图
     * @throws ApiException 角色编码已被使用
     */
    @Transactional public IdentityDtos.RoleView createRole(IdentityDtos.CreateRole submitted) {
        access.requireAction("identity:manage");
        repository.lockChanges();
        validateActions(submitted.actions());
        UUID id = UUID.randomUUID();
        try { repository.jdbc().update("INSERT INTO iam_roles(id,code,name) VALUES (?,?,?)", id, submitted.code(), submitted.name()); }
        catch (DuplicateKeyException duplicate) { throw IdentityManagementRepository.conflict("角色编码已存在"); }
        repository.replaceActions(id, submitted.actions());
        event("identity:role-create", id);
        return repository.role(id);
    }
    /**
     * 校验动作授权上界，保留管理员必要权限并保护有效管理员数量。
     *
     * @param roleId 目标角色的唯一标识
     * @param submitted 角色新名称和完整动作集合
     * @return 指定角色的编码、名称及当前完整动作权限视图
     * @throws ApiException 角色不存在、操作目标受保护或提交动作超出可授予范围
     */
    @Transactional public IdentityDtos.RoleView updateRole(UUID roleId, IdentityDtos.UpdateRole submitted) {
        access.requireAction("identity:manage");
        repository.lockChanges();
        var role = repository.role(roleId);
        validateActions(submitted.actions());
        if (role.code().equals("ADMIN") && !submitted.actions().contains("identity:manage")) throw IdentityManagementRepository.conflict("管理员角色必须保留身份管理权限");
        repository.jdbc().update("UPDATE iam_roles SET name=?,updated_at=CURRENT_TIMESTAMP WHERE id=?", submitted.name(), roleId);
        repository.replaceActions(roleId, submitted.actions());
        repository.requireAdministrator(access.current().recoveryGeneration());
        event("identity:role-update", roleId);
        return repository.role(roleId);
    }
    /**
     * 拒绝删除内置或仍被账户、主机授权引用的角色。
     *
     * @param roleId 目标角色的唯一标识
     * @throws ApiException 角色不存在、是内置角色或仍被账户使用
     */
    @Transactional public void deleteRole(UUID roleId) {
        access.requireAction("identity:manage");
        repository.lockChanges();
        if (repository.role(roleId).builtin()) throw IdentityManagementRepository.conflict("内置角色不能删除");
        Long assignments = repository.jdbc().queryForObject("SELECT (SELECT count(*) FROM iam_user_roles WHERE role_id=?)+(SELECT count(*) FROM host_grants WHERE role_id=?)", Long.class, roleId, roleId);
        if (assignments != null && assignments > 0) throw IdentityManagementRepository.conflict("角色仍被账户或主机授权使用");
        repository.jdbc().update("DELETE FROM iam_roles WHERE id=?", roleId);
        event("identity:role-delete", roleId);
    }
    /**
     * 逐个校验所分配角色的动作集合，防止通过角色间接越权授予。
     *
     * @param roleIds 用户应持有的完整角色标识集合
     */
    private void validateRoleAssignment(Set<UUID> roleIds) {
        for (UUID roleId : roleIds) validateActions(repository.role(roleId).actions());
    }
    /**
     * 只接受平台已知且当前操作者持有的动作权限。
     *
     * @param actions 角色应持有的完整动作权限集合
     * @throws IllegalArgumentException 包含平台未知的动作权限
     * @throws ApiException 尝试授予超出当前操作者自身范围的动作
     */
    private void validateActions(Set<String> actions) {
        if (!IdentityActions.ALL.containsAll(actions)) throw new IllegalArgumentException("未知动作权限");
        if (!access.current().permissions().containsAll(actions)) throw new ApiException("FORBIDDEN", "不能授予超出自身范围的动作权限", HttpStatus.FORBIDDEN);
    }
    /**
     * 使用请求中已认证的审计主体记录成功变更，避免变更后重认证影响审计归属。
     *
     * @param action 需要校验或记录的固定动作权限标识
     * @param target 审计目标的固定资源标识，不包含任意业务文本
     */
    private void event(String action, UUID target) { audit.event(access.auditActor().toString(), action, target.toString(), "SUCCESS"); }
}
