package io.lisops.foundation.autoconfigure;

import io.lisops.foundation.security.BrowserBoundaryFilter;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.SaTokenRedisDao;
import io.lisops.foundation.security.SecurityConfiguration;
import io.lisops.foundation.security.SecurityRedis;
import io.lisops.foundation.security.TrustedRecovery;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Import;

/** 装配共享 Redis 上的浏览器身份、会话与恢复边界。 */
@AutoConfiguration(after = PlatformAutoConfiguration.class)
@Import({
        SecurityConfiguration.class,
        SecurityRedis.class,
        SaTokenRedisDao.class,
        BrowserSessions.class,
        TrustedRecovery.class,
        BrowserBoundaryFilter.class
})
public class BrowserSecurityAutoConfiguration {}
