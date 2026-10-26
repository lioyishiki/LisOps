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

@Component
public final class RouteLeaseRepository {
    private static final String CURRENT = "local raw=redis.call('GET',KEYS[1]); if not raw then return 0 end; "
            + "local old=cjson.decode(raw); local new=cjson.decode(ARGV[1]); "
            + "if old.epoch~=new.epoch or old.connectionId~=new.connectionId or old.gatewayId~=new.gatewayId "
            + "or old.recoveryGeneration~=new.recoveryGeneration then return 0 end; ";
    private static final DefaultRedisScript<Long> REGISTER = new DefaultRedisScript<>(
            "local raw=redis.call('GET',KEYS[1]); local new=cjson.decode(ARGV[1]); if raw then "
            + "local old=cjson.decode(raw); if string.len(old.epoch)>string.len(new.epoch) or "
            + "(string.len(old.epoch)==string.len(new.epoch) and old.epoch>=new.epoch) then return 0 end end; "
            + "redis.call('SET',KEYS[1],ARGV[1],'PX',30000); return 1", Long.class);
    private static final DefaultRedisScript<Long> RENEW = new DefaultRedisScript<>(
            CURRENT + "redis.call('SET',KEYS[1],ARGV[1],'PX',30000); return 1", Long.class);
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>(
            CURRENT + "return redis.call('DEL',KEYS[1])", Long.class);
    private final LettuceConnectionFactory connection;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final String namespace;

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

    public boolean register(AgentRoute route) { return compareAndSet(REGISTER, route); }
    public boolean renew(AgentRoute route) { return compareAndSet(RENEW, route); }
    public boolean release(AgentRoute route) { return compareAndSet(RELEASE, route); }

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

    public boolean isCurrent(AgentRoute expected) {
        AgentRoute current = current(expected.agentId());
        return current != null && current.gatewayId().equals(expected.gatewayId())
                && current.connectionId().equals(expected.connectionId()) && current.epoch().equals(expected.epoch())
                && current.recoveryGeneration().equals(expected.recoveryGeneration());
    }

    private boolean compareAndSet(DefaultRedisScript<Long> operation, AgentRoute route) {
        validate(route);
        try { return Long.valueOf(1).equals(redis.execute(operation, List.of(key(route.agentId())), json.writeValueAsString(route))); }
        catch (DataAccessException | JsonProcessingException unavailable) { throw unavailable(); }
    }

    private String key(String agentId) {
        if (agentId == null || !agentId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) throw unavailable();
        return namespace + agentId;
    }

    private static void validate(AgentRoute route) {
        try {
            if (!route.epoch().matches("[1-9][0-9]{0,15}") || Long.parseLong(route.epoch()) > 9007199254740991L
                    || !route.gatewayId().matches("[A-Za-z0-9._:-]{1,128}")
                    || !route.connectionId().matches("[A-Za-z0-9._:-]{1,128}")
                    || !route.recoveryGeneration().matches("[A-Za-z0-9_-]{43}")) throw unavailable();
            Instant.parse(route.leaseExpiresAt());
        } catch (IllegalArgumentException | NullPointerException | java.time.format.DateTimeParseException invalid) { throw unavailable(); }
    }

    private static ApiException unavailable() { return new ApiException("AGENT_ROUTE_UNAVAILABLE", "探针路由暂时不可用", HttpStatus.SERVICE_UNAVAILABLE); }
    @PreDestroy public void close() { connection.destroy(); }
}
