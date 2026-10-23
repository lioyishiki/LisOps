package io.lisops.foundation.integration;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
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
public class NamespacedRedis implements AutoCloseable {
    private static final DefaultRedisScript<Long> WRITE_HASH = new DefaultRedisScript<>(
            "redis.call('DEL', KEYS[1]); redis.call('HSET', KEYS[1], 'format', ARGV[1], 'text', ARGV[2], 'revision', ARGV[3]); "
                    + "redis.call('PEXPIRE', KEYS[1], ARGV[4]); return 1", Long.class);
    private final String environment;
    private final DependencyProperties.Redis configuration;
    private final ObjectMapper json;
    private final LettuceConnectionFactory connection;
    private final StringRedisTemplate redis;
    private final RedisDocumentCodec codec;

    @Autowired
    public NamespacedRedis(RuntimeProperties runtime, DependencyProperties dependencies, ObjectMapper json) {
        this(runtime.environment(), dependencies.redis(), json);
    }

    private NamespacedRedis(String environment, DependencyProperties.Redis configuration, ObjectMapper json) {
        namespace(environment);
        this.environment = environment;
        this.configuration = configuration;
        this.json = json;
        codec = new RedisDocumentCodec(json);
        connection = connectionFactory(configuration);
        redis = new StringRedisTemplate(connection);
        redis.afterPropertiesSet();
    }

    private static LettuceConnectionFactory connectionFactory(DependencyProperties.Redis configuration) {
        var server = new RedisStandaloneConfiguration(configuration.host(), configuration.port());
        server.setPassword(RedisPassword.of(configuration.password()));
        var options = ClientOptions.builder().socketOptions(SocketOptions.builder()
                .connectTimeout(configuration.timeout()).build()).build();
        var client = LettuceClientConfiguration.builder().commandTimeout(configuration.timeout())
                .clientOptions(options).shutdownTimeout(Duration.ofMillis(100)).build();
        var connection = new LettuceConnectionFactory(server, client);
        connection.afterPropertiesSet();
        return connection;
    }

    public NamespacedRedis forEnvironment(String environment) {
        return new NamespacedRedis(environment, configuration, json);
    }

    public void putDocument(String logicalKey, RedisDocument document, Duration ttl) {
        validateTtl(ttl);
        String serialized = codec.encode(document);
        execute(() -> redis.opsForValue().set(key(logicalKey), serialized, ttl));
    }

    public RedisDocument getDocument(String logicalKey) {
        String serialized = query(() -> redis.opsForValue().get(key(logicalKey)));
        return serialized == null ? null : codec.decode(serialized);
    }

    public void putHash(String logicalKey, RedisDocument document, Duration ttl) {
        validateTtl(ttl);
        RedisDocumentCodec.validate(document);
        Long applied = query(() -> redis.execute(WRITE_HASH, List.of(key(logicalKey)), RedisDocumentCodec.FORMAT,
                document.text(), Integer.toString(document.revision()), Long.toString(ttl.toMillis())));
        if (!Long.valueOf(1).equals(applied)) throw unavailable();
    }

    public RedisDocument getHash(String logicalKey) {
        Map<String, String> fields = query(() -> redis.<String, String>opsForHash().entries(key(logicalKey)));
        return fields.isEmpty() ? null : codec.decodeHash(fields);
    }

    public void delete(String logicalKey) { execute(() -> redis.delete(key(logicalKey))); }

    public boolean available() {
        return query(() -> {
            try (var probe = connection.getConnection()) { return "PONG".equals(probe.ping()); }
        });
    }

    private void execute(Runnable command) {
        try {
            command.run();
        } catch (DataAccessException unavailable) {
            throw unavailable();
        }
    }

    private <T> T query(Supplier<T> query) {
        try {
            return query.get();
        } catch (DataAccessException unavailable) {
            throw unavailable();
        }
    }

    private static ApiException unavailable() {
        return new ApiException("REDIS_UNAVAILABLE", "缓存服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE);
    }

    private String key(String logicalKey) {
        if (logicalKey == null || !logicalKey.matches("[a-zA-Z0-9_.-]{1,128}"))
            throw new IllegalArgumentException("redis key invalid");
        return namespace(environment) + logicalKey;
    }

    private static String namespace(String environment) {
        if (environment == null || !environment.matches("[a-z][a-z0-9-]{0,63}"))
            throw new IllegalArgumentException("redis environment invalid");
        return "lisops:" + environment + ":";
    }

    private static void validateTtl(Duration ttl) {
        if (ttl == null || ttl.isNegative() || ttl.isZero() || ttl.compareTo(Duration.ofDays(1)) > 0 || ttl.toMillis() < 1)
            throw new IllegalArgumentException("redis ttl must be positive and <=1d");
    }

    @Override @PreDestroy public void close() { connection.destroy(); }
}
