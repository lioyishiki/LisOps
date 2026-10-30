package io.lisops.controlplane.hosts.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.hosts.dto.HostTypes;
import java.time.Instant;

/**
 * 映射 hosts 表；新建时保留空版本和时间，由数据库生成默认值。
 *
 * @param id 主机主键，由业务用例生成
 * @param identifier 主机唯一业务标识
 * @param name 已规范化的显示名称
 * @param address 主机字面地址
 * @param description 已将空值归一为空文本的说明
 * @param platform 受支持的操作系统类型
 * @param registrationStatus 注册状态，新建时使用数据库默认值
 * @param groupId 所属分组，null 表示未分组
 * @param version 数据库版本，新建时为 null
 * @param createdAt 数据库生成的创建时间
 * @param updatedAt 数据库生成的最近更新时间
 */
@TableName("hosts")
public record HostEntity(@TableId(type = IdType.INPUT) EntityId id, String identifier, String name,
        String address, String description, HostTypes.Platform platform, HostTypes.RegistrationStatus registrationStatus,
        EntityId groupId, Long version, Instant createdAt, Instant updatedAt) {}
