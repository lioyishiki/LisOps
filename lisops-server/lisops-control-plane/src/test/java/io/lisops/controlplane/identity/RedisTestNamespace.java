package io.lisops.controlplane.identity;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import java.time.Duration;

final class RedisTestNamespace {
    private RedisTestNamespace() {}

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

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing test configuration: " + name);
        return value;
    }
}
