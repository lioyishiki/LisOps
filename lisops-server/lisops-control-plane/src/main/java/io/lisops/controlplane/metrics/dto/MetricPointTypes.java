package io.lisops.controlplane.metrics.dto;

/** 保存规范系列和采样点身份的无数值数据合同。 */
public final class MetricPointTypes {
    /** 数据合同不能实例化。 */
    private MetricPointTypes() {}

    /**
     * 规范系列的精确键。
     * @param labels 按 UTF-8 键排序的规范 JSON 标签
     * @param key 标签 JSON 的摘要
     */
    public record SeriesKey(String labels,String key) {}

    /**
     * 包含完整规范标签和采样毫秒的点身份，不包含数值。
     * @param labels 精确系列标签
     * @param collectedAt 采样 UTC 毫秒
     * @param key 精确点键摘要
     * @param seriesKey 规范系列摘要
     */
    public record PointKey(String labels,long collectedAt,String key,String seriesKey) {}
}
