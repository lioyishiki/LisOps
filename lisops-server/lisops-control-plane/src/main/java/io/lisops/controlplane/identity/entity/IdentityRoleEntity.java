package io.lisops.controlplane.identity.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import io.lisops.contracts.EntityId;
import java.time.Instant;

/**
 * 映射角色元数据，动作集合通过关系 Mapper 单独读取。
 *
 * @param id 角色标识
 * @param code 唯一角色编码
 * @param name 显示名称
 * @param builtin 是否内置角色，插入时为 null 以使用数据库默认值
 * @param createdAt 数据库创建时间
 * @param updatedAt 最近变更时间
 */
@TableName("iam_roles")
public record IdentityRoleEntity(@TableId(type = IdType.INPUT) EntityId id, String code, String name,
        Boolean builtin, Instant createdAt, Instant updatedAt) {}
