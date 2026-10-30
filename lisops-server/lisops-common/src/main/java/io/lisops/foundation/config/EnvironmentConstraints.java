package io.lisops.foundation.config;

import java.time.Duration;
import java.util.Set;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.env.ConfigurableEnvironment;

/** 共享配置安全解析原语，异常只包含字段约束，不回显配置值。 */
public final class EnvironmentConstraints {
    /** 禁止创建无状态配置约束实例。 */
    private EnvironmentConstraints() {}

    /**
     * 读取并校验整数字段的闭区间，格式错误只暴露字段约束。
     *
     * @param environment 配置数据加载后尚未绑定的最终属性环境
     * @param field 当前校验的运行配置属性名
     * @param minimum 允许的最小字段值，边界包含该值
     * @param maximum 允许的最大字段值，边界包含该值
     * @throws IllegalStateException 配置无法解析为整数或超出字段闭区间
     */
    public static void integer(ConfigurableEnvironment environment, String field, int minimum, int maximum) {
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
    public static void duration(ConfigurableEnvironment environment, String field, long minimum, long maximum) {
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
    public static void secret(ConfigurableEnvironment environment, String field) {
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
    public static void token(ConfigurableEnvironment environment, String field, String pattern) {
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
    public static void require(boolean condition, String field, String constraint) {
        if (!condition) throw invalid(field, constraint);
    }

    /**
     * 构造仅含字段与约束的配置异常，避免回显配置值。
     *
     * @param field 当前校验的运行配置属性名
     * @param constraint 可以公开输出且不包含配置值的约束说明
     * @return 仅含字段名和约束、不含配置值的启动失败异常，尚未抛出
     */
    public static IllegalStateException invalid(String field, String constraint) {
        return new IllegalStateException("Invalid configuration: " + field + " (" + constraint + ")");
    }

}
