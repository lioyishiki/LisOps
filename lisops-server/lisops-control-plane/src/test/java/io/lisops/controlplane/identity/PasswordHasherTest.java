package io.lisops.controlplane.identity;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class PasswordHasherTest {
    private final PasswordHasher hasher = new PasswordHasher();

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
