package io.lisops.controlplane;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class BusinessConfiguration {
    @Bean
    public Clock businessClock() {
        return Clock.systemUTC();
    }
}
