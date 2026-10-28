package io.lisops.controlplane.metrics;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.metrics.MetricCatalog;
import io.lisops.foundation.metrics.MetricTypes;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** 将目录、可信身份和采样毫秒编码为稳定点键，传输关联不影响点身份。 */
public final class MetricPointIdentity {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 禁止实例化纯编码工具。 */
    private MetricPointIdentity() {}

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

    /**
     * 从服务端可信绑定创建标签，仅接收目录明确声明的有限维度。
     * @param hostId 已授权主机
     * @param agentId 已绑定探针
     * @param series 已登记的目录系列
     * @return 不可伪造额外标签的规范系列
     */
    public static SeriesKey series(UUID hostId,UUID agentId,MetricTypes.Series series) {
        MetricCatalog.validate(series);
        TreeMap<String,String> labels = new TreeMap<>();
        labels.put("__name__",series.metric()); labels.put("host_id",hostId.toString()); labels.put("agent_id",agentId.toString());
        labels.putAll(series.dimensions());
        String canonical = encode(labels);
        return new SeriesKey(canonical,digest(canonical));
    }

    /**
     * 创建跨 sampleId、重连和重启不变的逻辑点键。
     * @param series 规范系列
     * @param collectedAt UTC 整数毫秒
     * @return 精确点键
     */
    public static PointKey point(SeriesKey series,long collectedAt) {
        return new PointKey(series.labels(),collectedAt,digest(series.labels()+"\n"+collectedAt),series.key());
    }

    /**
     * 规范数值编码，合并负零并拒绝 NaN/Infinity。
     * @param measurement VM 原始有限数值
     * @return 无指数且无多余尾零的十进制文本
     * @throws IllegalArgumentException 数值不是有限浮点数
     */
    public static String number(double measurement) {
        if (!Double.isFinite(measurement)) throw new IllegalArgumentException("METRIC_VALUE_INVALID");
        return measurement == 0 ? "0" : BigDecimal.valueOf(measurement).stripTrailingZeros().toPlainString();
    }

    /**
     * 内容摘要包含精确身份、规范数值及目录单位/版本，排除重试可变字段。
     * @param point 原始点键
     * @param measurement VM 原始数值
     * @return SHA-256 内容摘要
     */
    public static String contentHash(PointKey point,double measurement) {
        String metric = labels(point.labels()).get("__name__");
        return digest(point.labels()+"\n"+point.collectedAt()+"\n"+number(measurement)+"\n"+MetricCatalog.require(metric).unit()+"\nv1");
    }

    /**
     * 为 VM 锁定版本的单值转换计算独立摘要，原始摘要仍保留全精度冲突检测。
     * 公共块缩放等后续变化不在此转换内；读回值若进一步改变仍必须报告存储冲突。
     * @param point 原始点键
     * @param measurement 原始有限数值
     * @return 仅供原点读回比对的 SHA-256 摘要
     */
    public static String storageHash(PointKey point,double measurement) {
        return contentHash(point,VmValueIdentity.storedValue(measurement));
    }

    /**
     * 将持久化规范标签还原为受限映射。
     * @param canonical 数据库中已经规范化的标签 JSON
     * @return 标签映射
     * @throws IllegalStateException 规范元数据损坏
     */
    public static Map<String,String> labels(String canonical) {
        try { return JSON.readValue(canonical,new TypeReference<Map<String,String>>() {}); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("METRIC_KEY_CORRUPT",invalid); }
    }

    /**
     * 编码已排序标签；键均为固定 ASCII，因此 Java 排序和 UTF-8 排序一致。
     * @param labels 规范排序的标签映射
     * @return 紧凑 JSON
     */
    private static String encode(Map<String,String> labels) {
        try { return JSON.writeValueAsString(labels); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("METRIC_KEY_ENCODING_FAILED",invalid); }
    }

    /**
     * 计算不包含原始指标数值的固定长度标识。
     * @param canonical 待摘要的规范字节文本
     * @return 小写 SHA-256 十六进制
     */
    public static String digest(String canonical) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable",impossible); }
    }
}
