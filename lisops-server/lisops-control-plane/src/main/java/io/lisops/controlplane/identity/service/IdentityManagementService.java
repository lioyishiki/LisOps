package io.lisops.controlplane.identity.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.identity.dto.IdentityDtos;
import io.lisops.foundation.http.ApiException;

/** 定义账户、角色和动作授予维护的调用合同，执行与事务由实现承担。 */
public interface IdentityManagementService {

    /**
     * 核对身份管理动作后查询当前恢复代际的用户。
     *
     * @return 当前恢复代际未删除用户的公开视图列表；没有用户时为空列表
     */
    java.util.List<IdentityDtos.UserView> users();

    /**
     * 核对身份管理动作后查询角色及动作权限。
     *
     * @return 按编码稳定排序的角色和动作列表；没有角色时为空列表
     */
    java.util.List<IdentityDtos.RoleView> roles();

    /**
     * 串行校验可授予角色，创建密码摘要、账户及角色关系并原子记录审计。
     *
     * @param submitted 新用户名、密码明文和完整角色集合
     * @return 不含密码摘要的用户状态、角色关系与权限版本视图
     * @throws ApiException 用户名已被使用
     */
    IdentityDtos.UserView createUser(IdentityDtos.CreateUser submitted);

    /**
     * 串行更新账户状态与角色，禁用时推进认证版本，并保护最后管理员约束。
     *
     * @param userId 目标用户的唯一标识
     * @param submitted 账户启用状态与完整角色集合
     * @return 不含密码摘要的用户状态、角色关系与权限版本视图
     */
    IdentityDtos.UserView updateUser(EntityId userId, IdentityDtos.UpdateUser submitted);

    /**
     * 校验账户范围后替换密码摘要，递增认证版本使已有会话失效。
     *
     * @param userId 目标用户的唯一标识
     * @param password 待按密码策略校验或验证的密码明文，禁止记录日志
     */
    void resetPassword(EntityId userId, String password);

    /**
     * 逻辑删除并撤销用户角色，保护最后管理员约束且与审计一起提交。
     *
     * @param userId 目标用户的唯一标识
     */
    void deleteUser(EntityId userId);

    /**
     * 仅允许授予自身已有动作，创建角色与动作关系并记录审计。
     *
     * @param submitted 新角色编码、名称和完整动作集合
     * @return 指定角色的编码、名称及当前完整动作权限视图
     * @throws ApiException 角色编码已被使用
     */
    IdentityDtos.RoleView createRole(IdentityDtos.CreateRole submitted);

    /**
     * 校验动作授权上界，保留管理员必要权限并保护有效管理员数量。
     *
     * @param roleId 目标角色的唯一标识
     * @param submitted 角色新名称和完整动作集合
     * @return 指定角色的编码、名称及当前完整动作权限视图
     * @throws ApiException 角色不存在、操作目标受保护或提交动作超出可授予范围
     */
    IdentityDtos.RoleView updateRole(EntityId roleId, IdentityDtos.UpdateRole submitted);

    /**
     * 拒绝删除内置或仍被账户、主机授权引用的角色。
     *
     * @param roleId 目标角色的唯一标识
     * @throws ApiException 角色不存在、是内置角色或仍被账户使用
     */
    void deleteRole(EntityId roleId);
}
