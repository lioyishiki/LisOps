package io.lisops.controlplane.agents.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.controlplane.agents.service.AgentRouteVerifier;
import io.lisops.foundation.security.SecurityRedis;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import org.springframework.stereotype.Component;

/** 核对 Redis 路由租约与数据库连接身份是否仍然一致。 */
@Component("agentRouteVerifier")
public class AgentRouteVerifierImpl implements AgentRouteVerifier {
    private final SecurityRedis redis;
    private final ObjectMapper json;
    private final Clock clock;
    /**
     * 注入共享 Redis、JSON 解析器和服务端租约时钟。
     *
     * @param redis 使用当前运行环境命名空间的 Redis 安全存储
     * @param json 用于内部消息编解码的 JSON 映射器
     * @param clock 统一提供当前时刻的可替换时钟
     */
    public AgentRouteVerifierImpl(SecurityRedis redis,ObjectMapper json,Clock clock) { this.redis=redis; this.json=json; this.clock=clock; }

    /**
     * 读取 Redis 路由并核对当前连接，缺失或损坏的租约一律视为无效。
     *
     * @param connection 探针、网关、连接、连接代际及恢复代际组成的栅栏
     * @return 路由存在、结构可解析且与未到期的当前连接匹配时为 true；缺失或损坏时为 false
     */
    public boolean current(AgentTypes.Connection connection) {
        String route=redis.get("agent-route:"+connection.agentId());
        if (route==null) return false;
        try { return matches(json.readTree(route),connection); }
        catch (JsonProcessingException | DateTimeParseException invalid) { return false; }
    }

    /**
     * 逐项核对路由身份和未到期租约；代际用十进制文本比较以避免精度损失。
     *
     * @param route Redis 中读取并解析的网关路由租约
     * @param connection 探针、网关、连接、连接代际及恢复代际组成的栅栏
     * @return 路由全部身份字段和十进制代际精确匹配，且租约尚未到期时为 true
     */
    private boolean matches(JsonNode route,AgentTypes.Connection connection) {
        return route.isObject() && connection.agentId().toString().equals(route.path("agentId").asText())
                && connection.gatewayId().equals(route.path("gatewayId").asText())
                && connection.connectionId().equals(route.path("connectionId").asText())
                && Long.toString(connection.connectionEpoch()).equals(route.path("epoch").asText())
                && connection.recoveryGeneration().equals(route.path("recoveryGeneration").asText())
                && clock.instant().isBefore(Instant.parse(route.path("leaseExpiresAt").asText()));
    }
}
