package io.lisops.controlplane.metrics.service.impl;

import io.lisops.controlplane.metrics.dto.MetricPointTypes;
import io.lisops.controlplane.metrics.dto.MetricQueryTypes;
import io.lisops.controlplane.metrics.integration.VmMetricsClient;
import io.lisops.controlplane.metrics.repository.MetricReceiptRepository;
import io.lisops.controlplane.metrics.validation.MetricPointIdentity;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricTypes;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 在任何聚合之前过滤未确认点，并按照精确点身份和内容 hash 合并物理重复。 */
@Component
public class MetricQualityJoiner {
    /**
     * 逻辑点和质量缺口的无值汇总。
     * @param points 按采样时间排序的已确认逻辑点
     * @param unconfirmed 未确认、被拒绝或孤儿的不同身份数量
     */
    public record Joined(List<MetricQueryTypes.ConfirmedPoint> points,int unconfirmed) {}

    /**
     * 仅允许已提交确认的精确原点进入数值结果。
     * @param series 当前目录系列
     * @param originals VM 原始物理记录
     * @param metadata 当前系列的 PG 无值接收元数据
     * @return 已确认去重逻辑点与缺口数量
     * @throws ApiException 已确认身份出现与原始 hash 不一致的物理值
     */
    public Joined join(MetricTypes.Series series,List<VmMetricsClient.RawPoint> originals,List<MetricReceiptRepository.Receipt> metadata) {
        Map<String,MetricReceiptRepository.Receipt> confirmed=new HashMap<>();
        var unconfirmed=new HashSet<String>();
        for (var receipt:metadata) {
            if (receipt.status().equals("CONFIRMED")) confirmed.put(receipt.point().key(),receipt);
            else unconfirmed.add(receipt.point().key());
        }
        Map<Long,MetricQueryTypes.ConfirmedPoint> logical=new TreeMap<>();
        for (var original:originals) {
            var originalKey=MetricPointIdentity.point(new MetricPointTypes.SeriesKey(original.labels(),MetricPointIdentity.digest(original.labels())),original.collectedAt());
            var receipt=confirmed.get(originalKey.key());
            if (receipt==null) { unconfirmed.add(originalKey.key()); continue; }
            String expectedHash=receipt.storageHash()==null ? receipt.contentHash() : receipt.storageHash();
            if (!receipt.point().equals(originalKey) || !MetricPointIdentity.contentHash(originalKey,original.value()).equals(expectedHash)) {
                throw new ApiException("METRIC_STORAGE_CONFLICT","已确认指标点的原始存储存在冲突",HttpStatus.CONFLICT);
            }
            logical.putIfAbsent(original.collectedAt(),new MetricQueryTypes.ConfirmedPoint(series,original.collectedAt(),original.value(),
                    receipt.firstReceivedAt(),receipt.sampleAgeMs(),receipt.firstConfirmedAt(),receipt.quality()));
        }
        for (var receipt:confirmed.values()) if (!logical.containsKey(receipt.point().collectedAt())) unconfirmed.add(receipt.point().key());
        return new Joined(List.copyOf(logical.values()),unconfirmed.size());
    }
}
