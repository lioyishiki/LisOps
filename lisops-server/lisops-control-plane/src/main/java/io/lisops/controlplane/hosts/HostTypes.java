package io.lisops.controlplane.hosts;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 定义主机资产、分组和授权的校验请求及公开响应类型。 */
public final class HostTypes {
    /** 禁止实例化只提供静态规则与类型定义的工具容器。 */
    private HostTypes() {}

    /** 明确主机资产当前支持的操作系统类型。 */
    public enum Platform { LINUX, WINDOWS }
    /** 区分尚未注册与已有探针登记的主机资产。 */
    public enum RegistrationStatus { UNREGISTERED, REGISTERED }

    /** 承载主机资产公开资料、分组归属和乐观锁版本。 */
    public record Host(UUID id, String identifier, String name, String address, String description,
            Platform platform, RegistrationStatus registrationStatus, UUID groupId, long version,
            Instant createdAt, Instant updatedAt) {}

    /** 约束创建主机所需的标识、地址、平台和可选分组。 */
    public record HostCreate(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._-]{0,63}") String identifier,
            @NotBlank @Size(max = 128) String name,
            @NotBlank @Size(max = 253) String address,
            @Size(max = 1000) String description,
            @NotNull Platform platform, UUID groupId) {}

    /** 携带完整资产资料与请求版本，保护并发更新。 */
    public record HostUpdate(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._-]{0,63}") String identifier,
            @NotBlank @Size(max = 128) String name,
            @NotBlank @Size(max = 253) String address,
            @Size(max = 1000) String description,
            @NotNull Platform platform, UUID groupId, @NotNull @Min(0) Long version) {
        /** 提取更新请求中的资产字段，以复用创建时的参数绑定语义。 */
        HostCreate fields() { return new HostCreate(identifier, name, address, description, platform, groupId); }
    }

    /** 承载分页、稳定排序和组合过滤条件。 */
    public record HostFilter(long page, int size, String sort, String order, UUID groupId,
            String name, RegistrationStatus status) {}

    /** 承载当前页记录、总数和分页边界。 */
    public record Page<T>(List<T> items, long total, long page, int size) {}

    /** 在批量操作中携带单个主机标识与乐观锁版本。 */
    public record HostVersion(@NotNull UUID id, @NotNull @Min(0) Long version) {}
    /** 限定一次批量分组的成员数，并逐个校验主机版本。 */
    public record BatchGroup(@NotEmpty @Size(max = 100) List<@NotNull @Valid HostVersion> hosts, UUID groupId) {}

    /** 承载分组元数据、可见成员数和乐观锁版本。 */
    public record Group(UUID id, String name, long memberCount, long version,
            Instant createdAt, Instant updatedAt) {}
    /** 约束新建分组名称的非空与长度。 */
    public record GroupCreate(@NotBlank @Size(max = 128) String name) {}
    /** 携带分组新名称和乐观锁版本。 */
    public record GroupUpdate(@NotBlank @Size(max = 128) String name, @NotNull @Min(0) Long version) {}

    /** 承载用户或角色获得的主机显式授权及创建信息。 */
    public record Grant(UUID id, UUID hostId, UUID userId, UUID roleId, UUID createdBy, Instant createdAt) {}
    /** 承载用户或角色二选一的主机授权目标。 */
    public record GrantCreate(UUID userId, UUID roleId) {}
}
