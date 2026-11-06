package io.lisops.agentgateway.protocol;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Set;
import io.lisops.agentgateway.evidence.EvidenceRequestGuard;
import io.lisops.agentgateway.task.TaskPayloadGuard;
import org.springframework.stereotype.Component;

/** 严格解析协议版本及消息载荷，在进入连接业务前统一拒绝歧义和越界输入。 */
@Component
public final class VersionRouter {
    public static final long MAX_INTEGER = 9007199254740991L;
    private static final Set<String> ENVELOPE = Set.of("protocolVersion", "messageId", "agentId", "connectionEpoch",
            "sequence", "correlationId", "type", "sentAt", "payload");
    private static final Set<String> BASIC = Set.of("platform", "hostname", "agentVersion", "capabilities");
    private static final Set<String> PROBE = Set.of("nonce", "platform", "hostname", "agentVersion", "capabilities");
    private final ObjectMapper json = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());

    /**
     * 解析入站九字段信封并验证消息类型、关联关系、标识、序号及 UTC 时间。
     *
     * @param serialized 需要严格解析或计算消息摘要的 JSON 原文
     * @return 全部信封及载荷约束均通过的入站消息，不为 null
     * @throws ProtocolFailure JSON、版本、类型、字段、载荷、标识、序号或时间不符合协议
     */
    public AgentEnvelope incoming(String serialized) {
        JsonNode envelope = document(serialized);
        fields(envelope, ENVELOPE);
        if (!envelope.path("protocolVersion").isIntegralNumber() || !envelope.path("protocolVersion").canConvertToInt()
                || envelope.path("protocolVersion").intValue() != 1)
            throw new ProtocolFailure("UNSUPPORTED_VERSION");
        String type = text(envelope, "type", 64);
        validatePayload(type, envelope.get("payload"));
        String correlation = correlation(envelope);
        if (Set.of("HEARTBEAT", "METRICS_BATCH", "METRICS_DISCARD").contains(type) && correlation != null
                || Set.of("PROBE_RESPONSE", "EVIDENCE_RESPONSE", "TASK_ACK", "TASK_OUTPUT", "TASK_RESULT").contains(type) && correlation == null)
            throw new ProtocolFailure("INVALID_CORRELATION");
        MetricPayloadGuard.entityId(envelope.path("agentId"));
        return new AgentEnvelope(1, identifier(envelope, "messageId"), identifier(envelope, "agentId"),
                positiveInteger(envelope, "connectionEpoch"), positiveInteger(envelope, "sequence"),
                correlation, type, timestamp(envelope, "sentAt"), envelope.get("payload"));
    }

    /**
     * 解析单个 JSON 文档，拒绝重复键、空文档和尾随内容。
     *
     * @param serialized 需要严格解析或计算消息摘要的 JSON 原文
     * @return 单个严格 JSON 文档；空文档或尾随内容以异常拒绝
     * @throws ProtocolFailure JSON 不合法、重复字段、空文档或单文档后仍有尾随内容
     */
    private JsonNode document(String serialized) {
        try (var parser = json.createParser(serialized)) {
            JsonNode decoded = json.readTree(parser);
            if (decoded == null || parser.nextToken() != null) throw new ProtocolFailure("INVALID_JSON");
            return decoded;
        } catch (IOException malformed) { throw new ProtocolFailure("INVALID_JSON"); }
    }

    /**
     * 按消息类型选择已实现的心跳、探测、指标或只读证据契约。
     *
     * @param type 已登记且当前允许入站的协议类型
     * @param payload 已经由当前契约规定结构的 JSON 内容
     * @throws ProtocolFailure 类型不在当前白名单或载荷违反固定契约
     */
    private static void validatePayload(String type, JsonNode payload) {
        switch (type) {
            case "HEARTBEAT" -> { fields(payload, BASIC); basicInformation(payload); offeredCapabilities(payload); }
            case "PROBE_RESPONSE" -> { fields(payload, PROBE); basicInformation(payload); effectiveCapabilities(payload); nonce(payload); }
            case "METRICS_BATCH" -> MetricPayloadGuard.batch(payload);
            case "METRICS_DISCARD" -> MetricPayloadGuard.discard(payload);
            case "EVIDENCE_RESPONSE" -> EvidenceRequestGuard.response(payload);
            case "TASK_ACK", "TASK_OUTPUT", "TASK_RESULT" -> TaskPayloadGuard.incoming(type, payload);
            default -> throw new ProtocolFailure("UNSUPPORTED_TYPE");
        }
    }

    /**
     * 校验平台枚举及主机名、版本字符串的边界。
     *
     * @param payload 已经由当前契约规定结构的 JSON 内容
     * @throws ProtocolFailure 平台不受支持，或主机名及版本文本非法
     */
    private static void basicInformation(JsonNode payload) {
        if (!Set.of("linux-amd64", "windows-amd64").contains(text(payload, "platform", 64)))
            throw new ProtocolFailure("INVALID_PAYLOAD");
        text(payload, "hostname", 253); text(payload, "agentVersion", 64);
    }

    /**
     * 限制探测结果只返回平台已实现能力，并拒绝重复项。
     *
     * @param payload 已经由当前契约规定结构的 JSON 内容
     * @throws ProtocolFailure 能力不是数组、超过五项、重复或不是当前已启用能力
     */
    private static void effectiveCapabilities(JsonNode payload) {
        JsonNode capabilities = payload.get("capabilities");
        if (!capabilities.isArray() || capabilities.size() > 6) throw new ProtocolFailure("INVALID_PAYLOAD");
        Set<String> unique = new HashSet<>();
        for (JsonNode capability : capabilities) {
            if (!capability.isTextual() || !Set.of("HEARTBEAT", "BASIC_INFO", "METRICS", "PROCESS_SNAPSHOT", "LOG_WINDOW", "TASK_EXECUTION").contains(capability.textValue())
                    || !unique.add(capability.textValue())) throw new ProtocolFailure("INVALID_PAYLOAD");
        }
    }

    /**
     * 校验探针声明的能力名称及数量；未知名称允许声明但不会在此启用。
     *
     * @param payload 已经由当前契约规定结构的 JSON 内容
     * @throws ProtocolFailure 能力不是数组、超过 64 项、重复或名称不符合固定字符规则
     */
    private static void offeredCapabilities(JsonNode payload) {
        JsonNode capabilities = payload.get("capabilities");
        if (!capabilities.isArray() || capabilities.size() > 64) throw new ProtocolFailure("INVALID_PAYLOAD");
        Set<String> unique = new HashSet<>();
        for (JsonNode capability : capabilities) {
            if (!capability.isTextual() || !capability.textValue().matches("[A-Z][A-Z0-9_]{0,63}")
                    || !unique.add(capability.textValue())) throw new ProtocolFailure("INVALID_PAYLOAD");
        }
    }

    /**
     * 要求对象字段集合与契约完全一致，拒绝缺失和额外字段。
     *
     * @param document 待检查字段集合的 JSON 对象
     * @param expected 该层对象必须恰好具有的完整字段集合
     * @throws ProtocolFailure 输入不是对象，或字段数量及名称与预期集合不一致
     */
    private static void fields(JsonNode document, Set<String> expected) {
        if (document == null || !document.isObject() || document.size() != expected.size()) throw new ProtocolFailure("INVALID_FIELDS");
        for (String key : expected) if (!document.has(key)) throw new ProtocolFailure("INVALID_FIELDS");
    }

    /**
     * 读取非空文本，按 Unicode 码点限制长度并拒绝控制字符。
     *
     * @param document 保存受限文本字段的 JSON 对象
     * @param key 需要读取并校验的文本字段名
     * @param maximum 允许的 Unicode 码点数上限
     * @return 通过非空、Unicode 码点长度和控制字符校验的字段文本
     * @throws ProtocolFailure 字段缺失、非文本、空白、超出码点限制或含控制字符
     */
    private static String text(JsonNode document, String key, int maximum) {
        JsonNode field = document.get(key);
        if (field == null || !field.isTextual() || field.textValue().isBlank()
                || field.textValue().codePointCount(0, field.textValue().length()) > maximum
                || field.textValue().chars().anyMatch(Character::isISOControl)) throw new ProtocolFailure("INVALID_PAYLOAD");
        return field.textValue();
    }

    /**
     * 在文本约束之上限制标识字符，避免歧义和不可安全传递的标识。
     *
     * @param document 已经由当前契约规定结构的 JSON 内容
     * @param key 当前 JSON 对象中待校验字段的名称
     * @return 通过安全字符和长度校验的协议标识
     * @throws ProtocolFailure 文本标识不满足允许字符和长度约束
     */
    private static String identifier(JsonNode document, String key) {
        String identifier = text(document, key, 128);
        if (!identifier.matches("[A-Za-z0-9][A-Za-z0-9._:-]*")) throw new ProtocolFailure("INVALID_IDENTIFIER");
        return identifier;
    }

    /**
     * 校验探测随机挑战的长度和允许字符。
     *
     * @param payload 已经由当前契约规定结构的 JSON 内容
     * @throws ProtocolFailure 随机挑战不是符合长度及字符规则的非空文本
     */
    private static void nonce(JsonNode payload) {
        if (!text(payload, "nonce", 128).matches("[A-Za-z0-9._:-]{1,128}")) throw new ProtocolFailure("INVALID_PAYLOAD");
    }

    /**
     * 读取可空关联标识，非空值必须符合标识契约。
     *
     * @param envelope 已验证字段集合的九字段信封 JSON
     * @return 合法关联标识；信封明确使用 JSON null 时返回 null
     */
    private static String correlation(JsonNode envelope) {
        return envelope.get("correlationId").isNull() ? null : identifier(envelope, "correlationId");
    }

    /**
     * 仅接受 1 到跨语言安全整数上限之间的整数，拒绝浮点舍入。
     *
     * @param envelope 已经由当前契约规定结构的 JSON 内容
     * @param key 当前 JSON 对象中待校验字段的名称
     * @return 范围为 1 到 2^53-1 且未经过浮点舍入的整数
     * @throws ProtocolFailure 值不是可表示的整数，或超出 1 到 2^53-1 范围
     */
    private static long positiveInteger(JsonNode envelope, String key) {
        JsonNode integer = envelope.get(key);
        if (!integer.isIntegralNumber() || !integer.canConvertToLong() || integer.longValue() < 1
                || integer.longValue() > MAX_INTEGER) throw new ProtocolFailure("INVALID_INTEGER");
        return integer.longValue();
    }

    /**
     * 要求可解析且采用 Z 结尾的 UTC 时间，保持各语言协议表示一致。
     *
     * @param envelope 已经由当前契约规定结构的 JSON 内容
     * @param key 当前 JSON 对象中待校验字段的名称
     * @return 以 Z 结尾且可解析为 Instant 的原始 UTC 时间文本
     * @throws ProtocolFailure 时间不可解析，或没有使用以 Z 结尾的规范 UTC 文本
     */
    private static String timestamp(JsonNode envelope, String key) {
        String timestamp = text(envelope, key, 64);
        try { Instant.parse(timestamp); }
        catch (DateTimeParseException invalid) { throw new ProtocolFailure("INVALID_TIMESTAMP"); }
        if (!timestamp.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z"))
            throw new ProtocolFailure("INVALID_TIMESTAMP");
        return timestamp;
    }
}
