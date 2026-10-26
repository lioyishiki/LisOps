package io.lisops.agentgateway.connection;

import java.time.Instant;

/** 跨网关共享的连接租约；epoch 使用十进制字符串，避免 Redis Lua 数值精度损失。 */
public record AgentRoute(String agentId, String gatewayId, String connectionId, String epoch,
                         String leaseExpiresAt, String recoveryGeneration) {
    /** 以平台接收时间生成三十秒租约，保留连接及身份栅栏字段。 */
    public AgentRoute renewed(Instant receivedAt) {
        return new AgentRoute(agentId, gatewayId, connectionId, epoch, receivedAt.plusSeconds(30).toString(), recoveryGeneration);
    }
    /** 判断租约是否严格晚于当前时间，边界相等时视为已过期。 */
    public boolean live(Instant now) { return Instant.parse(leaseExpiresAt).isAfter(now); }
}
