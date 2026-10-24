package io.lisops.foundation.security;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.integration.DependencyProperties;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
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
@ConditionalOnExpression("'${lisops.role}' == 'control-plane' or '${lisops.role}' == 'api-gateway'")
public class SecurityRedis {
    private final LettuceConnectionFactory connection;
    private final StringRedisTemplate redis;
    private final String namespace;

    public SecurityRedis(RuntimeProperties runtime, DependencyProperties dependencies) {
        var settings = dependencies.redis();
        var server = new RedisStandaloneConfiguration(settings.host(), settings.port());
        server.setPassword(RedisPassword.of(settings.password()));
        var options = ClientOptions.builder().socketOptions(SocketOptions.builder().connectTimeout(settings.timeout()).build()).build();
        var client = LettuceClientConfiguration.builder().commandTimeout(settings.timeout()).clientOptions(options).build();
        connection = new LettuceConnectionFactory(server, client);
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        redis.afterPropertiesSet();
        namespace = "lisops:" + runtime.environment() + ":";
    }

    public String get(String logicalKey) { return query(() -> redis.opsForValue().get(key(logicalKey))); }
    public void put(String logicalKey, String content, long seconds) {
        if (seconds <= 0) throw new IllegalArgumentException("authentication TTL must be positive");
        query(() -> { redis.opsForValue().set(key(logicalKey), content, Duration.ofSeconds(seconds)); return null; });
    }
    public void delete(String logicalKey) { query(() -> redis.delete(key(logicalKey))); }
    public long ttl(String logicalKey) { return query(() -> redis.getExpire(key(logicalKey))); }
    public void expire(String logicalKey, long seconds) { query(() -> redis.expire(key(logicalKey), Duration.ofSeconds(seconds))); }
    public <T> T eval(DefaultRedisScript<T> script, List<String> logicalKeys, String... arguments) {
        return query(() -> redis.execute(script, logicalKeys.stream().map(this::key).toList(), (Object[]) arguments));
    }
    private String key(String logicalKey) { return namespace + logicalKey; }
    private <T> T query(Supplier<T> operation) {
        try { return operation.get(); }
        catch (DataAccessException unavailable) {
            throw new ApiException("AUTH_UNAVAILABLE", "身份服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE);
        }
    }
    @PreDestroy public void close() { connection.destroy(); }
}
