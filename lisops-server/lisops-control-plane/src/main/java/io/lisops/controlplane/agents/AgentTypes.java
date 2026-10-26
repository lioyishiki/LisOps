package io.lisops.controlplane.agents;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class AgentTypes {
    private AgentTypes() {}
    public enum Platform {
        LINUX("linux-amd64"), WINDOWS("windows-amd64");
        private final String wire;
        Platform(String wire) { this.wire=wire; }
        @JsonValue public String wire() { return wire; }
        @JsonCreator public static Platform parse(String wire) {
            for (Platform platform:values()) if (platform.wire.equals(wire)) return platform;
            throw new IllegalArgumentException("Unsupported agent platform");
        }
    }
    public enum Status { ONLINE, OFFLINE, REVOKED }
    public record Registration(@NotNull UUID hostId, @NotBlank @Size(max=512) String bootstrapToken,
                               @NotBlank @Size(max=256) String name, @NotNull Platform platform,
                               @NotNull @Size(max=64) List<@NotBlank @Pattern(regexp="[A-Z][A-Z0-9_]{0,63}") String> capabilities) {
        @Override public String toString() { return "Registration[bootstrapToken=REDACTED]"; }
    }
    public record Identity(UUID agentId, String credential, String recoveryGeneration) {
        @Override public String toString() { return "Identity[agentId=" + agentId + ",credential=REDACTED]"; }
    }
    public record Agent(UUID id, UUID hostId, String name, Platform platform, List<String> capabilities,
                        Status status, Instant lastValidHeartbeatAt, long connectionEpoch, String disconnectReason,
                        Instant createdAt, Instant revokedAt) {}
    public record Page(List<Agent> items, long total, int page, int size) {}
    public record Rename(@NotBlank @Size(max=256) String name) {}
    public record Probe(UUID agentId, long connectionEpoch, String correlationId, Instant receivedAt,
                        Platform platform, String hostname, String agentVersion, List<String> capabilities) {}
    public record Authentication(@NotNull UUID agentId, @NotBlank @Size(max=512) String credential) {
        @Override public String toString() { return "Authentication[credential=REDACTED]"; }
    }
    public record Authenticated(UUID agentId, UUID hostId, String recoveryGeneration, Platform platform,
                                List<String> capabilities, long credentialVersion) {}
    public record Allocation(@NotNull UUID requestId, @NotNull UUID agentId, @NotBlank @Size(max=512) String credential,
                             @NotBlank @Size(max=128) String gatewayId, @NotBlank @Size(max=128) String connectionId,
                             @NotBlank @Size(max=64) String recoveryGeneration) {
        @Override public String toString() { return "Allocation[agentId=" + agentId + ",credential=REDACTED]"; }
    }
    public record Allocated(UUID agentId, long connectionEpoch, String recoveryGeneration) {}
    public record Connection(@NotNull UUID agentId, @NotBlank @Size(max=128) String gatewayId,
                             @NotBlank @Size(max=128) String connectionId, @Min(1) @Max(9007199254740991L) long connectionEpoch,
                             @NotBlank @Size(max=64) String recoveryGeneration) {}
    public record Close(@NotNull UUID agentId, @NotBlank @Size(max=128) String gatewayId,
                        @NotBlank @Size(max=128) String connectionId, @Min(1) @Max(9007199254740991L) long connectionEpoch,
                        @NotBlank @Size(max=64) String recoveryGeneration, @NotBlank @Size(max=64) String reason) {
        public Connection connection() { return new Connection(agentId,gatewayId,connectionId,connectionEpoch,recoveryGeneration); }
    }
    public record Validation(@NotNull UUID agentId, @NotBlank @Size(max=128) String gatewayId,
                             @NotBlank @Size(max=128) String connectionId, @Min(1) @Max(9007199254740991L) long connectionEpoch,
                             @NotBlank @Size(max=64) String recoveryGeneration, @NotBlank @Size(max=512) String credential) {
        public Connection connection() { return new Connection(agentId,gatewayId,connectionId,connectionEpoch,recoveryGeneration); }
        @Override public String toString() { return "Validation[agentId=" + agentId + ",credential=REDACTED]"; }
    }
    public record Heartbeat(boolean accepted, Instant lastValidHeartbeatAt, Status status) {}
    public record HeartbeatRequest(@NotNull UUID agentId,@NotBlank @Size(max=128) String gatewayId,
                                   @NotBlank @Size(max=128) String connectionId,@Min(1) @Max(9007199254740991L) long connectionEpoch,
                                   @NotBlank @Size(max=64) String recoveryGeneration,@NotNull Platform platform,
                                   @NotBlank @Size(max=506) String hostname,@NotBlank @Size(max=128) String agentVersion,
                                   @NotNull @Size(max=64) List<@NotBlank @Pattern(regexp="[A-Z][A-Z0-9_]{0,63}") String> capabilities) {
        public Connection connection() { return new Connection(agentId,gatewayId,connectionId,connectionEpoch,recoveryGeneration); }
    }
    public record Accepted(boolean accepted) {}
    public record Valid(boolean valid) {}
}
