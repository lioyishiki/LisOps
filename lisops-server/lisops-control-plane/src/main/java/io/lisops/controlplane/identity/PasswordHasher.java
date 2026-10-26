package io.lisops.controlplane.identity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.springframework.stereotype.Component;

@Component
public class PasswordHasher {
    private static final String PARAMETERS = "$argon2id$v=19$m=19456,t=2,p=1$";
    private final SecureRandom random = new SecureRandom();

    public void validate(String password) {
        if (password == null) throw new IllegalArgumentException("密码不符合长度要求");
        int points = password.codePointCount(0, password.length());
        if (points < 12 || points > 128 || password.getBytes(StandardCharsets.UTF_8).length > 512
                || password.codePoints().anyMatch(point -> point >= 0xD800 && point <= 0xDFFF)) {
            throw new IllegalArgumentException("密码不符合长度要求");
        }
    }

    public String hash(String password) {
        validate(password);
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        return PARAMETERS + encode(salt) + "$" + encode(derive(password, salt));
    }

    public boolean matches(String password, String encoded) {
        if (password == null || password.length() > 256 || encoded == null || !encoded.startsWith(PARAMETERS)) return false;
        String[] parts = encoded.substring(PARAMETERS.length()).split("\\$", -1);
        if (parts.length != 2) return false;
        try {
            byte[] salt = Base64.getDecoder().decode(parts[0]);
            byte[] expected = Base64.getDecoder().decode(parts[1]);
            return salt.length == 16 && expected.length == 32 && MessageDigest.isEqual(expected, derive(password, salt));
        } catch (IllegalArgumentException invalid) { return false; }
    }

    private static byte[] derive(String password, byte[] salt) {
        byte[] passwordBytes = password.getBytes(StandardCharsets.UTF_8);
        try {
            var parameters = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id).withVersion(19)
                    .withMemoryAsKB(19456).withIterations(2).withParallelism(1).withSalt(salt).build();
            var generator = new Argon2BytesGenerator();
            generator.init(parameters);
            byte[] digest = new byte[32];
            generator.generateBytes(passwordBytes, digest);
            return digest;
        } finally { Arrays.fill(passwordBytes, (byte) 0); }
    }
    private static String encode(byte[] bytes) { return Base64.getEncoder().withoutPadding().encodeToString(bytes); }
}
