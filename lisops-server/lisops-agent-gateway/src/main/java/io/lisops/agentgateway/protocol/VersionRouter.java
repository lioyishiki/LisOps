package io.lisops.agentgateway.protocol;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public final class VersionRouter {
    public static final long MAX_INTEGER = 9007199254740991L;
    private static final Set<String> ENVELOPE = Set.of("protocolVersion", "messageId", "agentId", "connectionEpoch",
            "sequence", "correlationId", "type", "sentAt", "payload");
    private static final Set<String> BASIC = Set.of("platform", "hostname", "agentVersion", "capabilities");
    private static final Set<String> PROBE = Set.of("nonce", "platform", "hostname", "agentVersion", "capabilities");
    private final ObjectMapper json = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());

    public AgentEnvelope incoming(String serialized) {
        JsonNode envelope = document(serialized);
        fields(envelope, ENVELOPE);
        if (!envelope.path("protocolVersion").isIntegralNumber() || !envelope.path("protocolVersion").canConvertToInt()
                || envelope.path("protocolVersion").intValue() != 1)
            throw new ProtocolFailure("UNSUPPORTED_VERSION");
        String type = text(envelope, "type", 64);
        validatePayload(type, envelope.get("payload"));
        String correlation = correlation(envelope);
        if ("HEARTBEAT".equals(type) && correlation != null || "PROBE_RESPONSE".equals(type) && correlation == null)
            throw new ProtocolFailure("INVALID_CORRELATION");
        return new AgentEnvelope(1, identifier(envelope, "messageId"), identifier(envelope, "agentId"),
                positiveInteger(envelope, "connectionEpoch"), positiveInteger(envelope, "sequence"),
                correlation, type, timestamp(envelope, "sentAt"), envelope.get("payload"));
    }

    private JsonNode document(String serialized) {
        try (var parser = json.createParser(serialized)) {
            JsonNode decoded = json.readTree(parser);
            if (decoded == null || parser.nextToken() != null) throw new ProtocolFailure("INVALID_JSON");
            return decoded;
        } catch (IOException malformed) { throw new ProtocolFailure("INVALID_JSON"); }
    }

    private static void validatePayload(String type, JsonNode payload) {
        switch (type) {
            case "HEARTBEAT" -> { fields(payload, BASIC); basicInformation(payload); offeredCapabilities(payload); }
            case "PROBE_RESPONSE" -> { fields(payload, PROBE); basicInformation(payload); effectiveCapabilities(payload); nonce(payload); }
            default -> throw new ProtocolFailure("UNSUPPORTED_TYPE");
        }
    }

    private static void basicInformation(JsonNode payload) {
        if (!Set.of("linux-amd64", "windows-amd64").contains(text(payload, "platform", 64)))
            throw new ProtocolFailure("INVALID_PAYLOAD");
        text(payload, "hostname", 253); text(payload, "agentVersion", 64);
    }

    private static void effectiveCapabilities(JsonNode payload) {
        JsonNode capabilities = payload.get("capabilities");
        if (!capabilities.isArray() || capabilities.size() > 2) throw new ProtocolFailure("INVALID_PAYLOAD");
        Set<String> unique = new HashSet<>();
        for (JsonNode capability : capabilities) {
            if (!capability.isTextual() || !Set.of("HEARTBEAT", "BASIC_INFO").contains(capability.textValue())
                    || !unique.add(capability.textValue())) throw new ProtocolFailure("INVALID_PAYLOAD");
        }
    }

    private static void offeredCapabilities(JsonNode payload) {
        JsonNode capabilities = payload.get("capabilities");
        if (!capabilities.isArray() || capabilities.size() > 64) throw new ProtocolFailure("INVALID_PAYLOAD");
        Set<String> unique = new HashSet<>();
        for (JsonNode capability : capabilities) {
            if (!capability.isTextual() || !capability.textValue().matches("[A-Z][A-Z0-9_]{0,63}")
                    || !unique.add(capability.textValue())) throw new ProtocolFailure("INVALID_PAYLOAD");
        }
    }

    private static void fields(JsonNode document, Set<String> expected) {
        if (document == null || !document.isObject() || document.size() != expected.size()) throw new ProtocolFailure("INVALID_FIELDS");
        for (String key : expected) if (!document.has(key)) throw new ProtocolFailure("INVALID_FIELDS");
    }

    private static String text(JsonNode document, String key, int maximum) {
        JsonNode field = document.get(key);
        if (field == null || !field.isTextual() || field.textValue().isBlank()
                || field.textValue().codePointCount(0, field.textValue().length()) > maximum
                || field.textValue().chars().anyMatch(Character::isISOControl)) throw new ProtocolFailure("INVALID_PAYLOAD");
        return field.textValue();
    }

    private static String identifier(JsonNode document, String key) {
        String identifier = text(document, key, 128);
        if (!identifier.matches("[A-Za-z0-9][A-Za-z0-9._:-]*")) throw new ProtocolFailure("INVALID_IDENTIFIER");
        return identifier;
    }

    private static void nonce(JsonNode payload) {
        if (!text(payload, "nonce", 128).matches("[A-Za-z0-9._:-]{1,128}")) throw new ProtocolFailure("INVALID_PAYLOAD");
    }

    private static String correlation(JsonNode envelope) {
        return envelope.get("correlationId").isNull() ? null : identifier(envelope, "correlationId");
    }

    private static long positiveInteger(JsonNode envelope, String key) {
        JsonNode integer = envelope.get(key);
        if (!integer.isIntegralNumber() || !integer.canConvertToLong() || integer.longValue() < 1
                || integer.longValue() > MAX_INTEGER) throw new ProtocolFailure("INVALID_INTEGER");
        return integer.longValue();
    }

    private static String timestamp(JsonNode envelope, String key) {
        String timestamp = text(envelope, key, 64);
        try { Instant.parse(timestamp); }
        catch (DateTimeParseException invalid) { throw new ProtocolFailure("INVALID_TIMESTAMP"); }
        if (!timestamp.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z"))
            throw new ProtocolFailure("INVALID_TIMESTAMP");
        return timestamp;
    }
}
