package io.lisops.controlplane.alerts.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertTypes.RetryResult;

/** 定义告警投递失败的授权重试的调用合同，执行与事务由实现承担。 */
public interface AlertDeliveryService {

    /**
     * 保留原eventId和payload，为已耗尽项开启新一轮有限尝试；活跃租约不被抢占。
     * @param alertId 当前告警周期
     * @return 本次恢复的发布和消费事件数，重复恢复为零
     * @throws io.lisops.foundation.http.ApiException 当前告警写动作或主机授权无效，或指定告警不存在
     * @throws org.springframework.dao.DataAccessException 人工恢复投递或处置审计的数据库操作失败
     */
    RetryResult retry(EntityId alertId);
}
