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

    /**
     * 使用外部 Redis 身份和运行环境创建共享认证客户端及命名空间。
     *
     * @param runtime 当前服务角色、实例和运行边界配置
     * @param dependencies 外部依赖地址、身份及有界超时配置
     */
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

    /**
     * 读取认证逻辑键对应的字符串，Redis 故障统一拒绝服务。
     *
     * @param logicalKey 不含环境前缀的受限缓存或认证逻辑键
     * @return 当前环境逻辑键的字符串值，键缺失时为 null
     */
    public String get(String logicalKey) { return query(() -> redis.opsForValue().get(key(logicalKey))); }
    /**
     * 要求正存活期并保存认证状态，禁止无期限身份记录。
     *
     * @param logicalKey 不含环境前缀的受限缓存或认证逻辑键
     * @param content 需要共享保存的认证状态字符串
     * @param seconds 认证记录的存活秒数
     * @throws IllegalArgumentException 认证状态存活秒数不是正数
     */
    public void put(String logicalKey, String content, long seconds) {
        if (seconds <= 0) throw new IllegalArgumentException("authentication TTL must be positive");
        query(() -> { redis.opsForValue().set(key(logicalKey), content, Duration.ofSeconds(seconds)); return null; });
    }
    /**
     * 删除当前环境的指定认证状态。
     *
     * @param logicalKey 不含环境前缀的受限缓存或认证逻辑键
     */
    public void delete(String logicalKey) { query(() -> redis.delete(key(logicalKey))); }
    /**
     * 读取认证记录剩余存活秒数，供会话策略判断。
     *
     * @param logicalKey 不含环境前缀的受限缓存或认证逻辑键
     * @return Redis 剩余 TTL 秒数；键不存在为 -2，无期限为 -1
     */
    public long ttl(String logicalKey) { return query(() -> redis.getExpire(key(logicalKey))); }
    /**
     * 更新指定认证记录的存活期。
     *
     * @param logicalKey 不含环境前缀的受限缓存或认证逻辑键
     * @param seconds 认证记录的存活秒数
     */
    public void expire(String logicalKey, long seconds) { query(() -> redis.expire(key(logicalKey), Duration.ofSeconds(seconds))); }
    /**
     * 给全部逻辑键加环境前缀后执行原子脚本，供并发身份操作使用。
     *
     * @param <T> Redis 原子脚本在客户端声明的结果类型
     * @param script 需要在当前环境认证命名空间执行的原子脚本
     * @param logicalKeys 需要统一添加环境前缀的脚本逻辑键列表
     * @param arguments 传给 Redis 脚本的字符串实参数组
     * @return Redis 脚本返回的声明类型结果；空值语义由具体脚本契约决定
     */
    public <T> T eval(DefaultRedisScript<T> script, List<String> logicalKeys, String... arguments) {
        return query(() -> redis.execute(script, logicalKeys.stream().map(this::key).toList(), (Object[]) arguments));
    }
    /**
     * 为认证逻辑键添加当前环境的项目命名空间。
     *
     * @param logicalKey 不含环境前缀的受限缓存或认证逻辑键
     * @return 添加 lisops:环境: 前缀的认证状态完整键
     */
    private String key(String logicalKey) { return namespace + logicalKey; }
    /**
     * 统一执行 Redis 操作并将底层故障转换为安全的身份服务不可用错误。
     *
     * @param <T> 认证状态查询函数的原始返回类型
     * @param operation 需要经过统一访问错误映射的查询函数
     * @return 操作成功时返回查询函数的原始值，null 语义由调用方查询决定
     * @throws ApiException Redis 操作失败，不能使用本地身份状态代替共享状态
     */
    private <T> T query(Supplier<T> operation) {
        try { return operation.get(); }
        catch (DataAccessException unavailable) {
            throw new ApiException("AUTH_UNAVAILABLE", "身份服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE);
        }
    }
    /** 关闭本组件持有的 Redis 连接工厂。 */
    @PreDestroy public void close() { connection.destroy(); }
}
