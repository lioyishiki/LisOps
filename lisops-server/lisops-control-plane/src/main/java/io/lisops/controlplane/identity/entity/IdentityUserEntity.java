package io.lisops.controlplane.identity.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import io.lisops.contracts.EntityId;
import java.time.Instant;

/**
 * 映射账户权威状态，插入时以 null 保留数据库默认值，日志不输出密码摘要。
 *
 * @param id 账户标识
 * @param username 账户编码
 * @param passwordHash 密码摘要，仅供认证
 * @param enabled 账户启用状态
 * @param permissionVersion 权限版本
 * @param authenticationVersion 认证版本
 * @param recoveryGeneration 恢复代际
 * @param loginFailures 连续登录失败次数
 * @param lockedUntil 锁定截止时间，未锁定时为 null
 * @param deletedAt 逻辑删除时间，未删除时为 null
 * @param createdAt 数据库创建时间
 * @param updatedAt 最近变更时间
 */
@TableName("iam_users")
public record IdentityUserEntity(@TableId(type = IdType.INPUT) EntityId id, String username, String passwordHash,
        Boolean enabled, Long permissionVersion, Long authenticationVersion, String recoveryGeneration,
        Integer loginFailures, Instant lockedUntil, Instant deletedAt, Instant createdAt, Instant updatedAt) {
    /**
     * 防止不可变实体的默认文本输出泄露认证凭据。
     *
     * @return 仅含账户标识的脱敏文本
     */
    @Override public String toString() { return "IdentityUserEntity[id=" + id + ", credentials=REDACTED]"; }
}
