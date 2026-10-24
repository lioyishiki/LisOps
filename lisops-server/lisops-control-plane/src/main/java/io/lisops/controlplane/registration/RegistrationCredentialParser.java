package io.lisops.controlplane.registration;

import io.lisops.foundation.http.ApiException;
import java.util.Base64;
import java.util.UUID;
import org.springframework.http.HttpStatus;

public final class RegistrationCredentialParser {
    private RegistrationCredentialParser() {}

    public static Parsed parse(String credential) {
        // Reject empty, malformed, oversized and non-canonical input before any database lookup.
        if (credential == null || credential.length() != 132) throw invalid();
        String[] segments = credential.split("\\.", -1);
        if (segments.length != 4 || !"lisreg1".equals(segments[0])
                || !canonicalEntropy(segments[1]) || !canonicalEntropy(segments[3])) throw invalid();
        try {
            UUID id = UUID.fromString(segments[2]);
            if (!id.toString().equals(segments[2])) throw invalid();
            return new Parsed(id, segments[1], segments[3]);
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    private static boolean canonicalEntropy(String encoded) {
        if (!encoded.matches("[A-Za-z0-9_-]{43}")) return false;
        byte[] decoded = Base64.getUrlDecoder().decode(encoded);
        return decoded.length == 32 && Base64.getUrlEncoder().withoutPadding().encodeToString(decoded).equals(encoded);
    }

    static ApiException invalid() {
        return new ApiException("REGISTRATION_CREDENTIAL_INVALID", "注册凭证无效或已失效", HttpStatus.UNAUTHORIZED);
    }

    public record Parsed(UUID id, String recoveryGeneration, String secret) {
        @Override public String toString() { return "Parsed[secret=REDACTED]"; }
    }
}
