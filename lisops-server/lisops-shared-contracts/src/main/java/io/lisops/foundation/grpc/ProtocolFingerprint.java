package io.lisops.foundation.grpc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.DescriptorProtos;
import io.lisops.contracts.ai.v1.Diagnosis;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public final class ProtocolFingerprint {
    private static final String SOURCE_SHA256 = verifyAndLoad();

    private ProtocolFingerprint() {}

    public static String sourceSha256() {
        return SOURCE_SHA256;
    }

    private static String verifyAndLoad() {
        try (var manifest = ProtocolFingerprint.class.getResourceAsStream("/META-INF/lisops/proto/generation.lock.json")) {
            if (manifest == null) {
                throw new IllegalStateException("Shared protobuf generation manifest missing");
            }
            var contract = new ObjectMapper().readTree(manifest);
            var canonical = Diagnosis.getDescriptor().toProto().toBuilder();
            canonical.getMessageTypeBuilderList().forEach(ProtocolFingerprint::clearImplicitJsonNames);
            byte[] descriptor = canonical.build().toByteArray();
            String fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(descriptor));
            if (!fingerprint.equals(contract.get("descriptorSha256").asText())) {
                throw new IllegalStateException("Shared protobuf descriptor fingerprint mismatch");
            }
            return contract.get("sourceSha256").asText();
        } catch (IOException | NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Shared protobuf manifest validation failed", exception);
        }
    }

    private static void clearImplicitJsonNames(DescriptorProtos.DescriptorProto.Builder message) {
        message.getFieldBuilderList().forEach(DescriptorProtos.FieldDescriptorProto.Builder::clearJsonName);
        message.getNestedTypeBuilderList().forEach(ProtocolFingerprint::clearImplicitJsonNames);
    }
}
