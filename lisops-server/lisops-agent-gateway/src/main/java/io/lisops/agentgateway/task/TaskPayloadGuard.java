package io.lisops.agentgateway.task;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.agentgateway.protocol.MetricPayloadGuard;
import io.lisops.agentgateway.protocol.ProtocolFailure;
import io.lisops.foundation.security.SecuritySecrets;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Set;

/** 在 WSS 信任边界验证受控任务载荷，输出字节预算独立于 JSON 字符数。 */
public final class TaskPayloadGuard {
    private static final Set<String> BASE = Set.of("taskId", "attempt", "commandHash");
    /** 禁止实例化边界校验器。 */
    private TaskPayloadGuard() {}

    /** 按已登记类型验证探针上报，不允许任意状态或任意字段。 @param type 消息类型 @param body 完整载荷 */
    public static void incoming(String type, JsonNode body) {
        switch (type) {
            case "TASK_ACK" -> ack(body);
            case "TASK_OUTPUT" -> output(body);
            case "TASK_RESULT" -> result(body);
            default -> throw invalid();
        }
    }

    /** 校验派发参数及摘要，命令和 argv 必须属于同一目录条目。 @param body 权威派发载荷 */
    public static void dispatch(JsonNode body) {
        fields(body, "hostId", "commandId", "catalogVersion", "args", "deadline", "recoveryGeneration");
        MetricPayloadGuard.entityId(body.path("hostId"));
        integer(body, "catalogVersion", 1, 1);
        if (!body.path("recoveryGeneration").isTextual() || !body.path("recoveryGeneration").asText().matches("[A-Za-z0-9_-]{43}")) throw invalid();
        String command = body.path("commandId").asText();
        Set<String> allowed = switch (command) {
            case "uname" -> Set.of("-a", "-s", "-r", "-m");
            case "id" -> Set.of("-u", "-g", "-G");
            default -> throw invalid();
        };
        JsonNode args = body.path("args");
        if (!args.isArray() || args.size() > 1) throw invalid();
        for (JsonNode argument : args) if (!argument.isTextual() || !allowed.contains(argument.asText())) throw invalid();
        String suffix = args.isEmpty() ? "" : args.get(0).asText();
        if (!SecuritySecrets.sha256(command + "\n1\n" + suffix).equals(body.path("commandHash").asText())) throw invalid();
        timestamp(body.path("deadline"), false);
    }

    /** 拒绝未实际启动却伪造的 STARTED 回执。 @param body 已解码 ACK */
    private static void ack(JsonNode body) {
        fields(body, "status", "pid", "startedAt", "reason");
        String status = body.path("status").asText();
        if (!Set.of("STARTED", "REJECTED").contains(status)) throw invalid();
        if (!body.path("pid").isNull()) integer(body, "pid", 1, Integer.MAX_VALUE);
        timestamp(body.path("startedAt"), true);
        reason(body);
        if (status.equals("STARTED") && (body.path("pid").isNull() || body.path("startedAt").isNull())) throw invalid();
    }

    /** 限制单块和索引范围，合并总预算由控制面持久事务再次裁决。 @param body 已解码输出块 */
    private static void output(JsonNode body) {
        fields(body, "index", "stream", "text");
        integer(body, "index", 0, 1023);
        if (!Set.of("stdout", "stderr").contains(body.path("stream").asText()) || !body.path("text").isTextual()
                || body.path("text").asText().getBytes(StandardCharsets.UTF_8).length > 16384) throw invalid();
    }

    /** 验证终态证据范围，不把进程未知当成可安全重试的失败。 @param body 已解码最终结果 */
    private static void result(JsonNode body) {
        fields(body, "status", "exitCode", "startedAt", "finishedAt", "requiresManualReview", "reason", "truncated", "outputChunks", "outputBytes", "outputHash");
        if (!Set.of("SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT").contains(body.path("status").asText())) throw invalid();
        if (!body.path("exitCode").isNull()) integer(body, "exitCode", Integer.MIN_VALUE, Integer.MAX_VALUE);
        timestamp(body.path("startedAt"), true); timestamp(body.path("finishedAt"), false);
        if (!body.path("requiresManualReview").isBoolean() || !body.path("truncated").isBoolean()) throw invalid();
        integer(body, "outputChunks", 0, 1024); integer(body, "outputBytes", 0, 1048576);
        hash(body.path("outputHash")); reason(body);
    }

    /** 合并类型必需字段并验证公共执行身份。 @param body 对象载荷 @param extra 类型特有字段 */
    private static void fields(JsonNode body, String... extra) {
        var expected = new java.util.HashSet<>(BASE);
        expected.addAll(java.util.List.of(extra));
        MetricPayloadGuard.fields(body, expected);
        MetricPayloadGuard.entityId(body.path("taskId"));
        integer(body, "attempt", 1, 100); hash(body.path("commandHash"));
    }

    /** 严格检查整数，不允许浮点或溢出转换。 @param body 字段所在对象 @param field 字段名 @param min 下界 @param max 上界 */
    private static void integer(JsonNode body, String field, long min, long max) {
        JsonNode number = body.path(field);
        if (!number.isIntegralNumber() || !number.canConvertToLong() || number.longValue() < min || number.longValue() > max) throw invalid();
    }
    /** 限制摘要为规范小写 SHA256。 @param field 摘要节点 */
    private static void hash(JsonNode field) { if (!field.isTextual() || !field.asText().matches("[0-9a-f]{64}")) throw invalid(); }
    /** 限制原因仅为固定安全标识。 @param body 包含原因的对象 */
    private static void reason(JsonNode body) { if (!body.path("reason").isTextual() || !body.path("reason").asText().matches("[A-Z0-9_]{0,128}")) throw invalid(); }
    /** 验证 UTC 时间，nullable 仅用于确实尚未开始的执行。 @param field 时间节点 @param nullable 是否允许空 */
    private static void timestamp(JsonNode field, boolean nullable) {
        if (nullable && field.isNull()) return;
        if (!field.isTextual() || field.asText().length() > 64 || !field.asText().endsWith("Z")) throw invalid();
        try { Instant.parse(field.asText()); }
        catch (DateTimeParseException malformed) { throw invalid(); }
    }
    /** 创建固定协议拒绝原因，避免泄露原始输出。 @return 协议拒绝异常 */
    private static ProtocolFailure invalid() { return new ProtocolFailure("INVALID_TASK_PAYLOAD"); }
}
