package io.lisops.foundation.security;

import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.stp.StpLogic;
import io.lisops.foundation.config.RuntimeProperties;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("'${lisops.role}' == 'control-plane' or '${lisops.role}' == 'api-gateway'")
@EnableConfigurationProperties(BrowserSecurityProperties.class)
public class SecurityConfiguration {
    public SecurityConfiguration(BrowserSecurityProperties properties, RuntimeProperties runtime) {
        properties.validate();
        String listener = runtime.http() == null ? null : runtime.http().host();
        if (properties.localLoopbackHttp() && (listener == null || !Set.of("127.0.0.1", "localhost", "::1", "[::1]").contains(listener))) {
            throw new IllegalArgumentException("Local browser HTTP requires a loopback listener");
        }
    }

    @Bean
    @Primary
    public SaTokenConfig saTokenConfig(BrowserSecurityProperties properties) {
        return new SaTokenConfig().setTokenName(properties.sessionCookie()).setTimeout(28800)
                .setActiveTimeout(-1).setIsShare(false).setIsReadBody(false).setIsReadHeader(false)
                .setIsReadCookie(true).setIsPrint(false).setIsLog(false).setAutoRenew(false);
    }

    @Bean public StpLogic lisopsSessionLogic(SaTokenConfig config) { return new StpLogic("lisops").setConfig(config); }
}
