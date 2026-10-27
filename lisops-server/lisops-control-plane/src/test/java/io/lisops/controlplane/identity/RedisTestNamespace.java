package io.lisops.controlplane.identity;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import java.time.Duration;

/** 仅清理完整随机测试命名空间，避免误删共享 Redis 数据。 */
final class RedisTestNamespace {
    /** 禁止实例化只提供静态规则与类型定义的工具容器。 */
    private RedisTestNamespace() {}

    /**
     * 仅接受完整随机测试环境标识，扫描并删除该前缀下的键后关闭连接。
     *
     * @param environment 本次唯一的完整随机 Redis 测试环境标识
     * @throws IllegalArgumentException 待清理命名空间不是本测试生成的完整唯一环境标识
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
     * 读取明确的真实 Redis 测试连接配置，缺失时拒绝清理。
     *
     * @param name 必须存在且非空白的环境变量名称
     * @return 指定必需测试环境变量的原始非空白值
     * @throws IllegalStateException 用例所需的环境变量未配置或为空白
     */
    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing test configuration: " + name);
        return value;
    }
}
