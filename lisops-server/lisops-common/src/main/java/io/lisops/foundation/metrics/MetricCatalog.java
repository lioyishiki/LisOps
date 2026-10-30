package io.lisops.foundation.metrics;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 冻结 v1 指标语义和单维度组合，二十条容量画像以外另批准两个网络速率指标。 */
public final class MetricCatalog {
    private static final Map<String,Definition> DEFINITIONS = definitions();

    /** 禁止实例化固定目录。 */
    private MetricCatalog() {}

    /**
     * 目录声明；磁盘 v1 只采用 mount，网络只采用 device，拒绝交叉组合。
     * @param name 含版本号的时序名称
     * @param unit 固定单位，不作为标签
     * @param dimensions 必须完整匹配的维度键
     * @param minimum 合法观测下界
     * @param maximum 合法观测上界
     */
    public record Definition(String name, String unit, Set<String> dimensions, double minimum, double maximum) {}

    /**
     * 返回不可修改的目录。
     * @return 二十项基础定义及两个网络速率定义
     */
    public static List<Definition> all() { return List.copyOf(DEFINITIONS.values()); }

    /**
     * 按精确名称取得定义。
     * @param name 请求中的版本化名称
     * @return 固定定义
     * @throws IllegalArgumentException 未知目录名称
     */
    public static Definition require(String name) {
        Definition definition = DEFINITIONS.get(name);
        if (definition == null) throw new IllegalArgumentException("METRIC_NOT_IN_CATALOG");
        return definition;
    }

    /**
     * 在协议边界验证维度组合及有限枚举格式，登记归属由控制面另行核对。
     * @param series 请求的指标及维度
     * @return 已核对的目录定义
     * @throws IllegalArgumentException 维度缺失、多余或值不是有限别名
     */
    public static Definition validate(MetricTypes.Series series) {
        if (series == null || series.dimensions() == null) throw new IllegalArgumentException("METRIC_DIMENSIONS_INVALID");
        Definition definition = require(series.metric());
        if (!definition.dimensions().equals(series.dimensions().keySet())) throw new IllegalArgumentException("METRIC_DIMENSIONS_INVALID");
        for (String alias : series.dimensions().values()) {
            if (alias == null || !alias.matches("[a-z][a-z0-9_]{0,63}")) throw new IllegalArgumentException("METRIC_DIMENSION_ALIAS_INVALID");
        }
        return definition;
    }

    /**
     * 构造有序目录，容量 fixture 中每个定义对应一条系列。
     * @return 固定版本化定义映射
     */
    private static Map<String,Definition> definitions() {
        Map<String,Definition> definitions = new LinkedHashMap<>();
        add(definitions,"cpu",List.of("utilization_percent","load1","load5","load15","logical_cores"),Set.of());
        add(definitions,"memory",List.of("total_bytes","used_bytes","available_bytes","utilization_percent","swap_used_bytes"),Set.of());
        add(definitions,"disk",List.of("total_bytes","used_bytes","available_bytes","utilization_percent","inode_utilization_percent"),Set.of("mount"));
        add(definitions,"network",List.of("receive_bytes_total","transmit_bytes_total","receive_errors_total","transmit_errors_total"),Set.of("device"));
        add(definitions,"network",List.of("receive_bytes_per_second","transmit_bytes_per_second"),Set.of("device"));
        add(definitions,"host",List.of("uptime_seconds"),Set.of());
        return java.util.Collections.unmodifiableMap(definitions);
    }

    /**
     * 将一个语义族编码为版本化指标，百分比不允许超过一百。
     * @param definitions 待构造的目录
     * @param family 指标族
     * @param semantics 该族冻结的语义
     * @param dimensions 该族允许的完整维度键
     */
    private static void add(Map<String,Definition> definitions,String family,List<String> semantics,Set<String> dimensions) {
        for (String semantic : semantics) {
            String name = "lisops_host_"+(family.equals("host") ? "" : family+"_")+semantic+"_v1";
            String unit = semantic.endsWith("bytes_per_second") ? "bytes_per_second" : semantic.endsWith("percent") ? "percent" : semantic.contains("bytes") ? "bytes"
                    : semantic.endsWith("seconds") ? "seconds" : "count";
            definitions.put(name,new Definition(name,unit,dimensions,0,unit.equals("percent") ? 100 : Double.MAX_VALUE));
        }
    }
}
