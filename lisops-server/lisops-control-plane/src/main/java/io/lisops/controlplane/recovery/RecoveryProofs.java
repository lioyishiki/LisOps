package io.lisops.controlplane.recovery;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.controlplane.identity.IdentityActions;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 解析已声明证据的账户、角色和主机授权恢复范围。 */
final class RecoveryProofs {
    /** 描述签名清单允许重新证明的账户及角色编码集合。 */
    record Account(UUID userId, Set<String> roleCodes) {}
    /** 承载签名恢复清单中某角色的完整动作证明。 */
    record Role(String code, Set<String> actions) {}
    /** 描述签名清单明确允许恢复的主机授权及唯一目标。 */
    record Grant(UUID grantId, UUID hostId, UUID userId, UUID roleId) {}
    /** 描述恢复主机授权目标组合，供检测重复授权范围。 */
    private record GrantTarget(UUID hostId, UUID userId, UUID roleId) {}

    private final String generation;
    private final Map<UUID, Account> accounts;
    private final Map<String, Role> roles;
    private final Set<Grant> grants;

    /** 复制并冻结已验证的代际、账户、角色和授权证明集合。 */
    private RecoveryProofs(String generation, Map<UUID, Account> accounts, Map<String, Role> roles, Set<Grant> grants) {
        this.generation = generation;
        this.accounts = Map.copyOf(accounts);
        this.roles = Map.copyOf(roles);
        this.grants = Set.copyOf(grants);
    }

    /** 将清单角色、账户和主机授权解析为不可变证明集合。 */
    static RecoveryProofs parse(JsonNode manifest) {
        Map<String, Role> roles = parseRoles(array(manifest, "roles"));
        Map<UUID, Account> accounts = parseAccounts(array(manifest, "accounts"), roles.keySet());
        Set<Grant> grants = parseGrants(array(manifest, "hostGrants"), accounts.keySet());
        return new RecoveryProofs(RecoveryManifest.text(manifest, "recoveryGeneration"), accounts, roles, grants);
    }

    /** 只允许重新证明清单明确列出的账户。 */
    Account account(UUID userId) {
        Account account = accounts.get(userId);
        if (account == null) throw invalid();
        return account;
    }

    /** 返回这些证明所绑定的恢复代际。 */
    String generation() { return generation; }
    /** 返回经过唯一性与角色引用检查的账户证明集合。 */
    Map<UUID, Account> accounts() { return accounts; }
    /** 按已验证的角色编码取得其动作证明。 */
    Role role(String code) { return roles.get(code); }
    /** 返回经过授权目标与唯一性校验的主机授权证明集合。 */
    Set<Grant> grants() { return grants; }

    /** 校验逐项证据摘要、已知动作和角色编码唯一性。 */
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

    /** 只接受启用且引用已知角色的唯一账户证明。 */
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

    /** 要求用户与角色目标二选一，拒绝重复授权标识或重复主机目标组合。 */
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

    /** 将文本数组转换为无空白、无重复的不可变集合。 */
    private static Set<String> strings(JsonNode entries) {
        Set<String> selected = new HashSet<>();
        for (JsonNode entry : entries) {
            if (!entry.isTextual() || entry.textValue().isBlank() || !selected.add(entry.textValue())) throw invalid();
        }
        return Set.copyOf(selected);
    }

    /** 要求证明字段为数组，拒绝缺失或错误类型。 */
    private static JsonNode array(JsonNode document, String field) {
        JsonNode entries = document.path(field);
        if (!entries.isArray()) throw invalid();
        return entries;
    }

    /** 要求每项证明含规范 SHA-256 证据摘要。 */
    private static void evidence(JsonNode proof) {
        if (!proof.isObject() || !RecoveryManifest.text(proof, "evidenceSha256").matches("[0-9a-f]{64}")) throw invalid();
    }

    /** 只接受规范小写 UUID 文本，避免同一身份具有多种输入形式。 */
    private static UUID uuid(JsonNode proof, String field) {
        String encoded = RecoveryManifest.text(proof, field);
        UUID id = UUID.fromString(encoded);
        if (!id.toString().equals(encoded)) throw invalid();
        return id;
    }

    /** 校验角色编码的受限字符集与长度。 */
    private static String roleCode(String code) {
        if (!code.matches("[A-Za-z0-9_.-]{1,64}")) throw invalid();
        return code;
    }

    /** 对不合法账户、角色或授权证明返回固定错误。 */
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Recovery account, role or host grant proof is invalid");
    }
}
