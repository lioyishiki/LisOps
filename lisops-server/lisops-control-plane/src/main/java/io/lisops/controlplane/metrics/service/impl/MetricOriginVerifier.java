package io.lisops.controlplane.metrics.service.impl;

import io.lisops.controlplane.metrics.dto.MetricPointTypes;
import io.lisops.controlplane.metrics.integration.VmMetricsClient;
import io.lisops.controlplane.metrics.repository.MetricReceiptRepository;
import io.lisops.controlplane.metrics.validation.MetricPointIdentity;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    /** 区分缺失、完整同值、任一物理冲突与必须重放原值的历史记录。 */
    public enum Outcome { MATCH, ABSENT_AT_CHECK, CONFLICT, UNVERIFIABLE_LEGACY }

    /**
     * 仅读取原始点，缺少 payload 时也能核对，绝不从 hash 伪造写入值。
     * @param receipt 首次预留的不可变身份与摘要
     * @return 所有同毫秒物理值一致才返回 MATCH
     * @throws IOException VM 不可读、响应超限或协议无效
     */
    public Outcome verify(MetricReceiptRepository.Receipt receipt) throws IOException {
        return verify(List.of(receipt)).get(receipt.point().key());
    }

    /**
     * 合并有界系列原始读取，逐毫秒逐物理记录判定，不把其他时间的点当作匹配。
     * @param receipts 最多二百个不可变接收身份
     * @return 以精确点键索引的独立核对结论
     * @throws IllegalArgumentException 接收批次为空或超过二百个点
     * @throws IOException 任一 VM 原始读取失败、超限或协议错误
     */
    public Map<String,Outcome> verify(List<MetricReceiptRepository.Receipt> receipts) throws IOException {
        if (receipts.isEmpty() || receipts.size()>200) throw new IllegalArgumentException("VM_VERIFY_INVALID");
        Map<String,MetricPointTypes.SeriesKey> series=new LinkedHashMap<>();
        for (var receipt:receipts) series.put(receipt.point().labels(),new MetricPointTypes.SeriesKey(receipt.point().labels(),receipt.point().seriesKey()));
        List<MetricPointTypes.SeriesKey> ordered=new ArrayList<>(series.values());
        Map<String,Observed> observed=new HashMap<>();
        long from=receipts.stream().mapToLong(receipt->receipt.point().collectedAt()).min().orElseThrow();
        long to=receipts.stream().mapToLong(receipt->receipt.point().collectedAt()).max().orElseThrow()+1;
        for (var original:vm.readForVerification(new VmMetricsClient.Read(ordered,from,to))) observe(observed,original);
        Map<String,Outcome> outcomes=new LinkedHashMap<>();
        for (var receipt:receipts) outcomes.put(receipt.point().key(),outcome(receipt,observed.get(receipt.point().key())));
        return Map.copyOf(outcomes);
    }

    /**
     * 将同点多物理行归并成摘要与冲突标记，任何物理异值都不可被后来的同值覆盖。
     * @param observed 本批次已读取的物理摘要
     * @param original VM 当前原始物理记录
     */
    private static void observe(Map<String,Observed> observed,VmMetricsClient.RawPoint original) {
        var series=new MetricPointTypes.SeriesKey(original.labels(),MetricPointIdentity.digest(original.labels()));
        var point=MetricPointIdentity.point(series,original.collectedAt());
        String hash=MetricPointIdentity.contentHash(point,original.value());
        observed.merge(point.key(),new Observed(hash,false),(previous,current)->
                new Observed(previous.hash(),previous.conflicting() || !previous.hash().equals(current.hash())));
    }

    /**
     * 历史空摘要的单一浮点原点不能证明冲突；只有同原始内容重传才可补齐编码摘要。
     * @param receipt 首次预留的原始及存储摘要
     * @param observed 可空的原始物理核对结果
     * @return 区分真实冲突、历史不可核对、缺失及精确匹配的结论
     */
    private static Outcome outcome(MetricReceiptRepository.Receipt receipt,Observed observed) {
        if (observed==null) return Outcome.ABSENT_AT_CHECK;
        if (observed.conflicting()) return Outcome.CONFLICT;
        String expected=receipt.storageHash()==null ? receipt.contentHash() : receipt.storageHash();
        if (expected.equals(observed.hash())) return Outcome.MATCH;
        return receipt.storageHash()==null ? Outcome.UNVERIFIABLE_LEGACY : Outcome.CONFLICT;
    }

    /**
     * 仅保留核对摘要，不将 VM 数值复制到接收元数据。
     * @param hash 首条物理记录摘要
     * @param conflicting 同一点是否曾出现不同物理值
     */
    private record Observed(String hash,boolean conflicting) {}
}
