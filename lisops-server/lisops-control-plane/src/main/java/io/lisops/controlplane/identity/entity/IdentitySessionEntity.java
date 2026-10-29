package io.lisops.controlplane.identity.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.UUID;

/**
 * 映射数据库会话权威，与 Redis 令牌共同约束身份有效性。
 *
 * @param sessionId 会话标识
 * @param userId 所属账户
 * @param recoveryGeneration 签发时的恢复代际
 * @param authenticationVersion 签发时的认证版本
 * @param createdAt 服务端签发时间
 * @param expiresAt 绝对到期时间
 * @param revokedAt 撤销时间，尚未撤销时为 null
 */
@TableName("iam_sessions")
public record IdentitySessionEntity(@TableId(type = IdType.INPUT) UUID sessionId, UUID userId,
        String recoveryGeneration, Long authenticationVersion, Instant createdAt, Instant expiresAt, Instant revokedAt) {}
