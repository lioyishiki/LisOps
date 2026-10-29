package io.lisops.controlplane.alerts.integration;

import io.lisops.foundation.health.DependencyProbe;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 以冻结的容量和积压阈值观测投递；禁AE或达到保护阈值时关闭就绪。 */
@Component
public class AlertDeliveryMonitor {
    private static final Logger LOG=LoggerFactory.getLogger(AlertDeliveryMonitor.class);
    private final JdbcTemplate jdbc;
    private final AlertBroker broker;
    private final AtomicLong pending=new AtomicLong(),bytes=new AtomicLong(),oldest=new AtomicLong(),manual=new AtomicLong();
    private volatile boolean available;
    private long highSinceNanos;
    /**
     * 注册固定无用户标签指标。
     * @param jdbc 待发事实数据库
     * @param broker 实际拓扑审计
     * @param registry 应用指标注册表
     */
    public AlertDeliveryMonitor(JdbcTemplate jdbc,AlertBroker broker,MeterRegistry registry) {
        this.jdbc=jdbc; this.broker=broker;
        registry.gauge("lisops.alert.outbox.pending",pending); registry.gauge("lisops.alert.outbox.bytes",bytes);
        registry.gauge("lisops.alert.outbox.oldest.seconds",oldest); registry.gauge("lisops.alert.outbox.manual",manual);
    }
    /** 每五秒审计真实拓扑与待发容量，失败保留不可用状态。 */
    @Scheduled(fixedDelay=5000)
    public void sample() {
        try {
            var totals=jdbc.queryForMap("SELECT count(*) AS events,coalesce(sum(octet_length(payload)),0) AS bytes,coalesce(extract(epoch FROM CURRENT_TIMESTAMP-min(created_at)),0) AS oldest,count(*) FILTER(WHERE manual_review) AS manual FROM alert_outbox WHERE published_at IS NULL");
            pending.set(((Number)totals.get("events")).longValue()); bytes.set(((Number)totals.get("bytes")).longValue());
            oldest.set(((Number)totals.get("oldest")).longValue()); manual.set(((Number)totals.get("manual")).longValue());
            double fill=Math.max(pending.get()/50000.0,bytes.get()/268435456.0);
            if (fill>.8 && highSinceNanos==0) highSinceNanos=System.nanoTime();
            if (fill<=.8) highSinceNanos=0;
            boolean sustained=highSinceNanos!=0 && System.nanoTime()-highSinceNanos>=60000000000L;
            var consumption=jdbc.queryForMap("SELECT count(*) FILTER(WHERE manual_review) AS manual,coalesce(extract(epoch FROM CURRENT_TIMESTAMP-min(created_at)),0) AS oldest FROM alert_consume_failures");
            long consumeOldest=((Number)consumption.get("oldest")).longValue();
            boolean unresolvedCritical=Math.max(oldest.get(),consumeOldest)>=86400;
            manual.addAndGet(((Number)consumption.get("manual")).longValue());
            available=broker.topologyAvailable() && fill<.85 && oldest.get()<300 && !sustained && !unresolvedCritical;
            if (unresolvedCritical) LOG.error("alert delivery unresolved beyond 24 hours");
            if (fill>=.7 || oldest.get()>=60 || manual.get()>0) LOG.warn("alert delivery backlog pending={} bytes={} oldestSeconds={} manual={}",pending.get(),bytes.get(),oldest.get(),manual.get());
        } catch (IOException | TimeoutException | DataAccessException unavailableDependency) { available=false; LOG.warn("alert delivery topology/database unavailable"); }
    }
    /**
     * 读取最近一轮完整审计后发布的投递就绪状态。
     * @return 最近五秒观测是否满足真实拓扑及积压保护合同
     */
    public boolean available() { return available; }
    /** 将告警投递纳入基础就绪探测，不暴露拓扑身份和凭据。 */
    @Configuration(proxyBeanMethods=false)
    public static class Readiness {
        /**
         * 注册控制面的告警投递关键依赖。
         * @param monitor 有界后台审计
         * @return 只读就绪回调
         */
        @Bean public DependencyProbe alertDeliveryProbe(AlertDeliveryMonitor monitor) { return new DependencyProbe("alert-delivery",monitor::available); }
    }
}
