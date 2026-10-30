package io.lisops.controlplane.infrastructure.timeseries;

import io.lisops.foundation.health.DependencyProbe;
import io.lisops.foundation.integration.DependencyProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** 装配有界时序客户端、合成入口及健康探测。 */
@Configuration(proxyBeanMethods = false)
@Import({
        TimeSeriesClient.class,
        MetricFixtureController.class
})
public class TimeSeriesConfiguration {
    /**
     * 仅校验本模块实际启用的外部设施，未选择设施不参与启动裁决。
     *
     * @param dependencies 外部注入的设施配置，不公开认证材料
     */
    public TimeSeriesConfiguration(DependencyProperties dependencies) { dependencies.validateMetrics(); }

    /**
     * 为控制面检查时序数据库健康入口。
     *
     * @param metrics 时序数据库基础写入与查询客户端
     * @return 请求时序健康入口的 metrics 探测
     */
    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe metricsProbe(TimeSeriesClient metrics) {
        return new DependencyProbe("metrics", metrics::available);
    }
}
