package io.lisops.controlplane.evidence.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.controlplane.evidence.dto.DiagnosticSource;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.controlplane.hosts.service.HostService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 只读取真实资产和实际业务/拒绝变更事实，不接受外部伪造来源记录。 */
@Component
public class DiagnosticPlatformSource {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final HostService hosts;
    private final Clock clock;

    /**
     * 注入平台事实源和有界窗口时钟。
     * @param jdbc 真实变更数据库
     * @param json 允许字段JSON
     * @param hosts 逐请求授权资产查询
     * @param clock 七天窗口权威
     */
    public DiagnosticPlatformSource(JdbcTemplate jdbc,ObjectMapper json,HostService hosts,Clock clock) {
        this.jdbc=jdbc; this.json=json; this.hosts=hosts; this.clock=clock;
    }

    /**
     * 主机摘要仅保留公开资产字段，不包括地址和自由描述。
     * @param hostId 授权主机
     * @param query 不含其他来源参数的请求
     * @return 实际资产来源
     * @throws io.lisops.foundation.http.ApiException 请求混入其他来源参数，或主机不存在、当前授权无效
     * @throws org.springframework.dao.DataAccessException 读取真实资产、实时授权或变更事实失败
     * @throws IllegalArgumentException 实际来源结果无法转换为 JSON 快照
     */
    DiagnosticSource host(UUID hostId,EvidenceTypes.Query query) {
        if (query.metrics()!=null || query.collection()!=null || query.from()!=null || query.to()!=null) throw DiagnosticQueryServiceImpl.invalid();
        var host=hosts.find(hostId);
        var content=json.valueToTree(Map.of("hostId",host.id(),"name",host.name(),"platform",host.platform(),
                "registrationStatus",host.registrationStatus(),"version",host.version(),"updatedAt",host.updatedAt()));
        return new DiagnosticSource(hostId,null,EvidenceTypes.Type.HOST_SUMMARY,"platform-host",content,null,null);
    }

    /**
     * 冻结至多七天和200条实际变更，时间窗使用半开区间。
     * @param hostId 授权主机
     * @param query 变更窗口
     * @return 真实变更来源
     * @throws io.lisops.foundation.http.ApiException 请求混入其他来源参数，或变更窗口超出批准范围
     * @throws org.springframework.dao.DataAccessException 读取真实资产、实时授权或变更事实失败
     * @throws IllegalArgumentException 实际来源结果无法转换为 JSON 快照
     * @throws IllegalStateException 持久化的变更允许字段不是有效 JSON
     */
    DiagnosticSource changes(UUID hostId,EvidenceTypes.Query query) {
        Instant to=query.to()==null?clock.instant():query.to(),from=query.from()==null?to.minusSeconds(3600):query.from();
        if (query.metrics()!=null || query.collection()!=null || !from.isBefore(to) || Duration.between(from,to).compareTo(Duration.ofDays(7))>0
                || from.isBefore(clock.instant().minusSeconds(604800)) || to.isAfter(clock.instant())) throw DiagnosticQueryServiceImpl.invalid();
        var changes=jdbc.query("SELECT id,actor_id,action,outcome,correlation_id,safe_fields,occurred_at,received_at FROM host_operation_changes WHERE host_id=? AND occurred_at>=? AND occurred_at<? ORDER BY occurred_at,id LIMIT 201",
                (row,index)->Map.of("changeId",row.getObject("id",UUID.class),"actorId",row.getObject("actor_id",UUID.class),"action",row.getString("action"),
                        "outcome",row.getString("outcome"),"correlationId",row.getString("correlation_id"),"safeFields",parse(row.getString("safe_fields")),"occurredAt",row.getTimestamp("occurred_at").toInstant(),"receivedAt",row.getTimestamp("received_at").toInstant()),
                hostId,Timestamp.from(from),Timestamp.from(to));
        var content=json.valueToTree(Map.of("changes",changes.stream().limit(200).toList(),"truncated",changes.size()>200));
        return new DiagnosticSource(hostId,null,EvidenceTypes.Type.RECENT_CHANGES,"platform-changes",content,from,to);
    }

    /**
     * 损坏的允许字段不能伪造为空变更。
     * @param encoded PG中的允许字段JSON
     * @return 原始允许字段
     * @throws IllegalStateException 持久化的变更允许字段不是有效 JSON
     */
    private JsonNode parse(String encoded) {
        try { return json.readTree(encoded); }
        catch (JsonProcessingException corrupt) { throw new IllegalStateException("Stored change fields invalid",corrupt); }
    }
}
