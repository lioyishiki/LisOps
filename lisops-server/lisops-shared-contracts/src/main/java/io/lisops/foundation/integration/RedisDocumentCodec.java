package io.lisops.foundation.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.ApiException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;

/** 仅支持版本化固定类型缓存文档，禁用多态反序列化并拒绝未知字段和尾随内容。 */
final class RedisDocumentCodec {
    static final String FORMAT = "lisops.document.v1";
    private final ObjectMapper json;

    /** 复制 JSON 配置并关闭默认多态类型，启用严格字段和创建参数校验。 */
    RedisDocumentCodec(ObjectMapper json) {
        this.json = json.copy().deactivateDefaultTyping().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES);
    }

    /** 先验证受支持文档，再序列化带格式标识的信封。 */
    String encode(RedisDocument document) {
        validate(document);
        try {
            return json.writeValueAsString(new DocumentEnvelope(FORMAT, document));
        } catch (JsonProcessingException rejected) {
            throw invalidData();
        }
    }

    /** 限制 JSON 字节数并严格验证格式标识和文档边界，损坏内容不返回假成功。 */
    RedisDocument decode(String serialized) {
        if (serialized.getBytes(StandardCharsets.UTF_8).length > 65536) throw invalidData();
        try {
            DocumentEnvelope envelope = json.readValue(serialized, DocumentEnvelope.class);
            if (envelope == null || !FORMAT.equals(envelope.format())) throw invalidData();
            validate(envelope.document());
            return envelope.document();
        } catch (JsonProcessingException | IllegalArgumentException rejected) {
            throw invalidData();
        }
    }

    /** 要求哈希字段恰好匹配固定契约，再解析并验证修订和文本。 */
    RedisDocument decodeHash(Map<String, String> fields) {
        if (!fields.keySet().equals(Set.of("format", "text", "revision")) || !FORMAT.equals(fields.get("format")))
            throw invalidData();
        try {
            RedisDocument document = new RedisDocument(fields.get("text"), Integer.parseInt(fields.get("revision")));
            validate(document);
            return document;
        } catch (IllegalArgumentException rejected) {
            throw invalidData();
        }
    }

    /** 要求文本字段存在且最多 8192 字节，允许空串，修订号为零到一百万。 */
    static void validate(RedisDocument document) {
        if (document == null || document.text() == null || document.text().getBytes(StandardCharsets.UTF_8).length > 8192
                || document.revision() < 0 || document.revision() > 1_000_000)
            throw new IllegalArgumentException("redis document invalid");
    }

    /** 创建统一不受支持缓存格式错误，不回显缓存内容。 */
    private static ApiException invalidData() {
        return new ApiException("REDIS_DATA_INVALID", "缓存数据格式不受支持", HttpStatus.BAD_GATEWAY);
    }

    /** 带固定格式标识的缓存文档信封，用于阻止任意类型解码。 */
    private record DocumentEnvelope(String format, RedisDocument document) {}
}
