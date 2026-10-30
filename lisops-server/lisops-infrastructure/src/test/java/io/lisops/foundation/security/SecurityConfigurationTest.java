package io.lisops.foundation.security;

import static org.assertj.core.api.Assertions.assertThat;
import cn.dev33.satoken.SaManager;
import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.spring.SaBeanInject;
import cn.dev33.satoken.spring.SaBeanRegister;
import cn.dev33.satoken.stp.StpLogic;
import cn.dev33.satoken.stp.StpUtil;
import io.lisops.foundation.config.RuntimeProperties;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** 验证自动配置存在时浏览器服务仍使用平台限制后的同一份 Sa-Token 配置。 */
class SecurityConfigurationTest {
    private SaTokenConfig previousConfiguration;
    private StpLogic previousDefaultLogic;
    private Map<String, StpLogic> previousLogics;

    /** 在每例测试前保存 Sa-Token 全局配置和登录逻辑，避免交叉污染。 */
    @BeforeEach void saveSaTokenGlobals() {
        previousConfiguration = SaManager.config;
        previousDefaultLogic = StpUtil.stpLogic;
        previousLogics = new HashMap<>(SaManager.stpLogicMap);
    }

    /** 恢复原有全局配置及逻辑映射，不让本例影响其它测试。 */
    @AfterEach void restoreSaTokenGlobals() {
        SaManager.config = previousConfiguration;
        StpUtil.stpLogic = previousDefaultLogic;
        SaManager.stpLogicMap.clear();
        SaManager.stpLogicMap.putAll(previousLogics);
    }

    // 覆盖两个浏览器角色及生产、本地 Cookie 名，并保留自动配置默认值以验证覆盖关系。
    /**
     * 覆盖两个浏览器角色及两种模式，验证平台主配置覆盖不安全自动配置默认值。
     *
     * @param role 允许的服务角色，用于环境隔离的注册或测试配置
     * @param localHttp 是否使用显式本地回环 HTTP 测试模式
     */
    @ParameterizedTest
    @CsvSource({"control-plane,false", "api-gateway,false", "control-plane,true", "api-gateway,true"})
    void starterAndSessionLogicUseTheSameRestrictiveConfiguration(String role, boolean localHttp) {
        String origin = localHttp ? "http://localhost:5173" : "https://console.example.test";
        RuntimeProperties runtime = new RuntimeProperties(role, "configuration-test", "test",
                new RuntimeProperties.Http("localhost", 8080), null, null);
        new ApplicationContextRunner()
                .withUserConfiguration(SecurityConfiguration.class)
                .withConfiguration(AutoConfigurations.of(SaBeanRegister.class, SaBeanInject.class))
                .withBean(RuntimeProperties.class, () -> runtime)
                .withPropertyValues(browserSettings(role, localHttp, origin))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBeansOfType(SaTokenConfig.class)).containsOnlyKeys("saTokenConfig", "getSaTokenConfig");
                    SaTokenConfig configuration = context.getBean(SaTokenConfig.class);
                    assertThat(configuration).isSameAs(context.getBean("saTokenConfig"));
                    assertThat(context.getBean(StpLogic.class).getConfig()).isSameAs(configuration);
                    assertThat(SaManager.getConfig()).isSameAs(configuration);
                    assertThat(StpUtil.getStpLogic()).isSameAs(context.getBean(StpLogic.class));
                    assertRestrictiveConfiguration(configuration, context.getBean(BrowserSecurityProperties.class));
                    assertThat(context.getBean("getSaTokenConfig", SaTokenConfig.class).getIsReadHeader()).isTrue();
                });
    }

    /**
     * 构造含冲突框架默认值的属性集，验证平台配置优先级。
     *
     * @param role 允许的服务角色，用于环境隔离的注册或测试配置
     * @param localHttp 是否使用显式本地回环 HTTP 测试模式
     * @param origin 必须精确匹配允许列表的浏览器来源
     * @return 同时包含平台安全属性和故意冲突框架默认项的独立配置数组
     */
    private static String[] browserSettings(String role, boolean localHttp, String origin) {
        return new String[]{"lisops.role=" + role,
                "lisops.security.allowed-origins[0]=" + origin,
                "lisops.security.local-loopback-http=" + localHttp,
                "lisops.security.service-token=" + "x".repeat(32),
                "lisops.security.recovery-directory=" + Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath(),
                "lisops.security.recovery-public-key=test-key", "lisops.security.recovery-key-id=test-key-id",
                "sa-token.token-name=untrusted-name", "sa-token.timeout=-1", "sa-token.is-read-header=true",
                "sa-token.is-read-body=true", "sa-token.is-read-cookie=false", "sa-token.auto-renew=true",
                "sa-token.is-share=true", "sa-token.is-print=true", "sa-token.is-log=true"};
    }

    /**
     * 核对 Cookie 来源、期限和禁用项，防止未来恢复宽松认证行为。
     *
     * @param configuration 应与平台主 Bean 一致的 Sa-Token 配置
     * @param properties 精确来源、Cookie 策略及外部可信恢复配置
     */
    private static void assertRestrictiveConfiguration(SaTokenConfig configuration, BrowserSecurityProperties properties) {
        assertThat(configuration.getTokenName()).isEqualTo(properties.sessionCookie());
        assertThat(configuration.getTimeout()).isEqualTo(28800);
        assertThat(configuration.getActiveTimeout()).isEqualTo(1800);
        assertThat(configuration.getIsReadBody()).isFalse();
        assertThat(configuration.getIsReadHeader()).isFalse();
        assertThat(configuration.getIsReadCookie()).isTrue();
        assertThat(configuration.getAutoRenew()).isFalse();
        assertThat(configuration.getIsShare()).isFalse();
        assertThat(configuration.getIsPrint()).isFalse();
        assertThat(configuration.getIsLog()).isFalse();
    }
}
