package io.lisops.controlplane.hosts.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import io.lisops.contracts.EntityId;
import java.time.Instant;

/**
 * 映射绑定恢复代际的显式主机授权，创建时刻统一由数据库生成。
 *
 * @param id 授权主键
 * @param hostId 获授权主机标识
 * @param userId 直接获授权用户；角色授权时为 null
 * @param roleId 获授权角色；用户授权时为 null
 * @param recoveryGeneration 授权生效的恢复代际
 * @param createdBy 创建授权的主体
 * @param createdAt 数据库生成的授权创建时间
 */
@TableName("host_grants")
public record HostGrantEntity(@TableId(type = IdType.INPUT) EntityId id, EntityId hostId, EntityId userId, EntityId roleId,
        String recoveryGeneration, EntityId createdBy, Instant createdAt) {}
