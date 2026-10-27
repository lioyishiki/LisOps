package io.lisops.agentgateway.connection;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.integration.DependencyProperties;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 通过 Redis 原子脚本维护连接租约，保证旧连接不能续租、覆盖或删除新连接。 */
@Component
public final class RouteLeaseRepository {
    private static final String CURRENT = "local raw=redis.call('GET',KEYS[1]); if not raw then return 0 end; "
            + "local old=cjson.decode(raw); local new=cjson.decode(ARGV[1]); "
            + "if old.epoch~=new.epoch or old.connectionId~=new.connectionId or old.gatewayId~=new.gatewayId "
            + "or old.recoveryGeneration~=new.recoveryGeneration then return 0 end; ";
    // 代次始终保留十进制字符串，按长度及字典序比较，避免 Lua/cjson 数值转换或重编码丢失精度。
    private static final DefaultRedisScript<Long> REGISTER = new DefaultRedisScript<>(
            "local raw=redis.call('GET',KEYS[1]); local new=cjson.decode(ARGV[1]); if raw then "
            + "local old=cjson.decode(raw); if string.len(old.epoch)>string.len(new.epoch) or "
            + "(string.len(old.epoch)==string.len(new.epoch) and old.epoch>=new.epoch) then return 0 end end; "
            + "redis.call('SET',KEYS[1],ARGV[1],'PX',30000); return 1", Long.class);
    // 续租和删除都先核对完整连接身份，迟到的旧心跳或关闭回调不能改变新租约。
    private static final DefaultRedisScript<Long> RENEW = new DefaultRedisScript<>(
            CURRENT + "redis.call('SET',KEYS[1],ARGV[1],'PX',30000); return 1", Long.class);
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>(
            CURRENT + "return redis.call('DEL',KEYS[1])", Long.class);
    private final LettuceConnectionFactory connection;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final String namespace;

