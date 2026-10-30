package io.lisops.controlplane.evidence.validation;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.foundation.http.ApiException;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 独立核对平台归档前脱敏，不以探针已脱敏作为可信前提。 */
class EvidenceLogSanitizerTest {
    /** 带引号键、Bearer及连接串中的凭据不能进入对象。 */
    @Test void removesQuotedSecretsHeadersAndCredentialUris() {
        var sanitized=EvidenceLogSanitizer.sanitized(response("{\"password\":\"secret-one\",\"token\":\"secret-two\"}",
                "Authorization: Bearer secret-three", "db=postgres://user:secret-four@db.internal/sample"));
        String encoded=sanitized.content().toString();
        assertThat(encoded).doesNotContain("secret-one","secret-two","secret-three","secret-four").contains("REDACTED");
    }
    /** 私钥跨行状态保持到END，不能只隐藏头尾留下base64正文。 */
    @Test void removesCompleteMultilinePrivateKey() {
        String begin=String.join(" ","-----BEGIN","PRIVATE","KEY-----"),end=String.join(" ","-----END","PRIVATE","KEY-----");
        var sanitized=EvidenceLogSanitizer.sanitized(response(begin,"private-base64-content",end,"ordinary message"));
        assertThat(sanitized.content().toString()).doesNotContain("private-base64-content").contains("ordinary message");
        assertThat(sanitized.content().path("lines").get(1).path("text").asText()).isEqualTo("[REDACTED_PRIVATE_KEY]");
    }
    /** 无法安全脱敏的二进制输入拒绝，禁止原文回退。 */
    @Test void binaryContentIsRejected() {
        assertThatThrownBy(()->EvidenceLogSanitizer.sanitized(response("binary\0secret"))).isInstanceOf(ApiException.class);
    }
    /**
     * 构造明确合成的逐行日志响应。
     * @param texts 测试行
     * @return 合成来源
     */
    private EvidenceTypes.Response response(String... texts) {
        var content=new ObjectMapper().registerModule(new io.lisops.foundation.http.EntityIdJsonModule()).createObjectNode(); var lines=content.putArray("lines");
        for(String text:texts) lines.addObject().put("timestamp","2026-10-27T00:00:00Z").put("text",text);
        Instant now=Instant.parse("2026-10-27T00:00:00Z");
        return new EvidenceTypes.Response(nextId(),nextId(),1,UUID.randomUUID(),EvidenceTypes.Type.LOG_WINDOW,
                EvidenceTypes.Status.AVAILABLE,"OK",now,now,"os-log",false,Set.of(),content);
    }
}
