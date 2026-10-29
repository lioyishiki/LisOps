package io.lisops.controlplane.metrics.configuration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** 为到期、只读对账和清理提供独立调度线程，避免其他定时业务阻塞硬终结。 */
@Configuration(proxyBeanMethods=false)
public class MetricWorkerConfiguration {
    /**
     * 单独三个调度线程，不将 VM 阻塞调用放入调度线程。
     * @return 生命周期由 Spring 管理的专用调度器
     */
    @Bean("metricReceiptScheduler")
    public ThreadPoolTaskScheduler metricReceiptScheduler() {
        ThreadPoolTaskScheduler scheduler=new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(3); scheduler.setThreadNamePrefix("lisops-metric-schedule-"); scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        return scheduler;
    }
}
