package io.lisops.agentgateway.evidence;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.agentgateway.protocol.MetricPayloadGuard;
import io.lisops.agentgateway.protocol.ProtocolFailure;
import io.lisops.agentgateway.protocol.VersionRouter;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Set;

/** 冻结诊断请求和响应边界，拒绝任意命令、路径或来源扩展。 */
public final class EvidenceRequestGuard {
    /** 禁止实例化静态协议检查器。 */
    private EvidenceRequestGuard() {}

    /**
     * 校验内部请求的可信授权结构、有限参数和十秒总期限。
     * @param request 控制面签发的完整采集请求
     * @return 已校验且尚未到期的业务期限
     * @throws ProtocolFailure 请求、授权或期限非法
     */
    public static Instant validate(JsonNode request) {
        MetricPayloadGuard.fields(request, Set.of("hostId", "agentId", "connectionEpoch", "correlationId", "evidenceType", "deadline", "authorization", "parameters"));
        MetricPayloadGuard.entityId(request.path("hostId"));
        MetricPayloadGuard.entityId(request.path("agentId"));
        MetricPayloadGuard.uuid(request.path("correlationId"));
        MetricPayloadGuard.integer(request.path("connectionEpoch"), 1, VersionRouter.MAX_INTEGER);
        Instant deadline = timestamp(request.path("deadline"));
        Duration remaining = Duration.between(Instant.now(), deadline);
        if (remaining.isNegative() || remaining.isZero() || remaining.compareTo(Duration.ofSeconds(10)) > 0) fail();
        authorization(request);
        parameters(request);
        return deadline;
    }

    /**
     * 授权字段必须由内部可信链完整签发，不能用缺省版本或另一主机替代。
     * @param request 已检查顶层字段的内部请求
     * @throws ProtocolFailure 授权结构或绑定不合法
     */
    private static void authorization(JsonNode request) {
        JsonNode authorization = request.path("authorization");
        MetricPayloadGuard.fields(authorization, Set.of("userId", "hostId", "action", "recoveryGeneration", "permissionVersion", "policyVersion"));
        MetricPayloadGuard.entityId(authorization.path("userId"));
        if (!authorization.path("hostId").equals(request.path("hostId")) || !"evidence:read".equals(authorization.path("action").asText())
                || !"evidence-v1".equals(authorization.path("policyVersion").asText())
                || !authorization.path("recoveryGeneration").asText().matches("[A-Za-z0-9_-]{43}")) fail();
        MetricPayloadGuard.integer(authorization.path("permissionVersion"), 0, VersionRouter.MAX_INTEGER);
    }

    /**
     * 根据已实现能力应用独立参数白名单，不接受跨类型参数或执行内容。
     * @param request 已校验身份结构的请求
     * @throws ProtocolFailure 参数超限或能力未知
     */
    private static void parameters(JsonNode request) {
        JsonNode parameters = request.path("parameters");
        if ("PROCESS_SNAPSHOT".equals(request.path("evidenceType").asText())) {
            MetricPayloadGuard.fields(parameters, Set.of("limit", "sampleWindowMs"));
            MetricPayloadGuard.integer(parameters.path("limit"), 1, 100);
            MetricPayloadGuard.integer(parameters.path("sampleWindowMs"), 250, 1000);
        } else if ("LOG_WINDOW".equals(request.path("evidenceType").asText())) logParameters(parameters);
        else fail();
    }

    /**
     * 日志只能引用显式来源和有限历史窗口，不能传入任意文件路径。
     * @param parameters 固定日志参数对象
     * @throws ProtocolFailure 来源或窗口超限
     */
    private static void logParameters(JsonNode parameters) {
        MetricPayloadGuard.fields(parameters, Set.of("limit", "sourceId", "start", "end"));
        MetricPayloadGuard.integer(parameters.path("limit"), 1, 200);
        if (!parameters.path("sourceId").asText().matches("[a-z][a-z0-9_]{0,63}")) fail();
        Instant start = timestamp(parameters.path("start"));
        Instant end = timestamp(parameters.path("end"));
        if (!start.isBefore(end) || Duration.between(start, end).compareTo(Duration.ofMinutes(15)) > 0) fail();
    }

    /**
     * 只允许冻结响应字段和状态；内容由控制面按具体证据结构再次验证。
     * @param payload 探针响应载荷
     * @throws ProtocolFailure 响应违反固定字段、类型或质量码边界
     */
    public static void response(JsonNode payload) {
        MetricPayloadGuard.fields(payload, Set.of("evidenceType", "hostId", "status", "reason", "collectedAt", "source", "truncated", "quality", "content"));
        MetricPayloadGuard.entityId(payload.path("hostId"));
        if (!Set.of("PROCESS_SNAPSHOT", "LOG_WINDOW").contains(payload.path("evidenceType").asText())
                || !Set.of("AVAILABLE", "UNAVAILABLE", "REJECTED").contains(payload.path("status").asText())
                || !payload.path("reason").asText().matches("[A-Z][A-Z0-9_]{0,63}")
                || !payload.path("source").asText().matches("[A-Za-z0-9_-]{1,64}")
                || !payload.path("truncated").isBoolean() || !payload.path("content").isObject()) fail();
        timestamp(payload.path("collectedAt"));
        JsonNode quality = payload.path("quality");
        if (!quality.isArray() || quality.size() > 32) fail();
        for (JsonNode code : quality) if (!code.isTextual() || !code.asText().matches("[A-Z][A-Z0-9_]{0,63}")) fail();
    }

    /**
     * 读取必须显式采用 UTC 的时间。
     * @param value 时间文本节点
     * @return UTC 时间点
     * @throws ProtocolFailure 非文本、非 UTC 或不可解析
     */
    private static Instant timestamp(JsonNode value) {
        try {
            if (!value.isTextual() || value.asText().length() > 64 || !value.asText().endsWith("Z")) fail();
            return Instant.parse(value.asText());
        } catch (DateTimeParseException invalid) { throw new ProtocolFailure("INVALID_TIMESTAMP"); }
    }

    /** 使用固定拒绝码，防止响应原文进入日志或公开错误。 */
    private static void fail() { throw new ProtocolFailure("INVALID_PAYLOAD"); }
}
