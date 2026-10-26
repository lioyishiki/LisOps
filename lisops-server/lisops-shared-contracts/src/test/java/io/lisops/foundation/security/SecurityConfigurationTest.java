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

class SecurityConfigurationTest {
    private SaTokenConfig previousConfiguration;
    private StpLogic previousDefaultLogic;
    private Map<String, StpLogic> previousLogics;

    @BeforeEach void saveSaTokenGlobals() {
        previousConfiguration = SaManager.config;
        previousDefaultLogic = StpUtil.stpLogic;
        previousLogics = new HashMap<>(SaManager.stpLogicMap);
    }

    @AfterEach void restoreSaTokenGlobals() {
        SaManager.config = previousConfiguration;
        StpUtil.stpLogic = previousDefaultLogic;
        SaManager.stpLogicMap.clear();
        SaManager.stpLogicMap.putAll(previousLogics);
    }

    // Cases cover both browser roles and their production/local cookie names with starter defaults present.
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

    private static void assertRestrictiveConfiguration(SaTokenConfig configuration, BrowserSecurityProperties properties) {
        assertThat(configuration.getTokenName()).isEqualTo(properties.sessionCookie());
        assertThat(configuration.getTimeout()).isEqualTo(28800);
        assertThat(configuration.getActiveTimeout()).isEqualTo(-1);
        assertThat(configuration.getIsReadBody()).isFalse();
        assertThat(configuration.getIsReadHeader()).isFalse();
        assertThat(configuration.getIsReadCookie()).isTrue();
        assertThat(configuration.getAutoRenew()).isFalse();
        assertThat(configuration.getIsShare()).isFalse();
        assertThat(configuration.getIsPrint()).isFalse();
        assertThat(configuration.getIsLog()).isFalse();
    }
}
