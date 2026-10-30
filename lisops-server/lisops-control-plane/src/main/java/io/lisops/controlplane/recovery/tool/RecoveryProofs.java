package io.lisops.controlplane.recovery.tool;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.controlplane.identity.validation.IdentityActions;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import io.lisops.contracts.EntityId;

/** 解析已声明证据的账户、角色和主机授权恢复范围。 */
final class RecoveryProofs {
    /**
     * 描述签名清单允许重新证明的账户及角色编码集合。
     *
     * @param userId 目标用户的唯一标识
     * @param roleCodes 该恢复账户被明确证明的角色编码集合
     */
    record Account(EntityId userId, Set<String> roleCodes) {}
    /**
     * 承载签名恢复清单中某角色的完整动作证明。
     *
     * @param code 角色的稳定业务编码
     * @param actions 角色应持有的完整动作权限集合
     */
    record Role(String code, Set<String> actions) {}
    /**
     * 描述签名清单明确允许恢复的主机授权及唯一目标。
     *
     * @param grantId 目标主机授权记录的唯一标识
     * @param hostId 目标主机资产的唯一标识
     * @param userId 目标用户的唯一标识
     * @param roleId 目标角色的唯一标识
     */
    record Grant(EntityId grantId, EntityId hostId, EntityId userId, EntityId roleId) {}
    /**
     * 描述恢复主机授权目标组合，供检测重复授权范围。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param userId 目标用户的唯一标识
     * @param roleId 目标角色的唯一标识
     */
    private record GrantTarget(EntityId hostId, EntityId userId, EntityId roleId) {}

    private final String generation;
    private final Map<EntityId, Account> accounts;
    private final Map<String, Role> roles;
    private final Set<Grant> grants;

    /**
     * 复制并冻结已验证的代际、账户、角色和授权证明集合。
     *
     * @param generation 目标身份或证明绑定的恢复代际
     * @param accounts 以账户标识索引的已验证恢复证明集合
     * @param roles 以角色编码索引的已验证动作证明集合
     * @param grants 签名清单中允许恢复的完整主机授权证明集合
     */
    private RecoveryProofs(String generation, Map<EntityId, Account> accounts, Map<String, Role> roles, Set<Grant> grants) {
        this.generation = generation;
        this.accounts = Map.copyOf(accounts);
        this.roles = Map.copyOf(roles);
        this.grants = Set.copyOf(grants);
    }

    /**
     * 将清单角色、账户和主机授权解析为不可变证明集合。
     *
     * @param manifest 当前操作已验证或待签署的恢复清单
     * @return 经过唯一性、已知角色和证据摘要校验的不可变恢复证明集合
     */
    static RecoveryProofs parse(JsonNode manifest) {
        Map<String, Role> roles = parseRoles(array(manifest, "roles"));
        Map<EntityId, Account> accounts = parseAccounts(array(manifest, "accounts"), roles.keySet());
        Set<Grant> grants = parseGrants(array(manifest, "hostGrants"), accounts.keySet());
        return new RecoveryProofs(RecoveryManifest.text(manifest, "recoveryGeneration"), accounts, roles, grants);
    }

    /**
     * 只允许重新证明清单明确列出的账户。
     *
     * @param userId 目标用户的唯一标识
     * @return 供认证使用的内部账户快照
     * @throws IllegalArgumentException 指定账户不在签名清单的已证明范围内
     */
    Account account(EntityId userId) {
        Account account = accounts.get(userId);
        if (account == null) throw invalid();
        return account;
    }

    /**
     * 返回这些证明所绑定的恢复代际。
     *
     * @return 当前证明集合绑定的恢复代际
     */
    String generation() { return generation; }
    /**
     * 返回经过唯一性与角色引用检查的账户证明集合。
     *
     * @return 按唯一账户标识索引的已验证恢复证明；没有账户时为空映射
     */
    Map<EntityId, Account> accounts() { return accounts; }
    /**
     * 按已验证的角色编码取得其动作证明。
     *
     * @param code 角色的稳定业务编码
     * @return 指定角色编码的恢复证明；该编码未包含在清单中时为 null
     */
    Role role(String code) { return roles.get(code); }
    /**
     * 返回经过授权目标与唯一性校验的主机授权证明集合。
     *
     * @return 清单允许恢复的主机授权证明集合；未声明授权时为空集合
     */
    Set<Grant> grants() { return grants; }

    /**
     * 校验逐项证据摘要、已知动作和角色编码唯一性。
     *
     * @param entries 待校验的角色、账户、授权或字符串证明 JSON 数组
     * @return 按唯一角色编码索引的恢复动作证明；没有角色时为空映射
     * @throws IllegalArgumentException 角色编码重复，或角色动作包含平台未知权限
     */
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

