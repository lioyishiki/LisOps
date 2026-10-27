package io.lisops.controlplane;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 提供控制面业务统一使用的 UTC 时钟依赖。 */
@Configuration(proxyBeanMethods = false)
public class BusinessConfiguration {
    /**
     * 提供统一 UTC 时钟，使业务时限判断可替换和可验证。
     *
     * @return 以 UTC 表示当前时间的系统时钟 Bean
     */
    @Bean
    public Clock businessClock() {
        return Clock.systemUTC();
    }
}
