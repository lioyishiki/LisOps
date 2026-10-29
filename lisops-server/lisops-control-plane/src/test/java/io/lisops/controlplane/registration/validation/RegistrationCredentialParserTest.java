package io.lisops.controlplane.registration.validation;

import io.lisops.contracts.EntityId;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecuritySecrets;
import java.util.HashSet;
import org.junit.jupiter.api.Test;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证注册凭证规范编码、随机材料长度和错误响应脱敏。 */
class RegistrationCredentialParserTest {
    /** 验证规范凭证逐段解析正确，默认文本输出不泄露秘密。 */
    @Test void parsesOnlyCanonicalCredentialWithoutLeakingTheSecret() {
        String generation = SecuritySecrets.randomToken();
        String secret = SecuritySecrets.randomToken();
        EntityId id = nextId();
        var parsed = RegistrationCredentialParser.parse("lisreg2." + generation + "." + id + "." + secret);
        assertThat(parsed.id()).isEqualTo(id);
        assertThat(parsed.recoveryGeneration()).isEqualTo(generation);
        assertThat(parsed.secret()).isEqualTo(secret);
        assertThat(parsed.toString()).doesNotContain(secret);
    }

    /** 验证空值、超长、错版本和结构错误统一拒绝且不回显输入。 */
    @Test void rejectsEveryMalformedBoundaryWithoutEchoingInput() {
        String valid = "lisreg2." + SecuritySecrets.randomToken() + "." + nextId() + "." + SecuritySecrets.randomToken();
        for (String malformed : new String[]{"", "SYNTHETIC_SECRET_MARKER", valid + ".", valid.substring(1),
                valid.replace("lisreg2", "lisreg1"), valid.replaceFirst("\\.", ".."), "A".repeat(4096)}) {
            assertThatThrownBy(() -> RegistrationCredentialParser.parse(malformed)).isInstanceOf(ApiException.class)
                    .hasMessage("注册凭证无效或已失效").hasMessageNotContaining("SYNTHETIC_SECRET_MARKER");
        }
        assertThatThrownBy(() -> RegistrationCredentialParser.parse(null)).isInstanceOf(ApiException.class);
    }

    /** 十进制身份从最小值到正 long 上限都精确读取，旧 UUID 和非规范数值均拒绝。 */
    @Test void decimalIdentityPreservesEveryDigitAndRejectsLegacyEncoding() {
        String generation=SecuritySecrets.randomToken();
        String secret=SecuritySecrets.randomToken();
        for (String identity:new String[]{"1","9007199254740993","9223372036854775807"}) {
            var parsed=RegistrationCredentialParser.parse("lisreg2."+generation+"."+identity+"."+secret);
            assertThat(parsed.id().toString()).isEqualTo(identity);
        }
        for (String identity:new String[]{"0","01","+1","-1","1.0","1e3"," 1","9223372036854775808",
                "00000000-0000-0000-0000-000000000001"}) {
            assertThatThrownBy(()->RegistrationCredentialParser.parse("lisreg2."+generation+"."+identity+"."+secret))
                    .isInstanceOf(ApiException.class);
        }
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
