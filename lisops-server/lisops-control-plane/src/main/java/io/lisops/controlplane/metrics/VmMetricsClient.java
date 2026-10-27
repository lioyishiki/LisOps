package io.lisops.controlplane.metrics;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.BoundedHttpTransport;
import io.lisops.foundation.integration.DependencyProperties;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.stereotype.Component;

/** 使用 VM 原始导入/导出接口，禁用查询聚合和隐式逻辑去重假设。 */
@Component
public class VmMetricsClient {
    private final URI endpoint;
    private final BoundedHttpTransport transport;
    private final ObjectMapper json;

    /**
     * 固定两秒总调用期限及十六 MiB 响应上限，不直接暴露 VM 给浏览器。
     * @param dependencies 内部 VM 原点配置
     * @param json 平台 JSON 编解码器
     */
    public VmMetricsClient(DependencyProperties dependencies,ObjectMapper json) {
        endpoint=dependencies.metrics().endpoint();
        Duration timeout=dependencies.metrics().timeout().compareTo(Duration.ofSeconds(2))>0 ? Duration.ofSeconds(2) : dependencies.metrics().timeout();
        transport=new BoundedHttpTransport(timeout,timeout,16*1024*1024);
        this.json=json.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    /**
     * VM 物理原点，不承诺不同物理行是不同逻辑点。
     * @param labels 原始精确系列标签
     * @param collectedAt 原点 UTC 毫秒
     * @param value 原始有限数值
     */
    public record RawPoint(String labels,long collectedAt,double value) {}

    /**
     * 有界原始导出请求。
     * @param series 固定精确系列，最多二十条
     * @param from 包含的 UTC 毫秒
     * @param to 不包含的 UTC 毫秒
     */
    public record Read(List<MetricPointIdentity.SeriesKey> series,long from,long to) {}

    /**
     * 单点写入不会被误称为跨 PG/VM 事务，必须随后精确原点核对。
     * @param point 精确规范点键
     * @param measurement 原始有限数值
     * @throws IOException VM 返回失败、调用超时或响应超限
     */
    public void write(MetricPointIdentity.PointKey point,double measurement) throws IOException {
        Map<String,String> labels=MetricPointIdentity.labels(point.labels());
        String metric=labels.get("__name__");
        StringBuilder sample=new StringBuilder(metric).append('{');
        labels.entrySet().stream().filter(label->!label.getKey().equals("__name__")).sorted(Map.Entry.comparingByKey()).forEach(label->{
            if (sample.charAt(sample.length()-1)!='{') sample.append(',');
            sample.append(label.getKey()).append("=\"").append(label.getValue()).append('"');
        });
        sample.append("} ").append(MetricPointIdentity.number(measurement)).append(' ').append(point.collectedAt()).append('\n');
        exchange(new Request.Builder().url(endpoint.resolve("/api/v1/import/prometheus").toString())
                .post(RequestBody.create(sample.toString(),MediaType.get("text/plain; charset=utf-8"))).build());
    }

    /**
     * 按精确标签和毫秒范围读取物理原点；任何响应格式或预算错误明确失败。
     * @param read 固定系列及半开范围
     * @return 最多十万条物理记录，不补零、不预聚合
     * @throws IOException VM 不可读、超限或响应不符合原点协议
     */
    public List<RawPoint> read(Read read) throws IOException {
        if (read.series().isEmpty() || read.series().size()>20 || read.from()>=read.to()) throw new IllegalArgumentException("VM_READ_INVALID");
        StringBuilder query=new StringBuilder("/api/v1/export?reduce_mem_usage=1&max_rows_per_line=1000&start=")
                .append(seconds(read.from())).append("&end=").append(seconds(read.to()-1));
        for (var series:read.series()) query.append("&match%5B%5D=").append(URLEncoder.encode(selector(series.labels()),StandardCharsets.UTF_8));
        byte[] body=exchange(new Request.Builder().url(endpoint.resolve(query.toString()).toString()).get().build());
        return parse(body,read);
    }

    /**
     * 解析 NDJSON 并逐行核验精确身份；异常标签或非有限值不能伪装合法原点。
     * @param body 有界响应字节
     * @param read 原始固定请求
     * @return 有界物理原点列表
     * @throws IOException 响应格式、标签、数量或数值不符合协议
     */
    List<RawPoint> parse(byte[] body,Read read) throws IOException {
        Map<Map<String,String>,String> allowed=new HashMap<>();
        for (var series:read.series()) allowed.put(MetricPointIdentity.labels(series.labels()),series.labels());
        List<RawPoint> points=new ArrayList<>();
        int physicalRecords=0;
        for (String line:new String(body,StandardCharsets.UTF_8).split("\n")) {
            if (line.isBlank()) continue;
            JsonNode row=json.readTree(line);
            if (row==null || !row.isObject()) throw new IOException("VM_EXPORT_INVALID");
            JsonNode measurements=row.get("values"); JsonNode timestamps=row.get("timestamps");
            Map<String,String> labels=parseLabels(row.get("metric"));
            if (!allowed.containsKey(labels) || measurements==null || timestamps==null || !measurements.isArray() || !timestamps.isArray()
                    || measurements.size()!=timestamps.size()) throw new IOException("VM_EXPORT_INVALID");
            physicalRecords+=measurements.size();
            if (physicalRecords>100000) throw new IOException("METRIC_RAW_RECORD_LIMIT");
            append(points,new ExportRow(allowed.get(labels),measurements,timestamps),read);
        }
        return List.copyOf(points);
    }

    /**
     * 核验每条物理记录并限制解析后的原始数量，包括重复点。
     * @param points 已读取的有界记录
     * @param exported 已匹配的标签及原始数组
     * @param read 固定时间边界
     * @throws IOException 数值、时间或记录数量不合法
     */
    private static void append(List<RawPoint> points,ExportRow exported,Read read) throws IOException {
        for (int index=0;index<exported.measurements().size();index++) {
            if (!exported.measurements().get(index).isNumber() || !exported.timestamps().get(index).isIntegralNumber() || !exported.timestamps().get(index).canConvertToLong()) throw new IOException("VM_EXPORT_INVALID");
            double measurement=exported.measurements().get(index).doubleValue(); long timestamp=exported.timestamps().get(index).longValue();
            if (!Double.isFinite(measurement)) throw new IOException("VM_EXPORT_NONFINITE");
            if (points.size()>=100000) throw new IOException("METRIC_RAW_RECORD_LIMIT");
            if (timestamp>=read.from() && timestamp<read.to()) points.add(new RawPoint(exported.labels(),timestamp,measurement));
        }
    }

    /**
     * 标签对象只接受字符串和目录规范身份键。
     * @param encoded VM 标签对象
     * @return 未经过宽松字符串转换的标签映射
     * @throws IOException 标签不是严格字符串对象
     */
    private static Map<String,String> parseLabels(JsonNode encoded) throws IOException {
        if (encoded==null || !encoded.isObject()) throw new IOException("VM_EXPORT_LABELS_INVALID");
        Map<String,String> labels=new HashMap<>();
        var fields=encoded.fields();
        while (fields.hasNext()) {
            var field=fields.next(); if (!field.getValue().isTextual()) throw new IOException("VM_EXPORT_LABELS_INVALID");
            labels.put(field.getKey(),field.getValue().textValue());
        }
        return labels;
    }

    /**
     * 一行导出的严格结构。
     * @param labels 已匹配的规范标签
     * @param measurements 原始数值数组
     * @param timestamps 原始整数毫秒数组
     */
    private record ExportRow(String labels,JsonNode measurements,JsonNode timestamps) {}

    /**
     * 精确 selector 只使用服务端规范标签，标签值已经由目录及 UUID 校验。
     * @param labels 规范标签 JSON
     * @return 不含正则或任意 MetricQL 的固定 selector
     */
    private static String selector(String labels) {
        return "{"+MetricPointIdentity.labels(labels).entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(label->label.getKey()+"=\""+label.getValue()+"\"").collect(java.util.stream.Collectors.joining(","))+"}";
    }

    /**
     * 将整数毫秒无精度损失地编码为 VM 接口秒值。
     * @param millis UTC 毫秒
     * @return 带三位小数的秒文本
     */
    private static String seconds(long millis) { return java.math.BigDecimal.valueOf(millis,3).toPlainString(); }

    /**
     * 执行现有有界 HTTP 传输，拒绝重定向及非成功响应。
     * @param request 完整内部请求
     * @return 成功响应正文
     * @throws IOException 请求失败或响应超限
     */
    private byte[] exchange(Request request) throws IOException {
        var response=transport.exchange(request);
        if (response.statusCode()<200 || response.statusCode()>299) throw new IOException("VM_REQUEST_REJECTED");
        return response.body();
    }

    /** 释放内部 HTTP 连接和未完成请求。 */
    @PreDestroy public void close() { transport.close(); }
}
