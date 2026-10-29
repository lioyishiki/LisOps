package io.lisops.controlplane.alerts.service.impl;

import io.lisops.controlplane.alerts.dto.AlertTypes;
import io.lisops.controlplane.alerts.dto.AlertTypes.Filter;
import io.lisops.controlplane.alerts.repository.AlertRuleRepository;
import io.lisops.controlplane.alerts.service.AlertQueryService;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.identity.service.SecurityAccess;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 授权查询告警与站内通知；人工确认不改变恢复判断。 */
@Service("alertQueryService")
public class AlertQueryServiceImpl implements AlertQueryService {
    private final JdbcTemplate jdbc;
    private final SecurityAccess access;
    private final AuditWriter audit;
    private final Clock clock;
    /**
     * 注入数据库、逐请求授权、事务审计与时钟。
     * @param jdbc 事务数据库
     * @param access 实时身份与资源权限
     * @param audit 成功审计
     * @param clock 平台时钟
     */
    public AlertQueryServiceImpl(JdbcTemplate jdbc,SecurityAccess access,AuditWriter audit,Clock clock) {
        this.jdbc=jdbc; this.access=access; this.audit=audit; this.clock=clock;
    }
    /**
     * 分页查询当前可见的告警。
     * @param filter 过滤参数
     * @return 授权范围内的当前页
     * @throws io.lisops.foundation.http.ApiException 当前会话、告警读取动作或过滤主机授权无效
     * @throws org.springframework.dao.DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    @Transactional(readOnly=true)
    public AlertTypes.Page<AlertTypes.Alert> page(Filter filter) {
        access.requireAction("alert:read"); Set<UUID> visible=visible(filter.hostId());
        if (visible.isEmpty()) return new AlertTypes.Page<>(List.of(),0,filter.page(),filter.size());
        String where=" FROM alerts WHERE host_id IN (:hosts)"+(filter.status()==null?"":" AND status=:status");
        var parameters=new HashMap<String,Object>(); parameters.put("hosts",visible); parameters.put("status",filter.status()==null?null:filter.status().name());
        parameters.put("size",filter.size()); parameters.put("offset",(filter.page()-1L)*filter.size());
        var named=new NamedParameterJdbcTemplate(jdbc);
        var entries=named.query("SELECT *"+where+" ORDER BY started_at DESC,id LIMIT :size OFFSET :offset",parameters,this::alert);
        long total=named.queryForObject("SELECT count(*)"+where,parameters,Long.class);
        return new AlertTypes.Page<>(entries,total,filter.page(),filter.size());
    }
    /**
     * 逐次重读主机权限后返回告警详情。
     * @param id 告警周期
     * @return 当前告警
     * @throws io.lisops.foundation.http.ApiException 当前会话、动作或目标主机授权无效，或指定告警不存在
     * @throws org.springframework.dao.DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    @Transactional(readOnly=true)
    public AlertTypes.Alert find(UUID id) {
        access.requireAction("alert:read"); var alert=findInternal(id); access.requireHost(alert.hostId()); return alert;
    }
    /**
     * 幂等记录首次确认者和时间，成功审计与确认同事务。
     * @param id 告警周期
     * @return 当前告警；已恢复/已确认时不覆盖既有事实
     * @throws io.lisops.foundation.http.ApiException 当前会话、动作或目标主机授权无效，或指定告警不存在
     * @throws org.springframework.dao.DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    @Transactional
    public AlertTypes.Alert acknowledge(UUID id) {
        access.requireAction("alert:acknowledge"); var alert=findInternal(id); access.requireHost(alert.hostId());
        UUID actor=access.current().userId();
        int updated=jdbc.update("UPDATE alerts SET status='ACKNOWLEDGED',acknowledged_at=?,acknowledged_by=? WHERE id=? AND status='FIRING'",
                Timestamp.from(clock.instant()),actor,id);
        if (updated==1) audit.event(actor.toString(),"alert:acknowledge",id.toString(),"SUCCESS");
        return findInternal(id);
    }
    /**
     * 仅返回本用户且目前仍有主机权限的通知。
     * @param page 页码
     * @param size 页大小
     * @return 当前页通知
     * @throws io.lisops.foundation.http.ApiException 当前会话或告警读取动作授权无效
     * @throws org.springframework.dao.DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    @Transactional(readOnly=true)
    public AlertTypes.Page<AlertTypes.Notification> notifications(int page,int size) {
        access.requireAction("alert:read"); var user=access.current(); Set<UUID> visible=access.visibleHostIds();
        if (visible.isEmpty()) return new AlertTypes.Page<>(List.of(),0,page,size);
        var parameters=Map.of("hosts",visible,"user",user.userId(),"size",size,"offset",(page-1L)*size);
        var named=new NamedParameterJdbcTemplate(jdbc); String where=" FROM alert_notifications WHERE user_id=:user AND host_id IN (:hosts)";
        var notifications=named.query("SELECT *"+where+" ORDER BY occurred_at DESC,id LIMIT :size OFFSET :offset",parameters,
                (row,index)->new AlertTypes.Notification(row.getObject("id",UUID.class),row.getObject("event_id",UUID.class),
                        row.getObject("host_id",UUID.class),row.getObject("alert_id",UUID.class),row.getString("event_type"),row.getTimestamp("occurred_at").toInstant()));
        return new AlertTypes.Page<>(notifications,named.queryForObject("SELECT count(*)"+where,parameters,Long.class),page,size);
    }
    /**
     * 将可选过滤主机约束为当前资源范围。
     * @param hostId 可选主机
     * @return 允许查询的主机集合
     * @throws io.lisops.foundation.http.ApiException 当前会话或指定过滤主机授权无效
     * @throws org.springframework.dao.DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    private Set<UUID> visible(UUID hostId) {
        if (hostId==null) return access.visibleHostIds();
        access.requireHost(hostId); return Set.of(hostId);
    }
    /**
     * 从数据库读取告警事实，权限由调用用例校验。
     * @param id 告警标识
     * @return 当前告警
     * @throws io.lisops.foundation.http.ApiException 指定告警周期不存在
     * @throws org.springframework.dao.DataAccessException 实时授权、告警、通知或确认审计的数据库操作失败
     */
    private AlertTypes.Alert findInternal(UUID id) {
        var matches=jdbc.query("SELECT * FROM alerts WHERE id=?",this::alert,id);
        if (matches.isEmpty()) throw AlertRuleRepository.missing();
        return matches.getFirst();
    }
    /**
     * 映射不含指标原始值的公开事实。
     * @param row 当前行
     * @param index 行号
     * @return 告警事实
     * @throws SQLException 列读取失败
     */
    private AlertTypes.Alert alert(ResultSet row,int index) throws SQLException {
        return new AlertTypes.Alert(row.getObject("id",UUID.class),row.getObject("rule_id",UUID.class),row.getLong("rule_version"),
                row.getObject("host_id",UUID.class),row.getObject("agent_id",UUID.class),AlertTypes.Kind.valueOf(row.getString("kind")),
                AlertTypes.Status.valueOf(row.getString("status")),AlertTypes.Severity.valueOf(row.getString("severity")),
                row.getTimestamp("started_at").toInstant(),instant(row,"resolved_at"),instant(row,"acknowledged_at"),
                row.getObject("acknowledged_by",UUID.class),row.getString("reason"));
    }
    /**
     * 保留未发生时间的空值语义。
     * @param row 当前行
     * @param column 可空时间字段
     * @return 时间，尚未发生时为空
     * @throws SQLException 列读取失败
     */
    private static Instant instant(ResultSet row,String column) throws SQLException {
        var timestamp=row.getTimestamp(column); return timestamp==null?null:timestamp.toInstant();
    }

}
