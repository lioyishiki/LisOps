package io.lisops.foundation.observability;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.config.MeterFilterReply;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class MetricConfiguration {
    private static final Set<String> LABELS = Set.of("service", "route", "method", "statusClass", "outcome", "rpc");
    private static final Set<String> METERS = Set.of("lisops.http.requests", "lisops.http.duration",
            "lisops.rpc.requests", "lisops.rpc.duration");

    @Bean MeterFilter boundedApplicationMetrics() {
        Set<Meter.Id> registered = ConcurrentHashMap.newKeySet();
        return new MeterFilter() {
            @Override public MeterFilterReply accept(Meter.Id id) {
                if (!METERS.contains(id.getName()) || id.getTags().stream().anyMatch(tag -> !LABELS.contains(tag.getKey())))
                    return MeterFilterReply.DENY;
                if (registered.contains(id)) return MeterFilterReply.NEUTRAL;
                synchronized (registered) {
                    // Each accepted timer can export count/sum/max. Leave headroom below the 400-series per-instance quota.
                    if (registered.size() >= 80) return MeterFilterReply.DENY;
                    registered.add(id);
                }
                return MeterFilterReply.NEUTRAL;
            }
        };
    }
}
