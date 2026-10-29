package io.lisops.controlplane.hosts.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import io.lisops.contracts.EntityId;
import java.time.Instant;

/**
 * 映射主机分组及查询时计算的可见成员数；成员数不参与任何表写入。
 *
 * @param id 分组主键，由业务用例生成
 * @param name 已去除两端空白的分组名称
 * @param memberCount 当前查询授权范围内的有效成员数
 * @param version 数据库版本，新建时为 null
 * @param createdAt 数据库生成的创建时间
 * @param updatedAt 数据库生成的最近更新时间
 */
@TableName("host_groups")
public record HostGroupEntity(@TableId(type = IdType.INPUT) EntityId id, String name,
        @TableField(exist = false) Long memberCount, Long version, Instant createdAt, Instant updatedAt) {}
