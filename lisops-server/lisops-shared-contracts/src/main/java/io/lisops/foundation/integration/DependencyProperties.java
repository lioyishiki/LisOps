package io.lisops.foundation.integration;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 聚合注册、缓存、消息、对象与时序依赖配置，所有凭据由外部注入。 */
@ConfigurationProperties("lisops.dependencies")
public record DependencyProperties(Nacos nacos, Redis redis, Broker broker, Store store,
                                   Metrics metrics, String diagnosticToken) {
    /** Nacos 注册中心的地址及外部注入身份。 */
    public record Nacos(String host, int port, String username, String password) {}
    /** Redis 连接地址、外部密码及命令超时。 */
    public record Redis(String host, int port, String password, Duration timeout) {}
    /** RabbitMQ 连接身份、虚拟主机及操作超时。 */
    public record Broker(String host, int port, String username, String password,
                         String vhost, Duration timeout) {}
    /** 对象存储原点、访问身份及调用期限。 */
    public record Store(URI endpoint, String accessKey, String secretKey, Duration timeout) {}
    /** 时序数据库 HTTP 原点及调用期限。 */
    public record Metrics(URI endpoint, Duration timeout) {}

    /** 验证完整依赖集合的地址、认证、HTTP 原点和请求超时约束。 */
    public void validate() {
        require(nacos != null && redis != null && broker != null && store != null && metrics != null,
                "lisops.dependencies required");
        endpoint(nacos.host(), nacos.port());
        endpoint(redis.host(), redis.port());
        endpoint(broker.host(), broker.port());
        secret(nacos.password(), "nacos.password");
        secret(redis.password(), "redis.password");
        secret(broker.password(), "broker.password");
        require(store.accessKey() != null && store.accessKey().matches("[A-Za-z0-9_-]{3,128}"),
                "lisops.dependencies.store.access-key invalid");
        secret(store.secretKey(), "store.secret-key");
        secret(diagnosticToken, "diagnostic-token");
        duration(redis.timeout()); duration(broker.timeout());
        duration(store.timeout()); duration(metrics.timeout());
        httpEndpoint(store.endpoint()); httpEndpoint(metrics.endpoint());
    }

    /** 要求足够长度的外部凭据，拒绝示例占位值且不回显秘密。 */
    private static void secret(String credential, String field) {
        require(credential != null && credential.length() >= 16
                && !credential.toLowerCase().contains("change")
                && !credential.startsWith("<"), "lisops.dependencies." + field + " requires a secret reference");
    }

    /** 限制依赖主机名及 TCP 端口范围。 */
    private static void endpoint(String hostname, int port) {
        require(hostname != null && hostname.matches("[a-zA-Z0-9.-]{1,253}")
                && port > 0 && port < 65536, "lisops.dependencies host/port invalid");
    }

    /** 限制依赖超时在一百毫秒到五秒之间，避免无界等待。 */
    private static void duration(Duration timeout) {
        require(timeout != null && timeout.toMillis() >= 100 && timeout.toMillis() <= 5000,
                "lisops.dependencies.timeout must be 100ms..5s");
    }

    /** 要求不带认证、查询或片段的 HTTP(S) 依赖地址。 */
    private static void httpEndpoint(URI endpoint) {
        require(endpoint != null && endpoint.getHost() != null && endpoint.getUserInfo() == null
                && endpoint.getQuery() == null && endpoint.getFragment() == null
                && ("http".equals(endpoint.getScheme()) || "https".equals(endpoint.getScheme())),
                "lisops.dependencies.endpoint must be an HTTP origin without credentials");
    }

    /** 把依赖配置约束失败转换为明确的启动参数异常。 */
    private static void require(boolean valid, String constraint) {
        if (!valid) throw new IllegalArgumentException(constraint);
    }

    /** 固定隐藏全部依赖认证配置，防止自动日志输出秘密。 */
    @Override public String toString() { return "DependencyProperties[credentials=REDACTED]"; }
}
