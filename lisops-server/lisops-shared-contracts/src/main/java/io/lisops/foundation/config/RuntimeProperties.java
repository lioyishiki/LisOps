package io.lisops.foundation.config;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

// 配置记录按同一运行边界聚合；未来调用方职责分开时再拆分。
/**
 * 按运行边界聚合服务、监听、数据库和 AI 配置；调用方职责分化后再拆分。
 *
 * @param role 允许的服务角色，用于环境隔离的注册或测试配置
 * @param instanceId 当前服务实例唯一标识，用于注册及连接归属
 * @param environment 项目运行环境标识，用于隔离服务注册和 Redis 键空间
 * @param http 服务监听及注册使用的地址配置
 * @param database 数据库启用状态、隔离账号和连接及迁移配置
 * @param ai AI gRPC 地址及调用期限配置
 */
@ConfigurationProperties("lisops")
public record RuntimeProperties(String role, String instanceId, String environment,
                                Http http, Database database, Ai ai) {
    /**
     * 服务对外登记和监听所需的主机与端口。
     *
     * @param host 目标主机名或 IP 地址，显式明文例外只允许回环地址
     * @param port 目标 TCP 端口，应在 1 到 65535 之间
     */
    public record Http(String host, int port) {}
    /**
     * AI gRPC 目标地址与单次诊断调用期限。
     *
     * @param target AI gRPC 目标地址，必须显式提供主机和端口
     * @param deadline 单次 AI 诊断 RPC 的最长执行时间
     */
    public record Ai(URI target, Duration deadline) {}
    /**
     * 运行账号、独立迁移账号及连接池和迁移锁预算配置。
     *
     * @param enabled 是否启用数据库基础组件
     * @param migrate 是否在运行数据源启用前执行 schema 迁移
     * @param url 不包含用户名和密码查询项的 PostgreSQL JDBC 地址
     * @param username 外部注入的依赖或运行数据库身份
     * @param password 外部注入的依赖或数据库密码，禁止记录
     * @param migrationUsername 独立于运行账号的迁移数据库身份
     * @param migrationPassword 外部注入的迁移账号密码，禁止公开输出
     * @param schema 运行账号及迁移操作使用的目标 PostgreSQL schema 名
     * @param maximumPoolSize 运行数据库连接池最大连接数
     * @param connectionTimeout 运行连接池获取连接的最长等待时间
     * @param migrationLockTimeout 获取迁移咨询锁及数据库锁的等待预算
     */
    public record Database(boolean enabled, boolean migrate, String url, String username,
                           String password, String migrationUsername, String migrationPassword,
                           String schema, int maximumPoolSize, Duration connectionTimeout,
                           Duration migrationLockTimeout) {
        /**
         * 仅输出数据库启用和迁移开关，隐藏全部连接认证信息。
         *
         * @return 仅包含数据库启用及迁移标志、遮蔽认证配置的文本
         */
        @Override public String toString() {
            return "Database[enabled=" + enabled + ", migrate=" + migrate + ", credentials=redacted]";
        }
    }
}
