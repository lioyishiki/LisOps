package io.lisops.controlplane.audit.service;

/** 定义事务审计记录的调用合同，具体执行与事务由实现承担。 */
public interface AuditWriter {

    /**
     * 要求现有业务事务，确保成功审计不会脱离业务变更单独提交。
     *
     * @param actorId 审计事件的操作主体标识
     * @param action 需要校验或记录的固定动作权限标识
     * @param target 审计目标的固定资源标识，不包含任意业务文本
     * @param outcome 固定审计结果，限定为 SUCCESS、DENIED 或 FAILURE
     */
    void event(String actorId, String action, String target, String outcome);

    /**
     * 使用独立事务记录拒绝或失败事件，避免调用方回滚抹除证据。
     *
     * @param actorId 审计事件的操作主体标识
     * @param action 需要校验或记录的固定动作权限标识
     * @param target 审计目标的固定资源标识，不包含任意业务文本
     * @param outcome 固定审计结果，限定为 SUCCESS、DENIED 或 FAILURE
     */
    void denied(String actorId, String action, String target, String outcome);
}