    /**
     * 按运行环境创建路由命名空间及受连接和命令超时限制的 Redis 客户端。
     *
     * @param runtime 当前服务角色、实例和运行边界配置
     * @param dependencies 外部依赖地址、身份及有界超时配置
     * @param json 项目使用的 JSON 编码器；严格边界按需复制配置
     */
    public RouteLeaseRepository(RuntimeProperties runtime, DependencyProperties dependencies, ObjectMapper json) {
        this.json = json;
        namespace = "lisops:" + runtime.environment() + ":agent-route:";
        var settings = dependencies.redis();
        var server = new RedisStandaloneConfiguration(settings.host(), settings.port());
        server.setPassword(RedisPassword.of(settings.password()));
        var options = ClientOptions.builder().socketOptions(SocketOptions.builder().connectTimeout(settings.timeout()).build()).build();
        var client = LettuceClientConfiguration.builder().commandTimeout(settings.timeout()).clientOptions(options)
                .shutdownTimeout(Duration.ofMillis(100)).build();
        connection = new LettuceConnectionFactory(server, client);
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection); redis.afterPropertiesSet();
    }

    /**
     * 仅允许更大代次原子登记新路由，并设置三十秒过期。
     *
     * @param route 需要验证或维护的完整连接租约
     * @return 本次路由代次严格更新并完成登记时为 true；已有不小于该代次的路由时为 false
     */
    public boolean register(AgentRoute route) { return compareAndSet(REGISTER, route); }
    /**
     * 仅当完整连接身份仍匹配时刷新租约，缺失路由不会被旧心跳重建。
     *
     * @param route 需要验证或维护的完整连接租约
     * @return 共享路由仍精确属于该连接并续期成功时为 true；缺失或身份不匹配时为 false
     */
    public boolean renew(AgentRoute route) { return compareAndSet(RENEW, route); }
    /**
     * 仅删除完整连接身份匹配的租约，避免旧关闭回调误删新连接。
     *
     * @param route 需要验证或维护的完整连接租约
     * @return 共享路由仍精确属于该连接并删除成功时为 true；缺失或不匹配时为 false
     */
    public boolean release(AgentRoute route) { return compareAndSet(RELEASE, route); }

    /**
     * 读取并验证未过期路由；无记录或已过期返回空值，损坏数据与依赖错误拒绝服务。
     *
     * @param agentId 当前探针的协议标识
     * @return 属于指定探针且未过期的合法路由；记录缺失或过期时为 null
     * @throws ApiException 共享路由损坏、所属探针不匹配或 Redis 访问失败
     */
    public AgentRoute current(String agentId) {
        try {
            String serialized = redis.opsForValue().get(key(agentId));
            if (serialized == null) return null;
            AgentRoute route = json.readValue(serialized, AgentRoute.class);
            validate(route);
            if (!agentId.equals(route.agentId())) throw unavailable();
            return route.live(Instant.now()) ? route : null;
        } catch (DataAccessException | JsonProcessingException invalid) { throw unavailable(); }
    }

    /**
     * 检查给定连接与共享路由的网关、连接、代次及恢复世代是否完全一致。
     *
     * @param expected 需要精确匹配网关、连接、代次和恢复世代的路由身份
     * @return 共享路由与期望路由的网关、连接、代次及恢复世代全部一致时为 true
     */
    public boolean isCurrent(AgentRoute expected) {
        AgentRoute current = current(expected.agentId());
        return current != null && current.gatewayId().equals(expected.gatewayId())
                && current.connectionId().equals(expected.connectionId()) && current.epoch().equals(expected.epoch())
                && current.recoveryGeneration().equals(expected.recoveryGeneration());
    }

    /**
     * 验证路由后执行指定原子操作，统一隐藏 Redis 与 JSON 内部错误。
     *
     * @param operation 维护当前路由租约的指定原子脚本
     * @param route 需要验证或维护的完整连接租约
     * @return Redis 原子操作返回 1 时为 true，其它未生效结果为 false
     * @throws ApiException 路由身份格式、序列化或 Redis 原子操作失败
     */
    private boolean compareAndSet(DefaultRedisScript<Long> operation, AgentRoute route) {
        validate(route);
        try { return Long.valueOf(1).equals(redis.execute(operation, List.of(key(route.agentId())), json.writeValueAsString(route))); }
        catch (DataAccessException | JsonProcessingException unavailable) { throw unavailable(); }
    }

    /**
     * 校验探针标识并拼接环境隔离的路由键。
     *
     * @param agentId 当前探针的协议标识
     * @return 带当前环境 agent-route 命名空间的 Redis 键
     * @throws ApiException 探针标识缺失或不符合路由键允许字符约束
     */
    private String key(String agentId) {
        if (agentId == null || !agentId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) throw unavailable();
        return namespace + agentId;
    }

    /**
     * 检查租约的代次、网关、连接、恢复世代和到期时间，拒绝损坏路由。
     *
     * @param route 需要验证或维护的完整连接租约
     * @throws ApiException 路由代次、网关、连接、恢复世代或到期时间不符合契约
     */
    private static void validate(AgentRoute route) {
        try {
            if (!route.epoch().matches("[1-9][0-9]{0,15}") || Long.parseLong(route.epoch()) > 9007199254740991L
                    || !route.gatewayId().matches("[A-Za-z0-9._:-]{1,128}")
                    || !route.connectionId().matches("[A-Za-z0-9._:-]{1,128}")
                    || !route.recoveryGeneration().matches("[A-Za-z0-9_-]{43}")) throw unavailable();
            Instant.parse(route.leaseExpiresAt());
        } catch (IllegalArgumentException | NullPointerException | java.time.format.DateTimeParseException invalid) { throw unavailable(); }
    }

    /**
     * 创建统一路由不可用错误，不向外暴露 Redis 连接信息。
     *
     * @return 固定 AGENT_ROUTE_UNAVAILABLE 服务不可用异常，尚未抛出
     */
    private static ApiException unavailable() { return new ApiException("AGENT_ROUTE_UNAVAILABLE", "探针路由暂时不可用", HttpStatus.SERVICE_UNAVAILABLE); }
    /** 关闭本仓库持有的 Redis 连接工厂。 */
    @PreDestroy public void close() { connection.destroy(); }
}
