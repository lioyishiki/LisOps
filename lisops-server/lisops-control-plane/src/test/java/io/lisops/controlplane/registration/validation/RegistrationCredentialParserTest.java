package io.lisops.controlplane.registration.validation;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecuritySecrets;
import java.util.HashSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证注册凭证规范编码、随机材料长度和错误响应脱敏。 */
class RegistrationCredentialParserTest {
    /** 验证规范凭证逐段解析正确，默认文本输出不泄露秘密。 */
    @Test void parsesOnlyCanonicalCredentialWithoutLeakingTheSecret() {
        String generation = SecuritySecrets.randomToken();
        String secret = SecuritySecrets.randomToken();
        UUID id = UUID.randomUUID();
        var parsed = RegistrationCredentialParser.parse("lisreg1." + generation + "." + id + "." + secret);
        assertThat(parsed.id()).isEqualTo(id);
        assertThat(parsed.recoveryGeneration()).isEqualTo(generation);
        assertThat(parsed.secret()).isEqualTo(secret);
        assertThat(parsed.toString()).doesNotContain(secret);
    }

    /** 验证空值、超长、错版本和结构错误统一拒绝且不回显输入。 */
    @Test void rejectsEveryMalformedBoundaryWithoutEchoingInput() {
        String valid = "lisreg1." + SecuritySecrets.randomToken() + "." + UUID.randomUUID() + "." + SecuritySecrets.randomToken();
        for (String malformed : new String[]{"", "SYNTHETIC_SECRET_MARKER", valid + ".", valid.substring(1),
                valid.replace("lisreg1", "lisreg2"), valid.replaceFirst("\\.", ".."), "A".repeat(4096)}) {
            assertThatThrownBy(() -> RegistrationCredentialParser.parse(malformed)).isInstanceOf(ApiException.class)
                    .hasMessage("注册凭证无效或已失效").hasMessageNotContaining("SYNTHETIC_SECRET_MARKER");
        }
        assertThatThrownBy(() -> RegistrationCredentialParser.parse(null)).isInstanceOf(ApiException.class);
    }

    /** 验证随机材料为三十二字节，连续一百次采样不重复。 */
    @Test void randomMaterialHasAtLeast256BitsAndOneHundredDistinctSamples() {
        var generated = new HashSet<String>();
        for (int index = 0; index < 100; index++) {
            String secret = SecuritySecrets.randomToken();
            assertThat(java.util.Base64.getUrlDecoder().decode(secret)).hasSize(32);
            generated.add(secret);
        }
        assertThat(generated).hasSize(100);
    }
}
