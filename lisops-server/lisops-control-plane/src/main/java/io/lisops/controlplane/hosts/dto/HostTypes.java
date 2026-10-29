package io.lisops.controlplane.hosts.dto;

import io.lisops.contracts.EntityId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

/** 定义主机资产、分组和授权的校验请求及公开响应类型。 */
public final class HostTypes {
    /** 禁止实例化只提供静态规则与类型定义的工具容器。 */
    private HostTypes() {}

    /** 明确主机资产当前支持的操作系统类型。 */
    public enum Platform { LINUX, WINDOWS }
    /** 区分尚未注册与已有探针登记的主机资产。 */
    public enum RegistrationStatus { UNREGISTERED, REGISTERED }

    /**
     * 承载主机资产公开资料、分组归属和乐观锁版本。
     *
     * @param id 主机资产的唯一标识
     * @param identifier 主机资产唯一业务标识
     * @param name 主机资产显示名称
     * @param address 待验证或持久化的主机字面地址，不进行网络解析
     * @param description 可选主机说明；创建输入为 null 时按空文本持久化
     * @param platform 目标主机或探针所属的受支持操作系统类型
     * @param registrationStatus 主机尚未注册或已有探针登记的状态
     * @param groupId 可选分组标识；null 表示不属于任何分组
     * @param version 调用方读取到的乐观锁版本，更新时必须仍然匹配
     * @param createdAt 记录创建时刻
     * @param updatedAt 记录最近一次修改时刻
     */
    public record Host(EntityId id, String identifier, String name, String address, String description,
            Platform platform, RegistrationStatus registrationStatus, EntityId groupId, long version,
            Instant createdAt, Instant updatedAt) {}

    /**
     * 约束创建主机所需的标识、地址、平台和可选分组。
     *
     * @param identifier 主机资产唯一业务标识
     */
    public record HostCreate(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._-]{0,63}") String identifier,
            @NotBlank @Size(max = 128) String name,
            @NotBlank @Size(max = 253) String address,
            @Size(max = 1000) String description,
            @NotNull Platform platform, EntityId groupId) {}

    /**
     * 携带完整资产资料与请求版本，保护并发更新。
     *
     * @param identifier 主机资产唯一业务标识
     */
    public record HostUpdate(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._-]{0,63}") String identifier,
            @NotBlank @Size(max = 128) String name,
            @NotBlank @Size(max = 253) String address,
            @Size(max = 1000) String description,
            @NotNull Platform platform, EntityId groupId, @NotNull @Min(0) Long version) {
        /**
         * 提取更新请求中的资产字段，以复用创建时的参数绑定语义。
         *
         * @return 保留资产资料但不携带版本的字段投影
         */
        public HostCreate fields() { return new HostCreate(identifier, name, address, description, platform, groupId); }
    }

    /**
     * 承载分页、稳定排序和组合过滤条件。
     *
     * @param page 从 1 开始的请求页码
     * @param size 每页记录数，业务查询上限为 100
     * @param sort 客户端排序字段，只会映射到已知白名单列
     * @param order asc 或 desc 排序方向，查询前统一校验
     * @param groupId 可选分组标识；null 表示不属于任何分组
     * @param name 可选主机名称关键词；null 或空白表示不按名称过滤
     * @param status 可选主机注册状态；null 表示不按注册状态过滤
     */
    public record HostFilter(long page, int size, String sort, String order, EntityId groupId,
            String name, RegistrationStatus status) {}

    /**
     * 承载当前页记录、总数和分页边界。
     *
     * @param <T> 当前页记录的元素类型
     * @param items 当前页的记录列表，当前页无匹配记录时为空列表
     * @param total 当前过滤范围内全部记录数量
     * @param page 从 1 开始的请求页码
     * @param size 每页记录数，业务查询上限为 100
     */
    public record Page<T>(List<T> items, long total, long page, int size) {}

    /**
     * 在批量操作中携带单个主机标识与乐观锁版本。
     *
     * @param id 主机资产的唯一标识
     * @param version 调用方读取到的乐观锁版本，更新时必须仍然匹配
     */
    public record HostVersion(@NotNull EntityId id, @NotNull @Min(0) Long version) {}
    /**
     * 限定一次批量分组的成员数，并逐个校验主机版本。
     *
     * @param hosts 批量分组中的主机标识与版本列表，最多 100 项
     * @param groupId 可选分组标识；null 表示不属于任何分组
     */
    public record BatchGroup(@NotEmpty @Size(max = 100) List<@NotNull @Valid HostVersion> hosts, EntityId groupId) {}

    /**
     * 承载分组元数据、可见成员数和乐观锁版本。
     *
     * @param id 主机分组的唯一标识
     * @param name 分组显示名称，保存时去除两端空白
     * @param memberCount 当前调用者可见的有效分组成员数量
     * @param version 调用方读取到的乐观锁版本，更新时必须仍然匹配
     * @param createdAt 记录创建时刻
     * @param updatedAt 记录最近一次修改时刻
     */
    public record Group(EntityId id, String name, long memberCount, long version,
            Instant createdAt, Instant updatedAt) {}
    /**
     * 约束新建分组名称的非空与长度。
     *
     * @param name 分组显示名称，保存时去除两端空白
     */
    public record GroupCreate(@NotBlank @Size(max = 128) String name) {}
    /**
     * 携带分组新名称和乐观锁版本。
     *
     * @param name 分组显示名称，保存时去除两端空白
     * @param version 调用方读取到的乐观锁版本，更新时必须仍然匹配
     */
    public record GroupUpdate(@NotBlank @Size(max = 128) String name, @NotNull @Min(0) Long version) {}

    /**
     * 承载用户或角色获得的主机显式授权及创建信息。
     *
     * @param id 主机授权记录的唯一标识
     * @param hostId 目标主机资产的唯一标识
     * @param userId 目标用户的唯一标识
     * @param roleId 目标角色的唯一标识
     * @param createdBy 创建当前主机授权的用户标识
     * @param createdAt 记录创建时刻
     */
    public record Grant(EntityId id, EntityId hostId, EntityId userId, EntityId roleId, EntityId createdBy, Instant createdAt) {}
    /**
     * 承载用户或角色二选一的主机授权目标。
     *
     * @param userId 目标用户的唯一标识
     * @param roleId 目标角色的唯一标识
     */
    public record GrantCreate(EntityId userId, EntityId roleId) {}
}
