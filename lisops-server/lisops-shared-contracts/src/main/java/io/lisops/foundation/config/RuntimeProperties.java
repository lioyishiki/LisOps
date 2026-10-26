package io.lisops.foundation.config;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

// 配置记录按同一运行边界聚合；未来调用方职责分开时再拆分。
/** 按运行边界聚合服务、监听、数据库和 AI 配置；调用方职责分化后再拆分。 */
@ConfigurationProperties("lisops")
public record RuntimeProperties(String role, String instanceId, String environment,
                                Http http, Database database, Ai ai) {
    /** 服务对外登记和监听所需的主机与端口。 */
    public record Http(String host, int port) {}
    /** AI gRPC 目标地址与单次诊断调用期限。 */
    public record Ai(URI target, Duration deadline) {}
    /** 运行账号、独立迁移账号及连接池和迁移锁预算配置。 */
    public record Database(boolean enabled, boolean migrate, String url, String username,
                           String password, String migrationUsername, String migrationPassword,
                           String schema, int maximumPoolSize, Duration connectionTimeout,
                           Duration migrationLockTimeout) {
        /** 仅输出数据库启用和迁移开关，隐藏全部连接认证信息。 */
        @Override public String toString() {
            return "Database[enabled=" + enabled + ", migrate=" + migrate + ", credentials=redacted]";
        }
    }
}
