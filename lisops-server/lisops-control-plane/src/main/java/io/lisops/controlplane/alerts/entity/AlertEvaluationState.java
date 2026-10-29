package io.lisops.controlplane.alerts.entity;

import io.lisops.controlplane.alerts.validation.ThresholdWindow;
import java.time.Instant;
import java.util.UUID;

/** 映射持有数据库行锁期间更新的告警评估窗口，不用于 HTTP 传输。 */
public final class AlertEvaluationState {
    public long ruleVersion,watermark,latestEligible;
    public ThresholdWindow trigger,recovery;
    public UUID activeAlertId,noDataAlertId;
    public Instant createdAt;
}
