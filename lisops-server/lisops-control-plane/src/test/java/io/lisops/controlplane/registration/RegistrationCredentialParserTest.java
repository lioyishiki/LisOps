package io.lisops.controlplane.registration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecuritySecrets;
import java.util.HashSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RegistrationCredentialParserTest {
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

    @Test void rejectsEveryMalformedBoundaryWithoutEchoingInput() {
        String valid = "lisreg1." + SecuritySecrets.randomToken() + "." + UUID.randomUUID() + "." + SecuritySecrets.randomToken();
        for (String malformed : new String[]{"", "SYNTHETIC_SECRET_MARKER", valid + ".", valid.substring(1),
                valid.replace("lisreg1", "lisreg2"), valid.replaceFirst("\\.", ".."), "A".repeat(4096)}) {
            assertThatThrownBy(() -> RegistrationCredentialParser.parse(malformed)).isInstanceOf(ApiException.class)
                    .hasMessage("注册凭证无效或已失效").hasMessageNotContaining("SYNTHETIC_SECRET_MARKER");
        }
        assertThatThrownBy(() -> RegistrationCredentialParser.parse(null)).isInstanceOf(ApiException.class);
    }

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
