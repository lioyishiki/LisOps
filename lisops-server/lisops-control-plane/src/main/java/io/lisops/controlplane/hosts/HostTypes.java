package io.lisops.controlplane.hosts;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class HostTypes {
    private HostTypes() {}

    public enum Platform { LINUX, WINDOWS }
    public enum RegistrationStatus { UNREGISTERED, REGISTERED }

    public record Host(UUID id, String identifier, String name, String address, String description,
            Platform platform, RegistrationStatus registrationStatus, UUID groupId, long version,
            Instant createdAt, Instant updatedAt) {}

    public record HostCreate(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._-]{0,63}") String identifier,
            @NotBlank @Size(max = 128) String name,
            @NotBlank @Size(max = 253) String address,
            @Size(max = 1000) String description,
            @NotNull Platform platform, UUID groupId) {}

    public record HostUpdate(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._-]{0,63}") String identifier,
            @NotBlank @Size(max = 128) String name,
            @NotBlank @Size(max = 253) String address,
            @Size(max = 1000) String description,
            @NotNull Platform platform, UUID groupId, @NotNull @Min(0) Long version) {
        HostCreate fields() { return new HostCreate(identifier, name, address, description, platform, groupId); }
    }

    public record HostFilter(long page, int size, String sort, String order, UUID groupId,
            String name, RegistrationStatus status) {}

    public record Page<T>(List<T> items, long total, long page, int size) {}

    public record HostVersion(@NotNull UUID id, @NotNull @Min(0) Long version) {}
    public record BatchGroup(@NotEmpty @Size(max = 100) List<@NotNull @Valid HostVersion> hosts, UUID groupId) {}

    public record Group(UUID id, String name, long memberCount, long version,
            Instant createdAt, Instant updatedAt) {}
    public record GroupCreate(@NotBlank @Size(max = 128) String name) {}
    public record GroupUpdate(@NotBlank @Size(max = 128) String name, @NotNull @Min(0) Long version) {}

    public record Grant(UUID id, UUID hostId, UUID userId, UUID roleId, UUID createdBy, Instant createdAt) {}
    public record GrantCreate(UUID userId, UUID roleId) {}
}
