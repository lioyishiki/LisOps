package io.lisops.controlplane.identity;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.foundation.http.ApiException;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class IdentityManagementService {
    private final IdentityManagementRepository repository;
    private final SecurityAccess access;
    private final PasswordHasher passwords;
    private final AuditWriter audit;
    public IdentityManagementService(IdentityManagementRepository repository, SecurityAccess access, PasswordHasher passwords, AuditWriter audit) {
        this.repository = repository; this.access = access; this.passwords = passwords; this.audit = audit;
    }
    public java.util.List<IdentityDtos.UserView> users() { access.requireAction("identity:manage"); return repository.users(access.current().recoveryGeneration()); }
    public java.util.List<IdentityDtos.RoleView> roles() { access.requireAction("identity:manage"); return repository.roles(); }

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
    @Transactional public void deleteRole(UUID roleId) {
        access.requireAction("identity:manage");
        repository.lockChanges();
        if (repository.role(roleId).builtin()) throw IdentityManagementRepository.conflict("内置角色不能删除");
        Long assignments = repository.jdbc().queryForObject("SELECT (SELECT count(*) FROM iam_user_roles WHERE role_id=?)+(SELECT count(*) FROM host_grants WHERE role_id=?)", Long.class, roleId, roleId);
        if (assignments != null && assignments > 0) throw IdentityManagementRepository.conflict("角色仍被账户或主机授权使用");
        repository.jdbc().update("DELETE FROM iam_roles WHERE id=?", roleId);
        event("identity:role-delete", roleId);
    }
    private void validateRoleAssignment(Set<UUID> roleIds) {
        for (UUID roleId : roleIds) validateActions(repository.role(roleId).actions());
    }
    private void validateActions(Set<String> actions) {
        if (!IdentityActions.ALL.containsAll(actions)) throw new IllegalArgumentException("未知动作权限");
        if (!access.current().permissions().containsAll(actions)) throw new ApiException("FORBIDDEN", "不能授予超出自身范围的动作权限", HttpStatus.FORBIDDEN);
    }
    private void event(String action, UUID target) { audit.event(access.auditActor().toString(), action, target.toString(), "SUCCESS"); }
}
