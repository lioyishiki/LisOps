package io.lisops.foundation.persistence;

import static io.lisops.foundation.config.EnvironmentConstraints.duration;
import static io.lisops.foundation.config.EnvironmentConstraints.integer;
import static io.lisops.foundation.config.EnvironmentConstraints.require;
import static io.lisops.foundation.config.EnvironmentConstraints.secret;
import static io.lisops.foundation.config.EnvironmentConstraints.token;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/** 只为实际选择的数据库设施执行配置绑定前的严格边界校验。 */
public final class DatabaseEnvironmentValidator implements EnvironmentPostProcessor, Ordered {
    /**
     * 检查最终生效的本设施配置，不触碰其他设施字段。
     *
     * @param environment 配置数据加载后的最终属性环境
     * @param application 当前启动实例，回调不修改其状态
     */
    @Override public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (environment.getProperty("lisops.database.enabled", Boolean.class, false)) database(environment);
    }

    /**
     * 验证 PostgreSQL 地址、隔离的运行与迁移账号及连接和锁预算。
     *
     * @param environment 配置数据加载后尚未绑定的最终属性环境
     */
    private static void database(ConfigurableEnvironment environment) {
        require(environment.getProperty("lisops.database.url", "").matches("jdbc:postgresql://[^\\s]+"),
                "lisops.database.url", "PostgreSQL JDBC address required");
        require(!environment.getProperty("lisops.database.url", "").matches("(?i).*[?&](user|password)=.*"),
                "lisops.database.url", "credentials must use separate fields");
        secret(environment, "lisops.database.username");
        secret(environment, "lisops.database.password");
        token(environment, "lisops.database.schema", "[a-z][a-z0-9_]{0,62}");
        integer(environment, "lisops.database.maximum-pool-size", 1, 16);
        duration(environment, "lisops.database.connection-timeout", 250, 10000);
        duration(environment, "lisops.database.migration-lock-timeout", 1000, 60000);
        if (environment.getProperty("lisops.database.migrate", Boolean.class, false)) {
            secret(environment, "lisops.database.migration-username");
            secret(environment, "lisops.database.migration-password");
            require(!environment.getProperty("lisops.database.username", "").equals(
                    environment.getProperty("lisops.database.migration-username", "")),
                    "lisops.database.migration-username", "must differ from runtime account");
        }
    }


    /** @return 配置数据后处理器之后的固定校验顺序 */
    @Override public int getOrder() { return ConfigDataEnvironmentPostProcessor.ORDER + 1; }
}
