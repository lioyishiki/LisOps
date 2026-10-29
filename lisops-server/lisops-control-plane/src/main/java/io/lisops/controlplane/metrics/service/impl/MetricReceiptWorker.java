package io.lisops.controlplane.metrics.service.impl;

import io.lisops.controlplane.metrics.repository.MetricReceiptRepository;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 独立调度只读对账、硬终结和墓碑清理，无 payload 或丢弃摘要时仍能推进。 */
@Component
public class MetricReceiptWorker {
    private static final Logger LOG=LoggerFactory.getLogger(MetricReceiptWorker.class);
    private final MetricReceiptRepository receipts;
    private final MetricOriginVerifier origins;
    private final ExecutorService readers=Executors.newFixedThreadPool(8,Thread.ofPlatform().daemon(true).name("lisops-metric-reconcile-",0).factory());
    private final AtomicBoolean reconciling=new AtomicBoolean();

    /**
     * 注入无值状态和原点核验器。
     * @param receipts 无值状态数据库
     * @param origins 只读 VM 原点核验
     */
    public MetricReceiptWorker(MetricReceiptRepository receipts,MetricOriginVerifier origins) { this.receipts=receipts; this.origins=origins; }

    /** 每五秒独立优先持久硬终结，故障不会被宣称已经成功落盘。 */
    @Scheduled(fixedDelay=5000,scheduler="metricReceiptScheduler")
    public void expire() {
        try {
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            while (receipts.expireBatch()==1000 && System.nanoTime()<deadline) { /* 单事务批次受一千行限制。 */ }
        } catch (DataAccessException unavailable) { LOG.warn("metric.expiry.failed reason=METADATA_UNAVAILABLE"); }
    }

    /** 每五秒触发最多八个并发只读核验，定时线程不等待 VM。 */
    @Scheduled(fixedDelay=5000,scheduler="metricReceiptScheduler")
    public void reconcile() {
        if (!reconciling.compareAndSet(false,true)) return;
        readers.submit(()->{
            try {
                var pending=receipts.claimDue(200);
                var checks=pending.stream().map(receipt->(java.util.concurrent.Callable<Void>)()->{ check(receipt); return null; }).toList();
                // 一个调度协调任务占用池槽，核验实际最多七个并发；总数永远不超冻结八工人预算。
                readers.invokeAll(checks,50,TimeUnit.SECONDS);
            } catch (DataAccessException unavailable) { LOG.warn("metric.reconcile.failed reason=METADATA_UNAVAILABLE"); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            finally { reconciling.set(false); }
        });
    }

    /** 每分钟按短事务预算清理过期终态，PENDING 永不直接 TTL 删除。 */
    @Scheduled(fixedDelay=60000,scheduler="metricReceiptScheduler")
    public void cleanup() {
        try {
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            while (receipts.cleanupBatch()==1000 && System.nanoTime()<deadline) { /* 可中断续跑，审计和删除同事务。 */ }
            receipts.cleanupAuxiliary();
        } catch (DataAccessException unavailable) { LOG.warn("metric.cleanup.failed reason=METADATA_UNAVAILABLE"); }
    }

    /**
     * 只读核验原点后执行期限 CAS，不持有跨 HTTP 的数据库事务。
     * @param receipt 已领取版本快照
     */
    private void check(MetricReceiptRepository.Receipt receipt) {
        try {
            switch (origins.verify(receipt)) {
                case MATCH -> receipts.confirm(receipt);
                case CONFLICT -> { receipts.rejectConflict(receipt); LOG.warn("metric.storage.conflict reason=STORAGE_CONFLICT"); }
                case UNVERIFIABLE_LEGACY -> receipts.schedule(receipt,"VM_LEGACY_HASH_REQUIRES_REPLAY","UNKNOWN");
                case ABSENT_AT_CHECK -> receipts.schedule(receipt,"VM_ABSENT_AT_CHECK","ABSENT_AT_CHECK");
            }
        } catch (IOException unreadable) {
            try { receipts.schedule(receipt,"VM_UNREADABLE","UNKNOWN"); }
            catch (DataAccessException unavailable) { LOG.warn("metric.reconcile.failed reason=METADATA_UNAVAILABLE"); }
        } catch (DataAccessException unavailable) { LOG.warn("metric.reconcile.failed reason=METADATA_UNAVAILABLE"); }
    }

    /** 停止未完成只读任务，保留数据库未决状态由下次实例继续处理。 */
    @PreDestroy public void close() { readers.shutdownNow(); }
}
