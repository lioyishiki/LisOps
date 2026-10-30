package io.lisops.controlplane.identity.controller;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.identity.dto.IdentityDtos;
import io.lisops.controlplane.identity.service.IdentityManagementService;
import io.lisops.controlplane.identity.validation.IdentityActions;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Set;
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
    /**
     * 注入身份管理业务服务，供统一权限保护的接口调用。
     *
     * @param identities 账户与角色维护业务服务
     */
    public IdentityManagementController(IdentityManagementService identities) { this.identities = identities; }
    /**
     * 返回当前恢复代际中的用户列表。
     *
     * @return 成功响应，其中 data 为当前恢复代际未删除用户的公开视图列表；没有用户时为空列表
     */
    @GetMapping("/users") public ApiResponse<List<IdentityDtos.UserView>> users() { return ApiResponse.success(identities.users()); }
    /**
     * 校验账户输入并创建用户及其角色关系。
     *
     * @param submitted 新用户名、密码明文和完整角色集合
     * @return 成功响应，其中 data 为不含密码摘要的用户状态、角色关系与权限版本视图
     */
    @PostMapping("/users") public ApiResponse<IdentityDtos.UserView> createUser(@Valid @RequestBody IdentityDtos.CreateUser submitted) { return ApiResponse.success(identities.createUser(submitted)); }
    /**
     * 更新账户启用状态和角色集合，服务层继续检查授权上界。
     *
     * @param id 目标用户的唯一标识
     * @param submitted 账户启用状态与完整角色集合
     * @return 成功响应，其中 data 为不含密码摘要的用户状态、角色关系与权限版本视图
     */
    @PatchMapping("/users/{id}") public ApiResponse<IdentityDtos.UserView> updateUser(@PathVariable EntityId id, @Valid @RequestBody IdentityDtos.UpdateUser submitted) { return ApiResponse.success(identities.updateUser(id, submitted)); }
    /**
     * 重置指定账户密码，并使旧会话认证版本失效。
     *
     * @param id 目标用户的唯一标识
     * @param submitted 指定账户的新密码明文
     * @return 操作成功响应，其中 data 为 null
     */
    @PostMapping("/users/{id}/password") public ApiResponse<Void> resetPassword(@PathVariable EntityId id, @Valid @RequestBody IdentityDtos.ResetPassword submitted) { identities.resetPassword(id, submitted.password()); return ApiResponse.success(null); }
    /**
     * 逻辑删除用户，保留至少一名有效管理员。
     *
     * @param id 目标用户的唯一标识
     * @return 操作成功响应，其中 data 为 null
     */
    @DeleteMapping("/users/{id}") public ApiResponse<Void> deleteUser(@PathVariable EntityId id) { identities.deleteUser(id); return ApiResponse.success(null); }
    /**
     * 返回角色及其动作权限集合。
     *
     * @return 成功响应，其中 data 为按编码稳定排序的角色和动作列表；没有角色时为空列表
     */
    @GetMapping("/roles") public ApiResponse<List<IdentityDtos.RoleView>> roles() { return ApiResponse.success(identities.roles()); }
    /**
     * 校验角色编码与动作集合后创建角色。
     *
     * @param submitted 新角色编码、名称和完整动作集合
     * @return 成功响应，其中 data 为指定角色的编码、名称及当前完整动作权限视图
     */
    @PostMapping("/roles") public ApiResponse<IdentityDtos.RoleView> createRole(@Valid @RequestBody IdentityDtos.CreateRole submitted) { return ApiResponse.success(identities.createRole(submitted)); }
    /**
     * 更新角色名称和动作集合，禁止移除管理员必要权限。
     *
     * @param id 目标角色的唯一标识
     * @param submitted 角色新名称和完整动作集合
     * @return 成功响应，其中 data 为指定角色的编码、名称及当前完整动作权限视图
     */
    @PutMapping("/roles/{id}") public ApiResponse<IdentityDtos.RoleView> updateRole(@PathVariable EntityId id, @Valid @RequestBody IdentityDtos.UpdateRole submitted) { return ApiResponse.success(identities.updateRole(id, submitted)); }
    /**
     * 删除未被使用且非内置的角色。
     *
     * @param id 目标角色的唯一标识
     * @return 操作成功响应，其中 data 为 null
     */
    @DeleteMapping("/roles/{id}") public ApiResponse<Void> deleteRole(@PathVariable EntityId id) { identities.deleteRole(id); return ApiResponse.success(null); }
    /**
     * 返回平台支持的动作白名单，用于管理界面选择。
     *
     * @return 包含平台支持的完整动作权限白名单的成功响应
     */
    @GetMapping("/permissions") public ApiResponse<Set<String>> permissions() { return ApiResponse.success(IdentityActions.ALL); }
}
