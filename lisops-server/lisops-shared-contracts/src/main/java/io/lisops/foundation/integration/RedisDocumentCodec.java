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

    /**
     * 复制 JSON 配置并关闭默认多态类型，启用严格字段和创建参数校验。
     *
     * @param json 项目使用的 JSON 编码器；严格边界按需复制配置
     */
    RedisDocumentCodec(ObjectMapper json) {
        this.json = json.copy().deactivateDefaultTyping().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES);
    }

    /**
     * 先验证受支持文档，再序列化带格式标识的信封。
     *
     * @param document 受文本字节数和修订范围约束的缓存文档
     * @return 包含固定格式标识及受限文档的 JSON 字符串
     * @throws ApiException 受支持文档无法序列化为版本化 JSON
     * @throws IllegalArgumentException 文档或文本缺失、文本超限或修订号不在允许范围
     */
    String encode(RedisDocument document) {
        validate(document);
        try {
            return json.writeValueAsString(new DocumentEnvelope(FORMAT, document));
        } catch (JsonProcessingException rejected) {
            throw invalidData();
        }
    }

    /**
     * 限制 JSON 字节数并严格验证格式标识和文档边界，损坏内容不返回假成功。
     *
     * @param serialized 需要严格解析或计算消息摘要的 JSON 原文
     * @return 严格解码并完成文本和修订校验的文档，不会返回 null 作为容错结果
     * @throws ApiException JSON 超限、格式未知、文档不完整或字段边界非法
     */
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

    /**
     * 要求哈希字段恰好匹配固定契约，再解析并验证修订和文本。
     *
     * @param fields 待验证的 Redis 哈希字段，必须符合固定格式
     * @return 从恰好三个合法哈希字段解析的受限文档
     * @throws ApiException 哈希字段集合、格式、修订号或文本边界非法
     */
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

    /**
     * 要求文本字段存在且最多 8192 字节，允许空串，修订号为零到一百万。
     *
     * @param document 受文本字节数和修订范围约束的缓存文档
     * @throws IllegalArgumentException 文档或文本缺失、文本超过 8192 字节或修订不在允许范围
     */
    static void validate(RedisDocument document) {
        if (document == null || document.text() == null || document.text().getBytes(StandardCharsets.UTF_8).length > 8192
                || document.revision() < 0 || document.revision() > 1_000_000)
            throw new IllegalArgumentException("redis document invalid");
    }

    /**
     * 创建统一不受支持缓存格式错误，不回显缓存内容。
     *
     * @return 固定 REDIS_DATA_INVALID 上游数据错误，尚未抛出
     */
    private static ApiException invalidData() {
        return new ApiException("REDIS_DATA_INVALID", "缓存数据格式不受支持", HttpStatus.BAD_GATEWAY);
    }

    /**
     * 带固定格式标识的缓存文档信封，用于阻止任意类型解码。
     *
     * @param format 固定缓存信封格式标识 lisops.document.v1
     * @param document 受文本字节数和修订范围约束的缓存文档
     */
    private record DocumentEnvelope(String format, RedisDocument document) {}
}
