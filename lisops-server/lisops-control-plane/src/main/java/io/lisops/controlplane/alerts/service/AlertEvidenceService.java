package io.lisops.controlplane.alerts.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertTypes.Detail;

/** 定义告警触发规则与来源证据读取的调用合同，执行与事务由实现承担。 */
public interface AlertEvidenceService {

    /**
     * 为当前有权读取的告警生成固定series的有界VM查询建议。
     * @param id 告警生命周期
     * @return 时间线、触发规则与可用原始指标窗口
     * @throws io.lisops.foundation.http.ApiException 当前告警读取动作或主机授权无效，或指定告警不存在
     * @throws org.springframework.dao.DataAccessException 读取当前授权、历史规则或事件时间线失败
     * @throws IllegalStateException 告警触发时的持久化规则快照无法解码
     */
    Detail detail(EntityId id);
}
