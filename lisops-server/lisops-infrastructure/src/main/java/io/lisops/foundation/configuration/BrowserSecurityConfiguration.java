package io.lisops.foundation.configuration;

import io.lisops.foundation.security.BrowserBoundaryFilter;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.SaTokenRedisDao;
import io.lisops.foundation.security.SecurityConfiguration;
import io.lisops.foundation.security.SecurityRedis;
import io.lisops.foundation.security.TrustedRecovery;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** 装配共享 Redis 上的浏览器身份、会话与恢复边界。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Import({
        SecurityConfiguration.class,
        SecurityRedis.class,
        SaTokenRedisDao.class,
        BrowserSessions.class,
        TrustedRecovery.class,
        BrowserBoundaryFilter.class
})
public class BrowserSecurityConfiguration {}
