package io.lisops.controlplane.alerts.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertNotificationQuery;
import io.lisops.controlplane.alerts.dto.AlertTypes.Filter;
import io.lisops.controlplane.alerts.dto.AlertTypes;
import io.lisops.controlplane.alerts.mapper.AlertQueryMapper;
import io.lisops.controlplane.alerts.repository.AlertRuleRepository;
import io.lisops.controlplane.alerts.service.AlertQueryService;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.foundation.http.ApiException;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 授权查询告警与站内通知；人工确认不改变恢复判断。 */
@Service("alertQueryService")
public class AlertQueryServiceImpl implements AlertQueryService {
    private final AlertQueryMapper mapper;
    private final SecurityAccess access;
    private final AuditWriter audit;
    private final Clock clock;
    /**
     * 注入数据库、逐请求授权、事务审计与时钟。
     * @param mapper 事务数据库
     * @param access 实时身份与资源权限
     * @param audit 成功审计
     * @param clock 平台时钟
     */
    public AlertQueryServiceImpl(AlertQueryMapper mapper,SecurityAccess access,AuditWriter audit,Clock clock) {
        this.mapper=mapper; this.access=access; this.audit=audit; this.clock=clock;
    }
    /**
     * 分页查询当前可见的告警。
     * @param filter 过滤参数
     * @return 授权范围内的当前页
     * @throws ApiException 当前会话、告警读取动作或过滤主机授权无效
     * @throws DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    @Transactional(readOnly=true)
    public AlertTypes.Page<AlertTypes.Alert> page(Filter filter) {
        access.requireAction("alert:read"); Set<EntityId> visible=visible(filter.hostId());
        if (visible.isEmpty()) return new AlertTypes.Page<>(List.of(),0,filter.page(),filter.size());
        var entries=mapper.page(filter,visible,(filter.page()-1L)*filter.size());
        long total=mapper.count(filter,visible);
        return new AlertTypes.Page<>(entries,total,filter.page(),filter.size());
    }
    /**
     * 逐次重读主机权限后返回告警详情。
     * @param id 告警周期
     * @return 当前告警
     * @throws ApiException 当前会话、动作或目标主机授权无效，或指定告警不存在
     * @throws DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    @Transactional(readOnly=true)
    public AlertTypes.Alert find(EntityId id) {
        access.requireAction("alert:read"); var alert=findInternal(id); access.requireHost(alert.hostId()); return alert;
    }
    /**
     * 幂等记录首次确认者和时间，成功审计与确认同事务。
     * @param id 告警周期
     * @return 当前告警；已恢复/已确认时不覆盖既有事实
     * @throws ApiException 当前会话、动作或目标主机授权无效，或指定告警不存在
     * @throws DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    @Transactional
    public AlertTypes.Alert acknowledge(EntityId id) {
        access.requireAction("alert:acknowledge"); var alert=findInternal(id); access.requireHost(alert.hostId());
        EntityId actor=access.current().userId();
        int updated=mapper.acknowledge(id,actor,clock.instant());
        if (updated==1) audit.event(actor.toString(),"alert:acknowledge",id.toString(),"SUCCESS");
        return findInternal(id);
    }
    /**
     * 仅返回本用户且目前仍有主机权限的通知。
     * @param page 页码
     * @param size 页大小
     * @return 当前页通知
     * @throws ApiException 当前会话或告警读取动作授权无效
     * @throws DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    @Transactional(readOnly=true)
    public AlertTypes.Page<AlertTypes.Notification> notifications(int page,int size) {
        access.requireAction("alert:read"); var user=access.current(); Set<EntityId> visible=access.visibleHostIds();
        if (visible.isEmpty()) return new AlertTypes.Page<>(List.of(),0,page,size);
        var query=new AlertNotificationQuery(user.userId(),visible,size,(page-1L)*size);
        var notifications=mapper.notifications(query);
        return new AlertTypes.Page<>(notifications,mapper.notificationCount(query),page,size);
    }
    /**
     * 将可选过滤主机约束为当前资源范围。
     * @param hostId 可选主机
     * @return 允许查询的主机集合
     * @throws ApiException 当前会话或指定过滤主机授权无效
     * @throws DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    private Set<EntityId> visible(EntityId hostId) {
        if (hostId==null) return access.visibleHostIds();
        access.requireHost(hostId); return Set.of(hostId);
    }
    /**
     * 从数据库读取告警事实，权限由调用用例校验。
     * @param id 告警标识
     * @return 当前告警
     * @throws ApiException 指定告警周期不存在
     * @throws DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    private AlertTypes.Alert findInternal(EntityId id) {
        var matches=mapper.find(id);
        if (matches.isEmpty()) throw AlertRuleRepository.missing();
        return matches.getFirst();
    }
}
