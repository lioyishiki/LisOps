package io.lisops.foundation.observability;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.config.MeterFilterReply;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 通过指标名、标签名和总量允许列表限制应用指标基数。 */
@Configuration(proxyBeanMethods = false)
public class MetricConfiguration {
    private static final Set<String> LABELS = Set.of("service", "route", "method", "statusClass", "outcome", "rpc");
    private static final Set<String> METERS = Set.of("lisops.http.requests", "lisops.http.duration",
            "lisops.rpc.requests", "lisops.rpc.duration");

    /**
     * 注册只接受受支持指标及标签的过滤器，并为实例总序列配额预留余量。
     *
     * @return 限制应用指标名称、标签及新增标识总数的过滤器
     */
    @Bean MeterFilter boundedApplicationMetrics() {
        Set<Meter.Id> registered = ConcurrentHashMap.newKeySet();
        return new MeterFilter() {
            /**
             * 拒绝未知指标或标签，原子限制新指标标识数量，同时允许已登记指标继续采样。
             *
             * @param id 待注册指标名称及标签的完整组合
             * @return 未知指标或超过配额返回 DENY，已接受或新登记的合法指标返回 NEUTRAL
             */
            @Override public MeterFilterReply accept(Meter.Id id) {
                if (!METERS.contains(id.getName()) || id.getTags().stream().anyMatch(tag -> !LABELS.contains(tag.getKey())))
                    return MeterFilterReply.DENY;
                if (registered.contains(id)) return MeterFilterReply.NEUTRAL;
                synchronized (registered) {
                    // 一个计时器会导出计数、总和与最大值，需为每实例四百条时序配额预留余量。
                    if (registered.size() >= 80) return MeterFilterReply.DENY;
                    registered.add(id);
                }
                return MeterFilterReply.NEUTRAL;
            }
        };
    }
}