    /**
     * 只接受启用且引用已知角色的唯一账户证明。
     *
     * @param entries 待校验的角色、账户、授权或字符串证明 JSON 数组
     * @param knownRoles 角色证明中已通过校验的角色编码集合
     * @return 按唯一账户标识索引的已验证恢复证明；没有账户时为空映射
     * @throws IllegalArgumentException 账户标识重复，或引用了没有证明的角色编码
     */
    private static Map<EntityId, Account> parseAccounts(JsonNode entries, Set<String> knownRoles) {
        Map<EntityId, Account> accounts = new HashMap<>();
        for (JsonNode entry : entries) {
            evidence(entry);
            EntityId userId = entityId(entry, "userId");
            Set<String> roleCodes = strings(array(entry, "roleCodes"));
            if (!entry.path("enabled").isBoolean() || !entry.path("enabled").booleanValue()
                    || !knownRoles.containsAll(roleCodes)
                    || accounts.putIfAbsent(userId, new Account(userId, roleCodes)) != null) throw invalid();
        }
        return accounts;
    }

    /**
     * 要求用户与角色目标二选一，拒绝重复授权标识或重复主机目标组合。
     *
     * @param entries 待校验的角色、账户、授权或字符串证明 JSON 数组
     * @param accountIds 恢复清单中已证明的账户标识集合
     * @return 清单允许恢复的主机授权证明集合；未声明授权时为空集合
     * @throws IllegalArgumentException 授权目标没有严格二选一，或标识、主机与目标组合重复
     */
    private static Set<Grant> parseGrants(JsonNode entries, Set<EntityId> accountIds) {
        Set<Grant> grants = new HashSet<>();
        Set<EntityId> grantIds = new HashSet<>();
        Set<GrantTarget> targets = new HashSet<>();
        for (JsonNode entry : entries) {
            evidence(entry);
            if (entry.hasNonNull("userId") == entry.hasNonNull("roleId")) throw invalid();
            EntityId userId = entry.hasNonNull("userId") ? entityId(entry, "userId") : null;
            EntityId roleId = entry.hasNonNull("roleId") ? entityId(entry, "roleId") : null;
            Grant grant = new Grant(entityId(entry, "grantId"), entityId(entry, "hostId"), userId, roleId);
            if (userId != null && !accountIds.contains(userId) || !grantIds.add(grant.grantId())
                    || !targets.add(new GrantTarget(grant.hostId(), userId, roleId))) throw invalid();
            grants.add(grant);
        }
        return grants;
    }

    /**
     * 将文本数组转换为无空白、无重复的不可变集合。
     *
     * @param entries 待校验的角色、账户、授权或字符串证明 JSON 数组
     * @return 已校验无空白、无重复的不可变证明文本集合；空数组对应空集合
     * @throws IllegalArgumentException 证明数组中出现非文本、空白或重复元素
     */
    private static Set<String> strings(JsonNode entries) {
        Set<String> selected = new HashSet<>();
        for (JsonNode entry : entries) {
            if (!entry.isTextual() || entry.textValue().isBlank() || !selected.add(entry.textValue())) throw invalid();
        }
        return Set.copyOf(selected);
    }

    /**
     * 要求证明字段为数组，拒绝缺失或错误类型。
     *
     * @param document 包含必需字段的恢复清单或单项证明 JSON 对象
     * @param field 需要读取并严格校验类型的 JSON 字段名
     * @return 指定字段的 JSON 数组节点，不复制或转换字段类型
     * @throws IllegalArgumentException 必需字段不是 JSON 数组
     */
    private static JsonNode array(JsonNode document, String field) {
        JsonNode entries = document.path(field);
        if (!entries.isArray()) throw invalid();
        return entries;
    }

    /**
     * 要求每项证明含规范 SHA-256 证据摘要。
     *
     * @param proof 需要校验字段与证据的单项恢复证明
     * @throws IllegalArgumentException 证明不是对象，或证据摘要不是规范 SHA-256 十六进制文本
     */
    private static void evidence(JsonNode proof) {
        if (!proof.isObject() || !RecoveryManifest.text(proof, "evidenceSha256").matches("[0-9a-f]{64}")) throw invalid();
    }

    /**
     * 只接受规范正 bigint 十进制文本，避免同一身份具有多种输入形式。
     *
     * @param proof 需要校验字段与证据的单项恢复证明
     * @param field 需要读取并严格校验类型的 JSON 字段名
     * @return 由规范正 bigint 十进制文本解析的标识
     * @throws IllegalArgumentException 标识不是规范正 bigint 十进制文本
     */
    private static EntityId entityId(JsonNode proof, String field) {
        String encoded = RecoveryManifest.text(proof, field);
        return EntityId.parse(encoded);
    }

    /**
     * 校验角色编码的受限字符集与长度。
     *
     * @param code 角色的稳定业务编码
     * @return 通过受限字符集和长度校验的原角色编码
     * @throws IllegalArgumentException 角色编码不符合允许的字符集或长度
     */
    private static String roleCode(String code) {
        if (!code.matches("[A-Za-z0-9_.-]{1,64}")) throw invalid();
        return code;
    }

    /**
     * 对不合法账户、角色或授权证明返回固定错误。
     *
     * @return 表示当前身份、资源状态或证明范围无效的异常对象，由调用方决定何时抛出
     */
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Recovery account, role or host grant proof is invalid");
    }
}
