package io.lisops.foundation.security;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import java.time.Duration;

/** 只清理由完整随机标识圈定的 Redis 测试环境，避免误删共享数据。 */
final class RedisTestNamespace {
    /** 禁止实例化测试命名空间清理工具。 */
    private RedisTestNamespace() {}

    /**
     * 验证唯一测试环境标识后分批扫描删除其命名空间，始终关闭连接和客户端。
     *
     * @param environment 项目运行环境标识，用于隔离服务注册和 Redis 键空间
     * @throws IllegalArgumentException 环境标识不符合完整唯一的认证测试命名规则
     */
    static void remove(String environment) {
        if (environment == null || !environment.matches("(session|limit|identity)-[a-f0-9]{32}")) {
            throw new IllegalArgumentException("A complete unique Redis test environment is required");
        }
        var endpoint = RedisURI.Builder.redis(required("LISOPS_TEST_REDIS_HOST"),
                Integer.parseInt(required("LISOPS_TEST_REDIS_PORT")))
                .withPassword(required("LISOPS_TEST_REDIS_PASSWORD").toCharArray())
                .withTimeout(Duration.ofSeconds(2)).build();
        var client = RedisClient.create(endpoint);
        try (var connection = client.connect()) {
            var commands = connection.sync();
            var arguments = ScanArgs.Builder.matches("lisops:" + environment + ":*").limit(100);
            ScanCursor cursor = ScanCursor.INITIAL;
            do {
                var page = commands.scan(cursor, arguments);
                if (!page.getKeys().isEmpty()) commands.del(page.getKeys().toArray(String[]::new));
                cursor = page;
            } while (!cursor.isFinished());
        } finally {
            client.shutdown();
        }
    }

    /**
     * 读取必须提供的集成环境变量，缺失时立即失败且不回显内容。
     *
     * @param name 需要读取且必须存在的外部集成测试环境变量名称
     * @return 指定测试环境变量的非空值，缺失时直接失败
     * @throws IllegalStateException 必要测试环境变量缺失或为空白
     */
    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing test configuration: " + name);
        return value;
    }
}
