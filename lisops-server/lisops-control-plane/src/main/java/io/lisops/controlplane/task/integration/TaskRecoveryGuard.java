package io.lisops.controlplane.task.integration;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.TrustedRecovery;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 复用外部签名恢复权威，拒绝给旧数据库意图批量换代或绕过业务闸门。 */
@Component
public class TaskRecoveryGuard {
    private final TrustedRecovery recovery;
    /**
     * 注入既有可信恢复权威。
     * @param recovery 签名清单与独立账本核验器
     */
    public TaskRecoveryGuard(TrustedRecovery recovery) { this.recovery = recovery; }
    /**
     * 每次重读外部可信清单和闸门。
     * @return 已验证当前恢复代际
     */
    public String currentGeneration() { return recovery.current().generation(); }
    /**
     * 拒绝旧意图，不改写其代际。
     * @param generation 持久意图原始代际
     */
    public void requireCurrent(String generation) {
        if (!currentGeneration().equals(generation))
            throw new ApiException("TASK_RECOVERY_ISOLATED", "任务属于旧恢复代际，已隔离", HttpStatus.CONFLICT);
    }
}
