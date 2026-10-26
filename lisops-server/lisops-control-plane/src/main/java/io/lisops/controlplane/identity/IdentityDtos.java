package io.lisops.controlplane.identity;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

public final class IdentityDtos {
    private IdentityDtos() {}
    public record UserView(UUID id, String username, boolean enabled, Set<UUID> roleIds, long permissionVersion, Instant createdAt) {}
    public record RoleView(UUID id, String code, String name, boolean builtin, Set<String> actions) {}
    public record CreateUser(@NotBlank @Pattern(regexp = "[a-z0-9][a-z0-9_.-]{2,63}") String username,
                             @NotNull @Size(max = 256) String password, @NotNull @Size(max = 32) Set<@NotNull UUID> roleIds) {
        @Override public String toString() { return "CreateUser[REDACTED]"; }
    }
    public record UpdateUser(@NotNull Boolean enabled, @NotNull @Size(max = 32) Set<@NotNull UUID> roleIds) {}
    public record ResetPassword(@NotNull @Size(max = 256) String password) {
        @Override public String toString() { return "ResetPassword[REDACTED]"; }
    }
    public record CreateRole(@NotBlank @Pattern(regexp = "[A-Z][A-Z0-9_]{2,63}") String code,
                             @NotBlank @Size(max = 128) String name, @NotNull @Size(max = 10) Set<@NotBlank String> actions) {}
    public record UpdateRole(@NotBlank @Size(max = 128) String name, @NotNull @Size(max = 10) Set<@NotBlank String> actions) {}
}
