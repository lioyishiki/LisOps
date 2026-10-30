package io.lisops.controlplane.identity.validation;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 验证 Argon2id 独立盐、损坏摘要拒绝和 Unicode 密码边界。 */
class PasswordHasherTest {
    private final PasswordHasher hasher = new PasswordHasher();

    /** 验证同密独立盐、标准参数与正确密码匹配，并拒绝错误密码和损坏摘要。 */
    @Test void standardArgon2idUsesIndependentSaltAndRejectsWrongOrBrokenHashes() {
        String first = hasher.hash("SYNTHETIC-password-1234");
        String second = hasher.hash("SYNTHETIC-password-1234");
        assertNotEquals(first, second);
        assertTrue(first.startsWith("$argon2id$v=19$m=19456,t=2,p=1$"));
        assertTrue(hasher.matches("SYNTHETIC-password-1234", first));
        assertFalse(hasher.matches("SYNTHETIC-password-other", first));
        assertFalse(hasher.matches("SYNTHETIC-password-1234", first + "$extra"));
        assertFalse(hasher.matches("SYNTHETIC-password-1234", "$argon2id$v=19$m=19456,t=2,p=1$!$broken"));
        assertFalse(first.contains("SYNTHETIC"));
    }

    /** 验证密码码点和字节边界，不截断、不规范化且拒绝孤立代理字符。 */
    @Test void unicodePolicyCountsCodePointsWithoutTruncationOrNormalization() {
        assertDoesNotThrow(() -> hasher.validate("a".repeat(12)));
        assertThrows(IllegalArgumentException.class, () -> hasher.validate("a".repeat(11)));
        String maximum = "🚀".repeat(128);
        assertEquals(512, maximum.getBytes(StandardCharsets.UTF_8).length);
        assertDoesNotThrow(() -> hasher.validate(maximum));
        assertThrows(IllegalArgumentException.class, () -> hasher.validate("🚀".repeat(129)));
        assertThrows(IllegalArgumentException.class, () -> hasher.validate("a".repeat(12) + '\uD800'));
        String decomposed = "e\u0301".repeat(12);
        assertFalse(hasher.matches("é".repeat(12), hasher.hash(decomposed)));
    }
}
