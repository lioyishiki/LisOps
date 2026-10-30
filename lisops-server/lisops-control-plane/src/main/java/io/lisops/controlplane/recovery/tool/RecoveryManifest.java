package io.lisops.controlplane.recovery.tool;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.foundation.security.SecuritySecrets;
import io.lisops.foundation.security.TrustedRecovery;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/** 在签名发布前校验恢复清单的时效、连续性、范围和独立停流证明。 */
final class RecoveryManifest {
    /** 禁止实例化只提供静态规则与类型定义的工具容器。 */
    private RecoveryManifest() {}

    /**
     * 依次验证清单身份、时效、独立证明、恢复隔离及历史连续性，首次激活要求空证明范围。
     *
     * @param candidate 待验证或签署发布的候选恢复清单
     * @param previous 上一份可信恢复快照；首次激活时为 null
     * @param clock 统一提供当前时刻的可替换时钟
     * @throws IllegalArgumentException 清单身份、时效、隔离证明、范围或历史连续性不满足要求
     */
    static void validate(JsonNode candidate, TrustedRecovery.Snapshot previous, Clock clock) {
        validateIdentity(candidate);
        validateWindow(candidate, clock);
        validateAttestations(candidate);
        validateRecoveryFences(candidate,previous);
        RecoveryProofs.parse(candidate);
        if (previous == null && (!candidate.path("accounts").isEmpty() || !candidate.path("roles").isEmpty()
                || !candidate.path("hostGrants").isEmpty())) invalid();
        validateChain(candidate, previous);
    }

    /**
     * 新隔离代际要求停流、写入隔离、独立高水位及完整连接覆盖的显式签名证明。
     *
     * @param candidate 待验证或签署发布的候选恢复清单
     * @param previous 上一份可信恢复快照；首次激活时为 null
     * @throws IllegalArgumentException 新的隔离代际缺少有效停流、写入隔离或连接高水位证明
     */
    private static void validateRecoveryFences(JsonNode candidate,TrustedRecovery.Snapshot previous) {
        if (previous==null || candidate.path("businessOpen").booleanValue()) return;
        for (String field:new String[]{"trafficClosed","writersFenced","highWaterIndependent","epochCoverageComplete"}) {
            if (!candidate.path(field).isBoolean() || !candidate.path(field).booleanValue()) invalid();
        }
    }

    /**
     * 要求修订号严格增长并匹配前一签名文档摘要，禁止重复当前清单标识。
     *
     * @param candidate 待验证或签署发布的候选恢复清单
     * @param previous 上一份可信恢复快照；首次激活时为 null
     * @throws IllegalArgumentException 修订号未推进、前文摘要不符或清单标识重放
     */
    private static void validateChain(JsonNode candidate, TrustedRecovery.Snapshot previous) {
        if (!candidate.path("revision").isIntegralNumber() || !candidate.path("revision").canConvertToLong()) invalid();
        long revision = candidate.path("revision").longValue();
        if (revision < 1 || previous != null && revision <= previous.current().revision()) invalid();
        String expected = previous == null ? "0".repeat(64) : previous.currentSha256();
        if (!SecuritySecrets.equal(expected, text(candidate, "previousManifestSha256"))) invalid();
        if (previous != null && text(previous.manifest(), "manifestId").equals(text(candidate, "manifestId"))) invalid();
    }

    /**
     * 校验 schema、业务闸门、规范 UUID 和恢复代际编码，禁止宽松类型转换。
     *
     * @param candidate 待验证或签署发布的候选恢复清单
     * @throws IllegalArgumentException 清单结构、schema、业务闸门、UUID 或恢复代际编码不合法
     */
    private static void validateIdentity(JsonNode candidate) {
        if (!candidate.isObject() || !candidate.path("schemaVersion").isIntegralNumber()
                || !candidate.path("schemaVersion").canConvertToInt() || candidate.path("schemaVersion").intValue() != 1
                || !candidate.path("businessOpen").isBoolean()) invalid();
        String manifestId = text(candidate, "manifestId");
        if (!UUID.fromString(manifestId).toString().equals(manifestId)) invalid();
        String generation = text(candidate, "recoveryGeneration");
        if (!generation.matches("[A-Za-z0-9_-]{43}") || !Base64.getUrlEncoder().withoutPadding()
                .encodeToString(Base64.getUrlDecoder().decode(generation)).equals(generation)) invalid();
    }

    /**
     * 仅接受已生效且尚未过期、长度不超过五分钟的签署窗口。
     *
     * @param candidate 待验证或签署发布的候选恢复清单
     * @param clock 统一提供当前时刻的可替换时钟
     * @throws IllegalArgumentException 签署窗口尚未生效、已经过期或长度不在五分钟范围内
     */
    private static void validateWindow(JsonNode candidate, Clock clock) {
        Instant createdAt = Instant.parse(text(candidate, "createdAt"));
        Instant expiresAt = Instant.parse(text(candidate, "expiresAt"));
        Duration window = Duration.between(createdAt, expiresAt);
        Instant now = clock.instant();
        if (window.isNegative() || window.isZero() || window.compareTo(Duration.ofMinutes(5)) > 0
                || now.isBefore(createdAt) || !now.isBefore(expiresAt)) invalid();
    }

    /**
     * 校验备份摘要、连接高水位与双人复核元数据，操作者和复核者必须不同。
     *
     * @param candidate 待验证或签署发布的候选恢复清单
     * @throws IllegalArgumentException 备份、连接高水位、签名元数据或双人复核信息不满足要求
     */
    private static void validateAttestations(JsonNode candidate) {
        for (String field : new String[]{"backupId", "databaseInstanceId", "epochCoverage", "operator", "reviewer", "signingKeyId"}) {
            if (text(candidate, field).length() > 128) invalid();
        }
        if (!text(candidate, "backupSha256").matches("[0-9a-f]{64}")
                || !candidate.path("epochHighWaterH").isIntegralNumber()
                || !candidate.path("epochHighWaterH").canConvertToLong() || candidate.path("epochHighWaterH").longValue() < 0
                || candidate.path("epochHighWaterH").longValue() >= 9007199254740991L
                || text(candidate, "operator").equals(text(candidate, "reviewer"))) invalid();
    }

    /**
     * 只读取存在且非空白的文本元数据，禁止缺失字段或非文本被默认转换。
     *
     * @param document 包含必需字段的恢复清单或单项证明 JSON 对象
     * @param field 需要读取并严格校验类型的 JSON 字段名
     * @return 存在且非空白的原始文本字段，不进行类型强制转换
     * @throws IllegalArgumentException 字段缺失、不是文本或只包含空白
     */
    static String text(JsonNode document, String field) {
        JsonNode node = document.get(field);
        if (node == null || !node.isTextual() || node.textValue().isBlank()) {
            throw new IllegalArgumentException("Recovery manifest is missing required metadata");
        }
        return node.textValue();
    }

    /**
     * 中止不可信、过期或范围不合法的恢复清单处理。
     *
     * @throws IllegalArgumentException 清单完整性、时效或证明范围校验未通过
     */
    private static void invalid() {
        throw new IllegalArgumentException("Recovery manifest integrity, freshness or scope is invalid");
    }
}
