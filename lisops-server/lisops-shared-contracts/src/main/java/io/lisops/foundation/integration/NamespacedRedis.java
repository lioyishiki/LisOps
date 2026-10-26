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

/** 按运行环境隔离 Redis 文档和哈希操作，以严格格式、有界 TTL 和统一错误保护缓存边界。 */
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

    /**
     * 验证环境命名空间并建立严格文档编解码器与独立 Redis 客户端。
     *
     * @param runtime 当前服务角色、实例和运行边界配置
     * @param dependencies 外部依赖地址、身份及有界超时配置
     * @param json 项目使用的 JSON 编码器；严格边界按需复制配置
     */
    @Autowired
    public NamespacedRedis(RuntimeProperties runtime, DependencyProperties dependencies, ObjectMapper json) {
        this(runtime.environment(), dependencies.redis(), json);
    }

    /**
     * 验证环境命名空间并建立严格文档编解码器与独立 Redis 客户端。
     *
     * @param environment 项目运行环境标识，用于隔离服务注册和 Redis 键空间
     * @param configuration 外部 Redis 地址、密码及命令超时
     * @param json 项目使用的 JSON 编码器；严格边界按需复制配置
     */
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

    /**
     * 创建同时受连接及命令期限限制的 Redis 连接工厂。
     *
     * @param configuration 外部 Redis 地址、密码及命令超时
     * @return 已初始化且受连接和命令期限限制的 Redis 连接工厂
     */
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

    /**
     * 创建同依赖配置但使用独立环境前缀的客户端，调用方负责关闭。
     *
     * @param environment 项目运行环境标识，用于隔离服务注册和 Redis 键空间
     * @return 使用同一依赖配置及新环境前缀的独立客户端，调用方负责关闭
     */
    public NamespacedRedis forEnvironment(String environment) {
        return new NamespacedRedis(environment, configuration, json);
    }

    /**
     * 校验存活期及文档契约后写入版本化 JSON。
     *
     * @param logicalKey 不含环境前缀的受限缓存或认证逻辑键
     * @param document 受文本字节数和修订范围约束的缓存文档
     * @param ttl 大于零且最多一天的文档存活期，至少能表示一毫秒
     */
    public void putDocument(String logicalKey, RedisDocument document, Duration ttl) {
        validateTtl(ttl);
        String serialized = codec.encode(document);
        execute(() -> redis.opsForValue().set(key(logicalKey), serialized, ttl));
    }

    /**
     * 读取并严格解码版本化文档，键缺失返回空值，损坏内容明确拒绝。
     *
     * @param logicalKey 不含环境前缀的受限缓存或认证逻辑键
     * @return 通过严格版本契约验证的文档；键不存在时为 null
     */
    public RedisDocument getDocument(String logicalKey) {
        String serialized = query(() -> redis.opsForValue().get(key(logicalKey)));
        return serialized == null ? null : codec.decode(serialized);
    }

    /**
     * 以原子脚本替换哈希内容并设置过期，避免字段与 TTL 分步写入。
     *
     * @param logicalKey 不含环境前缀的受限缓存或认证逻辑键
     * @param document 受文本字节数和修订范围约束的缓存文档
     * @param ttl 大于零且最多一天的文档存活期，至少能表示一毫秒
     * @throws ApiException 原子哈希写入未确认生效，或访问失败
     */
    public void putHash(String logicalKey, RedisDocument document, Duration ttl) {
        validateTtl(ttl);
        RedisDocumentCodec.validate(document);
        Long applied = query(() -> redis.execute(WRITE_HASH, List.of(key(logicalKey)), RedisDocumentCodec.FORMAT,
                document.text(), Integer.toString(document.revision()), Long.toString(ttl.toMillis())));
        if (!Long.valueOf(1).equals(applied)) throw unavailable();
    }

    /**
     * 读取固定格式哈希并验证，空哈希表示键缺失。
     *
     * @param logicalKey 不含环境前缀的受限缓存或认证逻辑键
     * @return 通过固定字段契约验证的文档；哈希不存在或为空时为 null
     */
    public RedisDocument getHash(String logicalKey) {
        Map<String, String> fields = query(() -> redis.<String, String>opsForHash().entries(key(logicalKey)));
        return fields.isEmpty() ? null : codec.decodeHash(fields);
    }

    /**
     * 删除当前环境的指定缓存逻辑键。
     *
     * @param logicalKey 不含环境前缀的受限缓存或认证逻辑键
     */
    public void delete(String logicalKey) { execute(() -> redis.delete(key(logicalKey))); }

    /**
     * 借用连接执行 PING 并立即释放探测连接。
     *
     * @return Redis 明确响应 PONG 时为 true，访问失败以异常体现
     */
    public boolean available() {
        return query(() -> {
            try (var probe = connection.getConnection()) { return "PONG".equals(probe.ping()); }
        });
    }

    /**
     * 执行无返回值缓存操作，将访问故障映射为统一不可用错误。
     *
     * @param command 需要在统一缓存错误边界中执行的写操作
     * @throws ApiException 底层缓存写操作访问失败
     */
    private void execute(Runnable command) {
        try {
            command.run();
        } catch (DataAccessException unavailable) {
            throw unavailable();
        }
    }

    /**
     * 执行缓存查询，将访问故障映射为统一不可用错误。
     *
     * @param <T> 缓存查询操作原样返回的结果类型
     * @param query 需要经过统一访问错误映射的查询函数
     * @return 查询函数的原始返回值，是否为 null 由具体查询语义决定
     * @throws ApiException 底层缓存查询访问失败
     */
    private <T> T query(Supplier<T> query) {
        try {
            return query.get();
        } catch (DataAccessException unavailable) {
            throw unavailable();
        }
    }

    /**
     * 创建稳定缓存服务错误，不暴露后端连接信息。
     *
     * @return 固定 REDIS_UNAVAILABLE 服务不可用异常，尚未抛出
     */
    private static ApiException unavailable() {
        return new ApiException("REDIS_UNAVAILABLE", "缓存服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE);
    }

    /**
     * 校验逻辑键允许字符并添加环境命名空间。
     *
     * @param logicalKey 不含环境前缀的受限缓存或认证逻辑键
     * @return 经过字符校验并带项目环境前缀的完整 Redis 键
     * @throws IllegalArgumentException 逻辑键缺失或不符合受限字符和长度要求
     */
    private String key(String logicalKey) {
        if (logicalKey == null || !logicalKey.matches("[a-zA-Z0-9_.-]{1,128}"))
            throw new IllegalArgumentException("redis key invalid");
        return namespace(environment) + logicalKey;
    }

    /**
     * 校验环境标识并生成项目级隔离前缀。
     *
     * @param environment 项目运行环境标识，用于隔离服务注册和 Redis 键空间
     * @return 格式为 lisops:环境: 的项目隔离前缀
     * @throws IllegalArgumentException 环境名缺失或不满足项目命名空间规则
     */
    private static String namespace(String environment) {
        if (environment == null || !environment.matches("[a-z][a-z0-9-]{0,63}"))
            throw new IllegalArgumentException("redis environment invalid");
        return "lisops:" + environment + ":";
    }

    /**
     * 要求毫秒级正存活期且不超过一天，禁止永久或向下舍入为零的缓存项。
     *
     * @param ttl 大于零且最多一天的文档存活期，至少能表示一毫秒
     * @throws IllegalArgumentException 存活期缺失、非正、超过一天或不能表示至少一毫秒
     */
    private static void validateTtl(Duration ttl) {
        if (ttl == null || ttl.isNegative() || ttl.isZero() || ttl.compareTo(Duration.ofDays(1)) > 0 || ttl.toMillis() < 1)
            throw new IllegalArgumentException("redis ttl must be positive and <=1d");
    }

    /** 关闭该环境客户端持有的连接工厂。 */
    @Override @PreDestroy public void close() { connection.destroy(); }
}
