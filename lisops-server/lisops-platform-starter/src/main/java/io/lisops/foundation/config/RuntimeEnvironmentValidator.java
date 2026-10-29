package io.lisops.foundation.config;

import static io.lisops.foundation.config.EnvironmentConstraints.integer;
import static io.lisops.foundation.config.EnvironmentConstraints.require;
import static io.lisops.foundation.config.EnvironmentConstraints.token;

import java.util.Set;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/** 在配置绑定之前验证必要运行属性，启动失败时仅报告字段与约束。 */
public class RuntimeEnvironmentValidator implements EnvironmentPostProcessor, Ordered {
    private static final Set<String> ROLES = Set.of("api-gateway", "control-plane", "agent-gateway", "task-worker");

    /**
     * 仅校验所有角色共用的角色、实例、环境和监听配置。
     *
     * @param environment 配置数据加载后尚未绑定的最终属性环境
     * @param application 当前 Spring Boot 启动实例，回调中不修改其状态
     */
    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        require(ROLES.contains(environment.getProperty("lisops.role", "")), "lisops.role", "known role required");
        token(environment, "lisops.instance-id", "[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}");
        token(environment, "lisops.environment", "[a-z][a-z0-9-]{0,31}");
        token(environment, "lisops.http.host", "[a-zA-Z0-9.:_-]{1,253}");
        integer(environment, "lisops.http.port", 1, 65535);
    }

    /**
     * 在 Spring 配置数据加载之后执行，检查最终生效的属性来源。
     *
     * @return 配置数据后处理器顺序加一，确保检查已加载的最终属性
     */
    @Override
    public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER + 1;
    }
}
