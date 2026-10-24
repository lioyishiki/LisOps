package io.lisops.controlplane.recovery;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Map;

final class RecoverySigning {
    static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());
    private final PrivateKey privateKey;

    RecoverySigning(Path keyFile, String publicKey) throws IOException, GeneralSecurityException {
        if (!Files.isRegularFile(keyFile, LinkOption.NOFOLLOW_LINKS) || Files.size(keyFile) > 4096) {
            throw new IllegalArgumentException("Recovery signing key file is invalid");
        }
        byte[] encoded = Base64.getDecoder().decode(Files.readString(keyFile).strip());
        privateKey = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(encoded));
        java.util.Arrays.fill(encoded, (byte) 0);
        requireMatchingPublicKey(publicKey);
    }

    private void requireMatchingPublicKey(String encoded) throws GeneralSecurityException {
        PublicKey expected = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(encoded)));
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(privateKey);
        signer.update(new byte[]{1});
        byte[] proof = signer.sign();
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(expected);
        verifier.update(new byte[]{1});
        if (!verifier.verify(proof)) throw new GeneralSecurityException("Recovery key pair does not match");
    }

    byte[] envelope(JsonNode manifest) throws IOException, GeneralSecurityException {
        byte[] payload = JSON.writeValueAsBytes(manifest);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(privateKey);
        signer.update(payload);
        return JSON.writeValueAsBytes(Map.of("payload", encode(payload), "signature", encode(signer.sign())));
    }

    static void replace(Path destination, byte[] bytes) throws IOException {
        Path pending = Files.createTempFile(destination.getParent(), ".recovery-", ".pending");
        try {
            try (FileChannel channel = FileChannel.open(pending, StandardOpenOption.WRITE)) {
                ByteBuffer pendingBytes = ByteBuffer.wrap(bytes);
                while (pendingBytes.hasRemaining()) channel.write(pendingBytes);
                channel.force(true);
            }
            Files.move(pending, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            forceDirectory(destination.getParent());
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static void forceDirectory(Path directory) throws IOException {
        // Windows rejects opening directories as FileChannel; the files themselves were forced before atomic replacement.
        if (System.getProperty("os.name").startsWith("Windows")) return;
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
