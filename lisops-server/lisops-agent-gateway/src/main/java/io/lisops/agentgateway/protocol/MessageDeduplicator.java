package io.lisops.agentgateway.protocol;

import io.lisops.foundation.security.SecuritySecrets;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

public final class MessageDeduplicator {
    private final Map<String, String> digests = new LinkedHashMap<>();
    public void accept(String messageId, String serialized) {
        String digest = SecuritySecrets.sha256(serialized.getBytes(StandardCharsets.UTF_8));
        String previous = digests.putIfAbsent(messageId, digest);
        if (previous != null) throw new ProtocolFailure(previous.equals(digest) ? "MESSAGE_REPLAY" : "MESSAGE_CONFLICT");
        if (digests.size() > 1024) digests.remove(digests.keySet().iterator().next());
    }
}
