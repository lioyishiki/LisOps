package io.lisops.agentgateway.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.contracts.EntityId;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** 在套接字边界拒绝结构越界、额外标签、非有限数和歧义丢弃摘要。 */
public final class MetricPayloadGuard {
    /** 禁止创建静态协议检查器实例。 */
    private MetricPayloadGuard() {}

    /**
     * 核对批次全部点的字段和基本范围，身份及登记映射仍由控制面权威验证。
     * @param payload 指标批次载荷
     * @throws ProtocolFailure 格式或目录不满足合同
     */
    public static void batch(JsonNode payload) {
        fields(payload, Set.of("samples"));
        JsonNode samples = payload.path("samples");
        if (!samples.isArray() || samples.isEmpty() || samples.size() > 200) fail();
        Set<String> unique = new HashSet<>();
        for (JsonNode sample : samples) {
            sample(sample);
            if (!unique.add(sample.path("sampleId").asText())) fail();
        }
    }

    /**
     * 核对单点身份、采样时间和有界目录名称，业务合法性由控制面逐点裁决。
     * @param sample 一条外部观测
     * @throws ProtocolFailure 观测违反固定合同
     */
    private static void sample(JsonNode sample) {
        fields(sample, Set.of("sampleId", "metric", "dimensions", "collectedAt", "value", "sampleAgeMs", "availability", "reason"));
        uuid(sample.path("sampleId"));
        integer(sample.path("collectedAt"), 1, VersionRouter.MAX_INTEGER);
        integer(sample.path("sampleAgeMs"), 0, 86400000);
        dimensions(sample);
        availability(sample);
    }

    /**
     * 限制名称和维度的结构，不在网关提前拒绝可逐点裁决的目录归属错误。
     * @param sample 含目录名及维度的观测
     * @throws ProtocolFailure 名称、维度键或字符串边界非法
     */
    private static void dimensions(JsonNode sample) {
        JsonNode dimensions = sample.path("dimensions");
        if (!dimensions.isObject() || dimensions.size() > 1 || !sample.path("metric").isTextual()
                || !sample.path("metric").asText().matches("[a-z][a-z0-9_]{0,127}")) fail();
        dimensions.fields().forEachRemaining(field -> {
            if (!Set.of("mount", "device").contains(field.getKey()) || !field.getValue().isTextual()
                    || !field.getValue().asText().matches("[a-z][a-z0-9_]{0,63}")) fail();
        });
    }

    /**
     * 缺失不能冒充零值，真实数值也不能携带歧义缺失原因。
     * @param sample 已检查固定字段的观测
     * @throws ProtocolFailure 状态与数值不一致
     */
    private static void availability(JsonNode sample) {
        if ("AVAILABLE".equals(sample.path("availability").asText())) {
            if (!sample.path("value").isNumber() || !Double.isFinite(sample.path("value").doubleValue()) || !sample.path("reason").isNull()) fail();
        } else if ("UNAVAILABLE".equals(sample.path("availability").asText())) {
            if (!sample.path("value").isNull() || !sample.path("reason").isTextual()
                    || !sample.path("reason").asText().matches("[A-Z][A-Z0-9_]{0,63}")) fail();
        } else fail();
    }

    /**
     * 检查丢弃线索的固定代际、单调序号和精确点关联，不将摘要视为成功回执。
     * @param payload 丢弃线索载荷
     * @throws ProtocolFailure 格式或范围不符合摘要合同
     */
    public static void discard(JsonNode payload) {
        var expected = new HashSet<>(Set.of("spoolGeneration", "lossSeq", "points", "count", "reason", "from", "to", "summaryIncomplete"));
        if (payload != null && payload.has("missingSummaryCount")) expected.add("missingSummaryCount");
        fields(payload, expected);
        if (payload.has("missingSummaryCount")) integer(payload.path("missingSummaryCount"), 0, VersionRouter.MAX_INTEGER);
        uuid(payload.path("spoolGeneration"));
        integer(payload.path("lossSeq"), 1, VersionRouter.MAX_INTEGER);
        integer(payload.path("count"), 0, VersionRouter.MAX_INTEGER);
        integer(payload.path("from"), 1, VersionRouter.MAX_INTEGER);
        integer(payload.path("to"), payload.path("from").longValue(), VersionRouter.MAX_INTEGER);
        if (!payload.path("summaryIncomplete").isBoolean()
                || !Set.of("TTL_EXPIRED", "CAPACITY_EXCEEDED", "SUMMARY_INCOMPLETE").contains(payload.path("reason").asText())) fail();
        JsonNode points = payload.path("points");
        if (!points.isArray() || points.size() > 200 || points.size() > payload.path("count").longValue()
                || !payload.path("summaryIncomplete").booleanValue() && points.size() != payload.path("count").longValue()) fail();
        if ("SUMMARY_INCOMPLETE".equals(payload.path("reason").asText())) {
            if (!points.isEmpty() || payload.path("count").longValue() != 0 || !payload.path("summaryIncomplete").asBoolean()
                    || payload.path("missingSummaryCount").asLong() < 1) fail();
        } else if (points.isEmpty() || points.size() != payload.path("count").longValue()) fail();
        for (JsonNode point : points) {
            fields(point, Set.of("sampleId", "pointKeyHash"));
            uuid(point.path("sampleId"));
            if (!point.path("pointKeyHash").asText().matches("[a-f0-9]{64}")) fail();
        }
    }

    /**
     * 严格要求对象字段与合同完全一致。
     * @param value 需要检查的对象
     * @param expected 冻结字段集合
     * @throws ProtocolFailure 对象字段缺失或多余
     */
    public static void fields(JsonNode value, Set<String> expected) {
        if (value == null || !value.isObject() || value.size() != expected.size()) fail();
        for (String name : expected) if (!value.has(name)) fail();
    }

    /**
     * 拒绝通过小数或字符串编码的整数及跨语言精度溢出。
     * @param value 原始数值节点
     * @param minimum 含端点的下界
     * @param maximum 含端点的上界
     * @throws ProtocolFailure 整数类型或范围非法
     */
    public static void integer(JsonNode value, long minimum, long maximum) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < minimum || value.longValue() > maximum) fail();
    }

    /**
     * 只接受标准小写带横线 UUID，避免不同表示造成不一致关联。
     * @param value 文本标识节点
     * @throws ProtocolFailure 不是标准 UUID
     */
    public static void uuid(JsonNode value) {
        try {
            if (!value.isTextual() || !UUID.fromString(value.asText()).toString().equals(value.asText())) fail();
        } catch (IllegalArgumentException invalid) { fail(); }
    }

    /**
     * 只接受正 bigint 的规范十进制字符串，避免实体主键被浮点数舍入。
     *
     * @param value 实体身份的原始 JSON 节点
     * @throws ProtocolFailure 身份非字符串、格式歧义或超出 bigint
     */
    public static void entityId(JsonNode value) {
        try {
            if (value == null || !value.isTextual()) fail();
            EntityId.parse(value.textValue());
        } catch (IllegalArgumentException invalid) { fail(); }
    }

    /** 以固定码拒绝载荷，禁止把原始观测或日志写到错误文本。 */
    private static void fail() { throw new ProtocolFailure("INVALID_PAYLOAD"); }
}
