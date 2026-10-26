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

/** 为会话和认证控制提供环境隔离、超时受限且失败即拒绝的共享 Redis 访问。 */
@Component
@ConditionalOnExpression("'${lisops.role}' == 'control-plane' or '${lisops.role}' == 'api-gateway'")
public class SecurityRedis {
    private final LettuceConnectionFactory connection;
    private final StringRedisTemplate redis;
    private final String namespace;

    /** 使用外部 Redis 身份和运行环境创建共享认证客户端及命名空间。 */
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

    /** 读取认证逻辑键对应的字符串，Redis 故障统一拒绝服务。 */
    public String get(String logicalKey) { return query(() -> redis.opsForValue().get(key(logicalKey))); }
    /** 要求正存活期并保存认证状态，禁止无期限身份记录。 */
    public void put(String logicalKey, String content, long seconds) {
        if (seconds <= 0) throw new IllegalArgumentException("authentication TTL must be positive");
        query(() -> { redis.opsForValue().set(key(logicalKey), content, Duration.ofSeconds(seconds)); return null; });
    }
    /** 删除当前环境的指定认证状态。 */
    public void delete(String logicalKey) { query(() -> redis.delete(key(logicalKey))); }
    /** 读取认证记录剩余存活秒数，供会话策略判断。 */
    public long ttl(String logicalKey) { return query(() -> redis.getExpire(key(logicalKey))); }
    /** 更新指定认证记录的存活期。 */
    public void expire(String logicalKey, long seconds) { query(() -> redis.expire(key(logicalKey), Duration.ofSeconds(seconds))); }
    /** 给全部逻辑键加环境前缀后执行原子脚本，供并发身份操作使用。 */
    public <T> T eval(DefaultRedisScript<T> script, List<String> logicalKeys, String... arguments) {
        return query(() -> redis.execute(script, logicalKeys.stream().map(this::key).toList(), (Object[]) arguments));
    }
    /** 为认证逻辑键添加当前环境的项目命名空间。 */
    private String key(String logicalKey) { return namespace + logicalKey; }
    /** 统一执行 Redis 操作并将底层故障转换为安全的身份服务不可用错误。 */
    private <T> T query(Supplier<T> operation) {
        try { return operation.get(); }
        catch (DataAccessException unavailable) {
            throw new ApiException("AUTH_UNAVAILABLE", "身份服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE);
        }
    }
    /** 关闭本组件持有的 Redis 连接工厂。 */
    @PreDestroy public void close() { connection.destroy(); }
}
