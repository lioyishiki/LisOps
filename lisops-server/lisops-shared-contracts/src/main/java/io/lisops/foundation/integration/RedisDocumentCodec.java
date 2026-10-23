package io.lisops.foundation.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.ApiException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;

final class RedisDocumentCodec {
    static final String FORMAT = "lisops.document.v1";
    private final ObjectMapper json;

    RedisDocumentCodec(ObjectMapper json) {
        this.json = json.copy().deactivateDefaultTyping().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES);
    }

    String encode(RedisDocument document) {
        validate(document);
        try {
            return json.writeValueAsString(new DocumentEnvelope(FORMAT, document));
        } catch (JsonProcessingException rejected) {
            throw invalidData();
        }
    }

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

    static void validate(RedisDocument document) {
        if (document == null || document.text() == null || document.text().getBytes(StandardCharsets.UTF_8).length > 8192
                || document.revision() < 0 || document.revision() > 1_000_000)
            throw new IllegalArgumentException("redis document invalid");
    }

    private static ApiException invalidData() {
        return new ApiException("REDIS_DATA_INVALID", "缓存数据格式不受支持", HttpStatus.BAD_GATEWAY);
    }

    private record DocumentEnvelope(String format, RedisDocument document) {}
}
