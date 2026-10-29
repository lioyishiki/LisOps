package io.lisops.controlplane.alerts.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertTypes.Filter;
import io.lisops.controlplane.alerts.dto.AlertTypes;

/** 定义可见告警查询、确认及通知读取的调用合同，执行与事务由实现承担。 */
public interface AlertQueryService {

    /**
     * 分页查询当前可见的告警。
     * @param filter 过滤参数
     * @return 授权范围内的当前页
     * @throws io.lisops.foundation.http.ApiException 当前会话、告警读取动作或过滤主机授权无效
     * @throws org.springframework.dao.DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    AlertTypes.Page<AlertTypes.Alert> page(Filter filter);

    /**
     * 逐次重读主机权限后返回告警详情。
     * @param id 告警周期
     * @return 当前告警
     * @throws io.lisops.foundation.http.ApiException 当前会话、动作或目标主机授权无效，或指定告警不存在
     * @throws org.springframework.dao.DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    AlertTypes.Alert find(EntityId id);

    /**
     * 幂等记录首次确认者和时间，成功审计与确认同事务。
     * @param id 告警周期
     * @return 当前告警；已恢复/已确认时不覆盖既有事实
     * @throws io.lisops.foundation.http.ApiException 当前会话、动作或目标主机授权无效，或指定告警不存在
     * @throws org.springframework.dao.DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    AlertTypes.Alert acknowledge(EntityId id);

    /**
     * 仅返回本用户且目前仍有主机权限的通知。
     * @param page 页码
     * @param size 页大小
     * @return 当前页通知
     * @throws io.lisops.foundation.http.ApiException 当前会话或告警读取动作授权无效
     * @throws org.springframework.dao.DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    AlertTypes.Page<AlertTypes.Notification> notifications(int page,int size);
}
