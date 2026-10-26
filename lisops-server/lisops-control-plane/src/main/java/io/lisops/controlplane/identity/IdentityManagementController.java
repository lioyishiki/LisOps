package io.lisops.controlplane.identity;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 提供身份管理权限保护下的用户、角色和动作权限接口。 */
@RestController
@RequestMapping("/api/v1")
@RequiresAction("identity:manage")
public class IdentityManagementController {
    private final IdentityManagementService identities;
    /** 注入身份管理业务服务，供统一权限保护的接口调用。 */
    public IdentityManagementController(IdentityManagementService identities) { this.identities = identities; }
    /** 返回当前恢复代际中的用户列表。 */
    @GetMapping("/users") public ApiResponse<List<IdentityDtos.UserView>> users() { return ApiResponse.success(identities.users()); }
    /** 校验账户输入并创建用户及其角色关系。 */
    @PostMapping("/users") public ApiResponse<IdentityDtos.UserView> createUser(@Valid @RequestBody IdentityDtos.CreateUser submitted) { return ApiResponse.success(identities.createUser(submitted)); }
    /** 更新账户启用状态和角色集合，服务层继续检查授权上界。 */
    @PatchMapping("/users/{id}") public ApiResponse<IdentityDtos.UserView> updateUser(@PathVariable UUID id, @Valid @RequestBody IdentityDtos.UpdateUser submitted) { return ApiResponse.success(identities.updateUser(id, submitted)); }
    /** 重置指定账户密码，并使旧会话认证版本失效。 */
    @PostMapping("/users/{id}/password") public ApiResponse<Void> resetPassword(@PathVariable UUID id, @Valid @RequestBody IdentityDtos.ResetPassword submitted) { identities.resetPassword(id, submitted.password()); return ApiResponse.success(null); }
    /** 逻辑删除用户，保留至少一名有效管理员。 */
    @DeleteMapping("/users/{id}") public ApiResponse<Void> deleteUser(@PathVariable UUID id) { identities.deleteUser(id); return ApiResponse.success(null); }
    /** 返回角色及其动作权限集合。 */
    @GetMapping("/roles") public ApiResponse<List<IdentityDtos.RoleView>> roles() { return ApiResponse.success(identities.roles()); }
    /** 校验角色编码与动作集合后创建角色。 */
    @PostMapping("/roles") public ApiResponse<IdentityDtos.RoleView> createRole(@Valid @RequestBody IdentityDtos.CreateRole submitted) { return ApiResponse.success(identities.createRole(submitted)); }
    /** 更新角色名称和动作集合，禁止移除管理员必要权限。 */
    @PutMapping("/roles/{id}") public ApiResponse<IdentityDtos.RoleView> updateRole(@PathVariable UUID id, @Valid @RequestBody IdentityDtos.UpdateRole submitted) { return ApiResponse.success(identities.updateRole(id, submitted)); }
    /** 删除未被使用且非内置的角色。 */
    @DeleteMapping("/roles/{id}") public ApiResponse<Void> deleteRole(@PathVariable UUID id) { identities.deleteRole(id); return ApiResponse.success(null); }
    /** 返回平台支持的动作白名单，用于管理界面选择。 */
    @GetMapping("/permissions") public ApiResponse<Set<String>> permissions() { return ApiResponse.success(IdentityActions.ALL); }
}
