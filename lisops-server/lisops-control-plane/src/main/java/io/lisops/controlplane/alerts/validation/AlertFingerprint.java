package io.lisops.controlplane.alerts.validation;

import io.lisops.controlplane.alerts.dto.AlertTypes;
import io.lisops.foundation.security.SecuritySecrets;
import java.util.TreeMap;

/** 用规范维度和规则版本生成稳定指纹，避免维度排序导致重复活动告警。 */
public final class AlertFingerprint {
    /** 禁止实例化无状态指纹工具。 */
    private AlertFingerprint() {}
    /**
     * 计算规则、主机、探针、版本、指标和类型的固定摘要。
     * @param rule 当前规则
     * @param kind 告警类型
     * @return 小写十六进制 SHA-256
     * @throws IllegalStateException 运行环境无法提供 SHA-256 摘要算法
     */
    public static String of(AlertTypes.Rule rule, AlertTypes.Kind kind) {
        var configuration=rule.configuration();
        return SecuritySecrets.sha256(String.join("\n",rule.id().toString(),configuration.hostId().toString(),
                configuration.agentId().toString(),Long.toString(configuration.version()),configuration.metric(),
                new TreeMap<>(configuration.dimensions()).toString(),kind.name()));
    }
}
