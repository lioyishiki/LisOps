package io.lisops.controlplane.recovery;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.controlplane.identity.IdentityActions;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class RecoveryProofs {
    record Account(UUID userId, Set<String> roleCodes) {}
    record Role(String code, Set<String> actions) {}
    record Grant(UUID grantId, UUID hostId, UUID userId, UUID roleId) {}
    private record GrantTarget(UUID hostId, UUID userId, UUID roleId) {}

    private final String generation;
    private final Map<UUID, Account> accounts;
    private final Map<String, Role> roles;
    private final Set<Grant> grants;

    private RecoveryProofs(String generation, Map<UUID, Account> accounts, Map<String, Role> roles, Set<Grant> grants) {
        this.generation = generation;
        this.accounts = Map.copyOf(accounts);
        this.roles = Map.copyOf(roles);
        this.grants = Set.copyOf(grants);
    }

    static RecoveryProofs parse(JsonNode manifest) {
        Map<String, Role> roles = parseRoles(array(manifest, "roles"));
        Map<UUID, Account> accounts = parseAccounts(array(manifest, "accounts"), roles.keySet());
        Set<Grant> grants = parseGrants(array(manifest, "hostGrants"), accounts.keySet());
        return new RecoveryProofs(RecoveryManifest.text(manifest, "recoveryGeneration"), accounts, roles, grants);
    }

    Account account(UUID userId) {
        Account account = accounts.get(userId);
        if (account == null) throw invalid();
        return account;
    }

    String generation() { return generation; }
    Map<UUID, Account> accounts() { return accounts; }
    Role role(String code) { return roles.get(code); }
    Set<Grant> grants() { return grants; }

    private static Map<String, Role> parseRoles(JsonNode entries) {
        Map<String, Role> roles = new HashMap<>();
        for (JsonNode entry : entries) {
            evidence(entry);
            String code = roleCode(RecoveryManifest.text(entry, "code"));
            Set<String> actions = strings(array(entry, "actions"));
            if (!IdentityActions.ALL.containsAll(actions) || roles.putIfAbsent(code, new Role(code, actions)) != null) throw invalid();
        }
        return roles;
    }

    private static Map<UUID, Account> parseAccounts(JsonNode entries, Set<String> knownRoles) {
        Map<UUID, Account> accounts = new HashMap<>();
        for (JsonNode entry : entries) {
            evidence(entry);
            UUID userId = uuid(entry, "userId");
            Set<String> roleCodes = strings(array(entry, "roleCodes"));
            if (!entry.path("enabled").isBoolean() || !entry.path("enabled").booleanValue()
                    || !knownRoles.containsAll(roleCodes)
                    || accounts.putIfAbsent(userId, new Account(userId, roleCodes)) != null) throw invalid();
        }
        return accounts;
    }

    private static Set<Grant> parseGrants(JsonNode entries, Set<UUID> accountIds) {
        Set<Grant> grants = new HashSet<>();
        Set<UUID> grantIds = new HashSet<>();
        Set<GrantTarget> targets = new HashSet<>();
        for (JsonNode entry : entries) {
            evidence(entry);
            if (entry.hasNonNull("userId") == entry.hasNonNull("roleId")) throw invalid();
            UUID userId = entry.hasNonNull("userId") ? uuid(entry, "userId") : null;
            UUID roleId = entry.hasNonNull("roleId") ? uuid(entry, "roleId") : null;
            Grant grant = new Grant(uuid(entry, "grantId"), uuid(entry, "hostId"), userId, roleId);
            if (userId != null && !accountIds.contains(userId) || !grantIds.add(grant.grantId())
                    || !targets.add(new GrantTarget(grant.hostId(), userId, roleId))) throw invalid();
            grants.add(grant);
        }
        return grants;
    }

    private static Set<String> strings(JsonNode entries) {
        Set<String> selected = new HashSet<>();
        for (JsonNode entry : entries) {
            if (!entry.isTextual() || entry.textValue().isBlank() || !selected.add(entry.textValue())) throw invalid();
        }
        return Set.copyOf(selected);
    }

    private static JsonNode array(JsonNode document, String field) {
        JsonNode entries = document.path(field);
        if (!entries.isArray()) throw invalid();
        return entries;
    }

    private static void evidence(JsonNode proof) {
        if (!proof.isObject() || !RecoveryManifest.text(proof, "evidenceSha256").matches("[0-9a-f]{64}")) throw invalid();
    }

    private static UUID uuid(JsonNode proof, String field) {
        String encoded = RecoveryManifest.text(proof, field);
        UUID id = UUID.fromString(encoded);
        if (!id.toString().equals(encoded)) throw invalid();
        return id;
    }

    private static String roleCode(String code) {
        if (!code.matches("[A-Za-z0-9_.-]{1,64}")) throw invalid();
        return code;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Recovery account, role or host grant proof is invalid");
    }
}
