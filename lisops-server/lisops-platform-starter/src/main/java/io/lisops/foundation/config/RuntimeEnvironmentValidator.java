package io.lisops.foundation.config;

import java.net.URI;
import java.time.Duration;
import java.util.Set;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/** 在配置绑定之前验证必要运行属性，启动失败时仅报告字段与约束。 */
public class RuntimeEnvironmentValidator implements EnvironmentPostProcessor, Ordered {
    private static final Set<String> ROLES = Set.of("api-gateway", "control-plane", "agent-gateway", "task-worker");

    /**
     * 校验角色、实例、环境、监听和 AI 配置；启用数据库时再验证数据库边界。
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
        duration(environment, "lisops.ai.deadline", 1, 10000);
        aiTarget(environment.getProperty("lisops.ai.target", ""));
        if (environment.getProperty("lisops.database.enabled", Boolean.class, false)) {
            database(environment);
        }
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

    /**
     * 要求显式主机和端口的 HTTP(S) 原点，禁止把认证、查询或路径放入 AI 目标。
     *
     * @param address 待校验的 AI 服务目标地址
     * @throws IllegalStateException AI 地址不满足明确协议、主机、端口及无附加内容约束
     */
    private static void aiTarget(String address) {
        try {
            URI target = URI.create(address);
            require(("http".equals(target.getScheme()) || "https".equals(target.getScheme())) && target.getHost() != null
                    && target.getPort() > 0 && target.getPort() <= 65535 && target.getUserInfo() == null
                    && target.getQuery() == null && target.getFragment() == null
                    && (target.getPath() == null || target.getPath().isEmpty()),
                    "lisops.ai.target", "http(s) host and explicit port required");
        } catch (IllegalArgumentException invalidAddress) {
            throw invalid("lisops.ai.target", "http(s) host and explicit port required");
        }
    }

    /**
     * 读取并校验整数字段的闭区间，格式错误只暴露字段约束。
     *
     * @param environment 配置数据加载后尚未绑定的最终属性环境
     * @param field 当前校验的运行配置属性名
     * @param minimum 允许的最小字段值，边界包含该值
     * @param maximum 允许的最大字段值，边界包含该值
     * @throws IllegalStateException 配置无法解析为整数或超出字段闭区间
     */
    private static void integer(ConfigurableEnvironment environment, String field, int minimum, int maximum) {
        try {
            int configured = Integer.parseInt(environment.getProperty(field, ""));
            require(configured >= minimum && configured <= maximum, field, "out of permitted range");
        } catch (NumberFormatException invalidNumber) {
            throw invalid(field, "integer required");
        }
    }

    /**
     * 解析配置时长并限制毫秒范围，拒绝负值、溢出及非法格式。
     *
     * @param environment 配置数据加载后尚未绑定的最终属性环境
     * @param field 当前校验的运行配置属性名
     * @param minimum 允许的最小毫秒数，包含边界
     * @param maximum 允许的最大毫秒数，包含边界
     * @throws IllegalStateException 时长格式非法、溢出或超出字段毫秒范围
     */
    private static void duration(ConfigurableEnvironment environment, String field, long minimum, long maximum) {
        try {
            Duration configured = DurationStyle.detectAndParse(environment.getProperty(field, ""));
            require(configured.toMillis() >= minimum && configured.toMillis() <= maximum,
                    field, "duration outside permitted range");
        } catch (IllegalArgumentException | ArithmeticException invalidDuration) {
            throw invalid(field, "bounded duration required");
        }
    }

    /**
     * 拒绝空值、常见占位符及未解析引用，避免以示例凭据启动。
     *
     * @param environment 配置数据加载后尚未绑定的最终属性环境
     * @param field 当前校验的运行配置属性名
     */
    private static void secret(ConfigurableEnvironment environment, String field) {
        String configured = environment.getProperty(field, "").strip();
        String normalized = configured.toLowerCase(java.util.Locale.ROOT);
        require(!configured.isEmpty() && !Set.of("changeme", "change-me", "change_me", "password", "your-password")
                .contains(normalized) && !normalized.startsWith("replace") && !normalized.startsWith("example")
                && !normalized.contains("<")
                && !normalized.contains("${"), field, "runtime secret reference required");
    }

    /**
     * 按字段专属模式校验运行标识。
     *
     * @param environment 配置数据加载后尚未绑定的最终属性环境
     * @param field 当前校验的运行配置属性名
     * @param pattern 当前运行标识必须完整匹配的正则表达式
     */
    private static void token(ConfigurableEnvironment environment, String field, String pattern) {
        require(environment.getProperty(field, "").matches(pattern), field, "permitted identifier required");
    }

    /**
     * 将不满足的配置条件转为统一启动异常。
     *
     * @param condition 必须成立的配置边界条件
     * @param field 当前校验的运行配置属性名
     * @param constraint 可以公开输出且不包含配置值的约束说明
     * @throws IllegalStateException 当前配置条件不满足指定字段约束
     */
    private static void require(boolean condition, String field, String constraint) {
        if (!condition) throw invalid(field, constraint);
    }

    /**
     * 构造仅含字段与约束的配置异常，避免回显配置值。
     *
     * @param field 当前校验的运行配置属性名
     * @param constraint 可以公开输出且不包含配置值的约束说明
     * @return 仅含字段名和约束、不含配置值的启动失败异常，尚未抛出
     */
    private static IllegalStateException invalid(String field, String constraint) {
        return new IllegalStateException("Invalid configuration: " + field + " (" + constraint + ")");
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
