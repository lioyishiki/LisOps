package io.lisops.foundation.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.ApiException;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 验证缓存文档与哈希的固定契约及拒绝多态、未知格式和越界字段。 */
class RedisDocumentCodecTest {
    private final RedisDocumentCodec codec = new RedisDocumentCodec(new ObjectMapper());

    /** 验证 JSON 文档和哈希往返均得到相同受限 Java 类型。 */
    @Test void documentAndHashDecodeToTheSameBoundedJavaType() {
        RedisDocument original = new RedisDocument("synthetic", 7);
        assertThat(codec.decode(codec.encode(original))).isEqualTo(original);
        assertThat(codec.decodeHash(Map.of("format", RedisDocumentCodec.FORMAT, "text", "synthetic", "revision", "7")))
                .isEqualTo(original);
    }

    /** 验证非法 JSON、缺字段、未知格式和多态提示不能被解码为合法缓存。 */
    @Test void malformedUnknownAndPolymorphicDocumentsFailExplicitly() {
        for (String serialized : new String[]{"{broken", "null", "[]", "{}",
                "{\"format\":\"java.lang.Runtime\",\"document\":{\"text\":\"x\",\"revision\":1}}",
                "{\"format\":\"lisops.document.v1\",\"document\":{\"text\":\"x\",\"revision\":1,\"@class\":\"java.lang.Runtime\"}}",
                "{\"format\":\"lisops.document.v1\",\"document\":{\"text\":\"x\"}}"}) {
            assertThatThrownBy(() -> codec.decode(serialized)).isInstanceOf(ApiException.class)
                    .extracting(failure -> ((ApiException) failure).code()).isEqualTo("REDIS_DATA_INVALID");
        }
    }

    /** 验证未知哈希格式、非法修订和超限文本均明确报错。 */
    @Test void unknownHashFormatsAndUnboundedRevisionsFailExplicitly() {
        assertThatThrownBy(() -> codec.decodeHash(Map.of("format", "unknown", "text", "x", "revision", "1")))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> codec.decodeHash(Map.of("format", RedisDocumentCodec.FORMAT, "text", "x", "revision", "NaN")))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> codec.encode(new RedisDocument("x", -1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.encode(new RedisDocument("x".repeat(8193), 1))).isInstanceOf(IllegalArgumentException.class);
    }
}
