package io.lisops.controlplane.identity.dto;

import io.lisops.contracts.EntityId;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Set;

/** 定义用户与角色管理的输入校验及不含凭据的公开视图。 */
public final class IdentityDtos {
    /** 禁止实例化只提供静态规则与类型定义的工具容器。 */
    private IdentityDtos() {}
    /**
     * 公开用户状态、角色和权限版本，不包含密码摘要。
     *
     * @param id 目标用户的唯一标识
     * @param username 符合平台账户编码约束的用户名
     * @param enabled 账户是否启用
     * @param roleIds 用户应持有的完整角色标识集合
     * @param permissionVersion 账户权限版本，授权变化时递增
     * @param createdAt 记录创建时刻
     */
    public record UserView(EntityId id, String username, boolean enabled, Set<EntityId> roleIds, long permissionVersion, Instant createdAt) {}
    /**
     * 公开角色元数据与动作权限集合。
     *
     * @param id 目标角色的唯一标识
     * @param code 角色的稳定业务编码
     * @param name 角色显示名称
     * @param builtin 角色是否为不可删除的系统内置角色
     * @param actions 角色应持有的完整动作权限集合
     */
    public record RoleView(EntityId id, String code, String name, boolean builtin, Set<String> actions) {}
    /**
     * 约束新用户输入，密码仅供服务端派生摘要。
     *
     * @param username 符合平台账户编码约束的用户名
     */
    public record CreateUser(@NotBlank @Pattern(regexp = "[a-z0-9][a-z0-9_.-]{2,63}") String username,
                             @NotNull @Size(max = 256) String password, @NotNull @Size(max = 32) Set<@NotNull EntityId> roleIds) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "CreateUser[REDACTED]"; }
    }
    /**
     * 承载账户启用状态及完整角色集合。
     *
     * @param enabled 账户是否启用
     * @param roleIds 用户应持有的完整角色标识集合
     */
    public record UpdateUser(@NotNull Boolean enabled, @NotNull @Size(max = 32) Set<@NotNull EntityId> roleIds) {}
    /**
     * 承载需要按密码策略重新校验的新密码，文本输出必须脱敏。
     *
     * @param password 待按密码策略校验或验证的密码明文，禁止记录日志
     */
    public record ResetPassword(@NotNull @Size(max = 256) String password) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "ResetPassword[REDACTED]"; }
    }
    /**
     * 约束角色编码、名称与受支持的动作集合。
     *
     * @param code 角色的稳定业务编码
     */
    public record CreateRole(@NotBlank @Pattern(regexp = "[A-Z][A-Z0-9_]{2,63}") String code,
                             @NotBlank @Size(max = 128) String name, @NotNull @Size(max = 10) Set<@NotBlank String> actions) {}
    /**
     * 承载角色名称及替换后的完整动作集合。
     *
     * @param name 角色显示名称
     * @param actions 角色应持有的完整动作权限集合
     */
    public record UpdateRole(@NotBlank @Size(max = 128) String name, @NotNull @Size(max = 10) Set<@NotBlank String> actions) {}

    /**
     * 承载经过当前请求权威验证的用户身份、权限和恢复代际。
     *
     * @param userId 目标用户的唯一标识
     * @param username 符合平台账户编码约束的用户名
     * @param permissions 当前认证主体持有的动作权限集合
     * @param recoveryGeneration 该身份或连接绑定的恢复代际
     */
    public record Principal(EntityId userId, String username, Set<String> permissions, String recoveryGeneration) {}
}
