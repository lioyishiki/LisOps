package io.lisops.foundation.integration;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 聚合注册、缓存、消息、对象与时序依赖配置，所有凭据由外部注入。
 *
 * @param nacos 注册中心地址及外部提供的访问身份
 * @param redis Redis 地址、外部密码及命令期限
 * @param broker 消息代理的外部身份、虚拟主机与操作期限
 * @param store 对象存储原点、外部访问身份及请求期限
 * @param metrics 时序数据库地址与调用期限
 * @param diagnosticToken 外部注入的独立内部诊断令牌
 */
@ConfigurationProperties("lisops.dependencies")
public record DependencyProperties(Nacos nacos, Redis redis, Broker broker, Store store,
                                   Metrics metrics, String diagnosticToken) {
    /**
     * Nacos 注册中心的地址及外部注入身份。
     *
     * @param host 目标主机名或 IP 地址，显式明文例外只允许回环地址
     * @param port 目标 TCP 端口，应在 1 到 65535 之间
     * @param username 外部注入的依赖或运行数据库身份
     * @param password 外部注入的依赖或数据库密码，禁止记录
     */
    public record Nacos(String host, int port, String username, String password) {}
    /**
     * Redis 连接地址、外部密码及命令超时。
     *
     * @param host 目标主机名或 IP 地址，显式明文例外只允许回环地址
     * @param port 目标 TCP 端口，应在 1 到 65535 之间
     * @param password 外部注入的依赖或数据库密码，禁止记录
     * @param timeout 本次显式设置的有界等待或过期时长
     */
    public record Redis(String host, int port, String password, Duration timeout) {}
    /**
     * RabbitMQ 连接身份、虚拟主机及操作超时。
     *
     * @param host 目标主机名或 IP 地址，显式明文例外只允许回环地址
     * @param port 目标 TCP 端口，应在 1 到 65535 之间
     * @param username 外部注入的依赖或运行数据库身份
     * @param password 外部注入的依赖或数据库密码，禁止记录
     * @param vhost 消息代理虚拟主机，用于隔离消息资源
     * @param timeout 本次显式设置的有界等待或过期时长
     */
    public record Broker(String host, int port, String username, String password,
                         String vhost, Duration timeout) {}
    /**
     * 对象存储原点、访问身份及调用期限。
     *
     * @param endpoint 不携带凭据的目标 HTTP(S) 依赖地址
     * @param accessKey 外部注入的对象存储访问标识
     * @param secretKey 外部注入的对象存储秘密访问键
     * @param timeout 本次显式设置的有界等待或过期时长
     */
    public record Store(URI endpoint, String accessKey, String secretKey, Duration timeout) {}
    /**
     * 时序数据库 HTTP 原点及调用期限。
     *
     * @param endpoint 不携带凭据的目标 HTTP(S) 依赖地址
     * @param timeout 本次显式设置的有界等待或过期时长
     */
    public record Metrics(URI endpoint, Duration timeout) {}

    /** 验证显式要求的完整依赖集合，供完整配置边界测试使用。 */
    public void validate() {
        require(nacos != null && redis != null && broker != null && store != null && metrics != null,
                "lisops.dependencies required");
        validateNacos();
        validateRedis();
        validateBroker();
        validateStore();
        validateMetrics();
        validateDiagnosticToken();
    }

    /** 验证所有运行角色共用的独立诊断令牌。 */
    public void validateDiagnosticToken() { secret(diagnosticToken, "diagnostic-token"); }

    /** 仅在选择发现设施时验证注册地址与外部密码。 */
    public void validateNacos() {
        require(nacos != null, "lisops.dependencies.nacos required");
        endpoint(nacos.host(), nacos.port());
        secret(nacos.password(), "nacos.password");
    }

    /** 仅在选择缓存设施时验证连接地址、外部密码和期限。 */
    public void validateRedis() {
        require(redis != null, "lisops.dependencies.redis required");
        endpoint(redis.host(), redis.port());
        secret(redis.password(), "redis.password");
        duration(redis.timeout());
    }

    /** 仅在选择消息设施时验证连接地址、外部密码和期限。 */
    public void validateBroker() {
        require(broker != null, "lisops.dependencies.broker required");
        endpoint(broker.host(), broker.port());
        secret(broker.password(), "broker.password");
        duration(broker.timeout());
    }

    /** 仅在选择对象设施时验证原点、外部身份和期限。 */
    public void validateStore() {
        require(store != null, "lisops.dependencies.store required");
        require(store.accessKey() != null && store.accessKey().matches("[A-Za-z0-9_-]{3,128}"),
                "lisops.dependencies.store.access-key invalid");
        secret(store.secretKey(), "store.secret-key");
        duration(store.timeout());
        httpEndpoint(store.endpoint());
    }

    /** 仅在选择时序设施时验证无认证原点和有界期限。 */
    public void validateMetrics() {
        require(metrics != null, "lisops.dependencies.metrics required");
        duration(metrics.timeout());
        httpEndpoint(metrics.endpoint());
    }

    /**
     * 要求足够长度的外部凭据，拒绝示例占位值且不回显秘密。
     *
     * @param credential 必须来自外部注入且不能是占位值的依赖秘密
     * @param field 当前校验的运行配置属性名
     */
    private static void secret(String credential, String field) {
        require(credential != null && credential.length() >= 16
                && !credential.toLowerCase().contains("change")
                && !credential.startsWith("<"), "lisops.dependencies." + field + " requires a secret reference");
    }

    /**
     * 限制依赖主机名及 TCP 端口范围。
     *
     * @param hostname 目标服务主机名，不从浏览器请求选择任意目标
     * @param port 目标 TCP 端口，应在 1 到 65535 之间
     */
    private static void endpoint(String hostname, int port) {
        require(hostname != null && hostname.matches("[a-zA-Z0-9.-]{1,253}")
                && port > 0 && port < 65536, "lisops.dependencies host/port invalid");
    }

    /**
     * 限制依赖超时在一百毫秒到五秒之间，避免无界等待。
     *
     * @param timeout 允许范围为一百毫秒至五秒的依赖调用期限
     */
    private static void duration(Duration timeout) {
        require(timeout != null && timeout.toMillis() >= 100 && timeout.toMillis() <= 5000,
                "lisops.dependencies.timeout must be 100ms..5s");
    }

    /**
     * 要求不带认证、查询或片段的 HTTP(S) 依赖地址。
     *
     * @param endpoint 不携带凭据的目标 HTTP(S) 依赖地址
     */
    private static void httpEndpoint(URI endpoint) {
        require(endpoint != null && endpoint.getHost() != null && endpoint.getUserInfo() == null
                && endpoint.getQuery() == null && endpoint.getFragment() == null
                && ("http".equals(endpoint.getScheme()) || "https".equals(endpoint.getScheme())),
                "lisops.dependencies.endpoint must be an HTTP origin without credentials");
    }

    /**
     * 把依赖配置约束失败转换为明确的启动参数异常。
     *
     * @param valid 是否已通过调用方要求的校验
     * @param constraint 可以公开输出且不包含配置值的约束说明
     * @throws IllegalArgumentException 依赖地址、身份或超时不满足指定约束
     */
    private static void require(boolean valid, String constraint) {
        if (!valid) throw new IllegalArgumentException(constraint);
    }

    /**
     * 固定隐藏全部依赖认证配置，防止自动日志输出秘密。
     *
     * @return 隐藏全部外部依赖认证材料的固定诊断文本
     */
    @Override public String toString() { return "DependencyProperties[credentials=REDACTED]"; }
}
