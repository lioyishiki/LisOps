package io.lisops.foundation.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.ApiException;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RedisDocumentCodecTest {
    private final RedisDocumentCodec codec = new RedisDocumentCodec(new ObjectMapper());

    @Test void documentAndHashDecodeToTheSameBoundedJavaType() {
        RedisDocument original = new RedisDocument("synthetic", 7);
        assertThat(codec.decode(codec.encode(original))).isEqualTo(original);
        assertThat(codec.decodeHash(Map.of("format", RedisDocumentCodec.FORMAT, "text", "synthetic", "revision", "7")))
                .isEqualTo(original);
    }

    @Test void malformedUnknownAndPolymorphicDocumentsFailExplicitly() {
        for (String serialized : new String[]{"{broken", "null", "[]", "{}",
                "{\"format\":\"java.lang.Runtime\",\"document\":{\"text\":\"x\",\"revision\":1}}",
                "{\"format\":\"lisops.document.v1\",\"document\":{\"text\":\"x\",\"revision\":1,\"@class\":\"java.lang.Runtime\"}}",
                "{\"format\":\"lisops.document.v1\",\"document\":{\"text\":\"x\"}}"}) {
            assertThatThrownBy(() -> codec.decode(serialized)).isInstanceOf(ApiException.class)
                    .extracting(failure -> ((ApiException) failure).code()).isEqualTo("REDIS_DATA_INVALID");
        }
    }

    @Test void unknownHashFormatsAndUnboundedRevisionsFailExplicitly() {
        assertThatThrownBy(() -> codec.decodeHash(Map.of("format", "unknown", "text", "x", "revision", "1")))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> codec.decodeHash(Map.of("format", RedisDocumentCodec.FORMAT, "text", "x", "revision", "NaN")))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> codec.encode(new RedisDocument("x", -1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.encode(new RedisDocument("x".repeat(8193), 1))).isInstanceOf(IllegalArgumentException.class);
    }
}
