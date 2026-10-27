package io.lisops.controlplane.metrics;

import java.io.IOException;
import java.util.List;
import org.springframework.stereotype.Component;

/** 以原始精确系列和毫秒读回核对摘要，不依赖 VM 聚合或物理去重配置。 */
@Component
public class MetricOriginVerifier {
    private final VmMetricsClient vm;

    /**
     * 注入唯一主机数值事实源。
     * @param vm 有界原始 VM 客户端
     */
    public MetricOriginVerifier(VmMetricsClient vm) { this.vm=vm; }

    /** 明确区分缺失、完整同值与任一冲突。 */
    public enum Outcome { MATCH, ABSENT_AT_CHECK, CONFLICT }

    /**
     * 仅读取原始点，缺少 payload 时也能核对，绝不从 hash 伪造写入值。
     * @param receipt 首次预留的不可变身份与摘要
     * @return 所有同毫秒物理值一致才返回 MATCH
     * @throws IOException VM 不可读、响应超限或协议无效
     */
    public Outcome verify(MetricReceiptRepository.Receipt receipt) throws IOException {
        var point=receipt.point();
        var series=new MetricPointIdentity.SeriesKey(point.labels(),point.seriesKey());
        List<VmMetricsClient.RawPoint> originals=vm.read(new VmMetricsClient.Read(List.of(series),point.collectedAt(),point.collectedAt()+1));
        if (originals.isEmpty()) return Outcome.ABSENT_AT_CHECK;
        for (var original:originals) if (!MetricPointIdentity.contentHash(point,original.value()).equals(receipt.contentHash())) return Outcome.CONFLICT;
        return Outcome.MATCH;
    }
}
