package io.lisops.agentgateway.connection;

import java.time.Instant;
import io.lisops.contracts.EntityId;

/**
 * 跨网关共享的连接租约；epoch 使用十进制字符串，避免 Redis Lua 数值精度损失。
 *
 * @param agentId 当前探针的协议标识
 * @param gatewayId 持有连接的网关实例标识
 * @param connectionId 单次连接的唯一标识，用于隔离迟到消息
 * @param epoch 不带前导零的十进制连接代次，保留字符串以避免转换精度损失
 * @param leaseExpiresAt 连接租约的 UTC 到期时间文本
 * @param recoveryGeneration 连接所属的可信恢复世代，参与身份栅栏比较
 */
public record AgentRoute(String agentId, String gatewayId, String connectionId, String epoch,
                         String leaseExpiresAt, String recoveryGeneration) {
    /**
     * 验证路由实体身份，随机连接标识和连接代次不参与雪花主键转换。
     *
     * @param agentId 规范正 BIGINT 十进制字符串形式的探针身份
     * @param gatewayId 当前持有连接的网关实例标识
     * @param connectionId 随机连接标识，用于隔离同一探针的不同连接
     * @param epoch 由权威分配的整数连接代次
     * @param leaseExpiresAt 平台接收时间推导的租约截止时间文本
     * @param recoveryGeneration 当前恢复世代，用于拒绝跨世代旧路由
     * @throws IllegalArgumentException 探针身份不是规范正 bigint 字符串
     */
    public AgentRoute { EntityId.parse(agentId); }

    /**
     * 以平台接收时间生成三十秒租约，保留连接及身份栅栏字段。
     *
     * @param receivedAt 平台实际收到有效消息的时间
     * @return 连接身份保持不变且到期时间为接收时间加三十秒的新路由
     */
    public AgentRoute renewed(Instant receivedAt) {
        return new AgentRoute(agentId, gatewayId, connectionId, epoch, receivedAt.plusSeconds(30).toString(), recoveryGeneration);
    }
    /**
     * 判断租约是否严格晚于当前时间，边界相等时视为已过期。
     *
     * @param now 用于判断租约有效性的当前平台时间
     * @return 租约到期时间严格晚于当前时间时为 true，边界相等视为过期
     */
    public boolean live(Instant now) { return Instant.parse(leaseExpiresAt).isAfter(now); }
}
