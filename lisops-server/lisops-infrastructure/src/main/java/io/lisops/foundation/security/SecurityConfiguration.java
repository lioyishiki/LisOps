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

/** 启用统一浏览器安全配置和 Sa-Token 策略，防止自动配置恢复不安全默认项。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("'${lisops.role}' == 'control-plane' or '${lisops.role}' == 'api-gateway'")
@EnableConfigurationProperties(BrowserSecurityProperties.class)
public class SecurityConfiguration {
    /**
     * 启动时校验安全属性，并限制显式本地 HTTP 只能绑定回环监听地址。
     *
     * @param properties 精确来源、Cookie 策略及外部可信恢复配置
     * @param runtime 当前服务角色、实例和运行边界配置
     * @throws IllegalArgumentException 显式本地 HTTP 没有绑定回环监听地址，或浏览器安全属性不合法
     */
    public SecurityConfiguration(BrowserSecurityProperties properties, RuntimeProperties runtime) {
        properties.validate();
        String listener = runtime.http() == null ? null : runtime.http().host();
        if (properties.localLoopbackHttp() && (listener == null || !Set.of("127.0.0.1", "localhost", "::1", "[::1]").contains(listener))) {
            throw new IllegalArgumentException("Local browser HTTP requires a loopback listener");
        }
    }

    /**
     * 仅从 Cookie 读取身份，交由官方活动期限与绝对 TTL 管理会话，关闭共享令牌和认证日志。
     *
     * @param properties 精确来源、Cookie 策略及外部可信恢复配置
     * @return 空闲三十分钟、绝对八小时且只从 Cookie 读取身份的主配置
     */
    @Bean
    @Primary
    public SaTokenConfig saTokenConfig(BrowserSecurityProperties properties) {
        return new SaTokenConfig().setTokenName(properties.sessionCookie()).setTimeout(BrowserSessions.ABSOLUTE_TIMEOUT_SECONDS)
                .setActiveTimeout(BrowserSessions.IDLE_TIMEOUT_SECONDS).setIsShare(false).setIsReadBody(false).setIsReadHeader(false)
                .setIsReadCookie(true).setIsPrint(false).setIsLog(false).setAutoRenew(false);
    }

    /**
     * 创建使用平台主配置的独立登录逻辑，供共享浏览器会话调用。
     *
     * @param config 平台统一限制后的 Sa-Token 配置
     * @return 使用平台主配置并以 lisops 命名的登录逻辑
     */
    @Bean public StpLogic lisopsSessionLogic(SaTokenConfig config) { return new StpLogic("lisops").setConfig(config); }
}
