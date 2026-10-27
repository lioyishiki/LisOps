package io.lisops.controlplane.evidence;

import io.lisops.controlplane.identity.SecurityAccess;
import io.lisops.foundation.http.ApiException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 从可信会话签发十秒证据许可，以PG行锁落实跨实例用户/主机双维配额。 */
@Component
public class EvidenceRequestAuthorizer {
    private final JdbcTemplate jdbc;
    private final SecurityAccess access;
    private final Clock clock;
    /**
     * 注入实时授权、数据库配额与时钟。
     * @param jdbc 事务数据库
     * @param access 当前请求权威
     * @param clock 平台时钟
     */
    public EvidenceRequestAuthorizer(JdbcTemplate jdbc,SecurityAccess access,Clock clock) { this.jdbc=jdbc; this.access=access; this.clock=clock; }
    /**
     * 授权后预留每用户/每主机各一个在途和滚动六十秒六次预算。
     * @param hostId 授权主机
     * @param collection 外部批准参数
     * @return 仅由Java生成的内部请求
     * @throws io.lisops.foundation.http.ApiException 当前授权或采集参数无效、探针离线，或用户及主机配额已满
     * @throws org.springframework.dao.DataAccessException 当前授权、权限版本、连接状态或双维配额的数据库操作失败
     */
    @Transactional
    public EvidenceTypes.Request authorize(UUID hostId,EvidenceTypes.Collect collection) {
        access.requireAction("evidence:read"); access.requireHost(hostId); validate(collection);
        var principal=access.current(); Instant now=clock.instant(); UUID correlation=UUID.randomUUID();
        quota(principal.userId(),hostId,correlation,now);
        var candidates=jdbc.queryForList("SELECT id,connection_epoch FROM agents WHERE host_id=? AND status='ONLINE' AND revoked_at IS NULL AND recovery_generation=? ORDER BY created_at DESC LIMIT 1",hostId,principal.recoveryGeneration());
        if (candidates.isEmpty()) throw unavailable("AGENT_OFFLINE");
        var agent=candidates.getFirst();
        Long permissionVersion=jdbc.queryForObject("SELECT permission_version FROM iam_users WHERE id=?",Long.class,principal.userId());
        var authorization=new EvidenceTypes.Authorization(principal.userId(),hostId,"evidence:read",principal.recoveryGeneration(),permissionVersion,"evidence-v1");
        return new EvidenceTypes.Request(hostId,(UUID)agent.get("id"),((Number)agent.get("connection_epoch")).longValue(),
                correlation,collection.evidenceType(),now.plusSeconds(10),authorization,parameters(collection));
    }
    /**
     * 响应交付前重读会话、动作、资源、用户权限版本和当前连接。
     * @param request 原始可信请求
     * @throws io.lisops.foundation.http.ApiException 会话、动作、主机授权已失效，或用户权限版本、恢复代际、连接代际、期限不再匹配
     * @throws org.springframework.dao.DataAccessException 当前授权、权限版本、连接状态或双维配额的数据库操作失败
     */
    public void reauthorize(EvidenceTypes.Request request) {
        access.requireAction("evidence:read"); access.requireHost(request.hostId());
        var principal=access.current();
        Long version=jdbc.queryForObject("SELECT permission_version FROM iam_users WHERE id=?",Long.class,principal.userId());
        Long current=jdbc.queryForObject("SELECT count(*) FROM agents WHERE id=? AND host_id=? AND connection_epoch=? AND status='ONLINE' AND revoked_at IS NULL AND recovery_generation=?",
                Long.class,request.agentId(),request.hostId(),request.connectionEpoch(),principal.recoveryGeneration());
        if (!principal.userId().equals(request.authorization().userId()) || version!=request.authorization().permissionVersion()
                || !principal.recoveryGeneration().equals(request.authorization().recoveryGeneration()) || current!=1
                || !clock.instant().isBefore(request.deadline())) throw unavailable("EVIDENCE_AUTHORIZATION_EXPIRED");
    }
    /**
     * 以同一平台时钟核验跨进程响应，调用方不能自报当前时刻。
     * @param request 原始可信请求
     * @param response Gateway关联来源
     * @throws io.lisops.foundation.http.ApiException 响应身份、关联、期限、来源、状态、质量或批准内容不符合原请求
     */
    public void validateResponse(EvidenceTypes.Request request,EvidenceTypes.Response response) { EvidenceResponsePolicy.validate(request,response,clock.instant()); }
    /**
     * 完成/失败后仅释放本请求占用，迟到释放不会清理下一请求。
     * @param request 原始请求
     * @throws org.springframework.dao.DataAccessException 当前授权、权限版本、连接状态或双维配额的数据库操作失败
     */
    @Transactional
    public void release(EvidenceTypes.Request request) {
        jdbc.update("UPDATE evidence_quota_locks SET inflight_id=NULL,inflight_until=NULL WHERE inflight_id=?",request.correlationId());
    }
    /**
     * 验证类型专属参数；不允许日志路径、shell和无界时间窗。
     * @param collection 外部采集参数
     * @throws io.lisops.foundation.http.ApiException 类型专属参数、日志源、时间窗、条数或采样间隔超出批准范围
     */
    private void validate(EvidenceTypes.Collect collection) {
        if (collection.evidenceType()==EvidenceTypes.Type.PROCESS_SNAPSHOT) {
            if (collection.sourceId()!=null || collection.start()!=null || collection.end()!=null || collection.limit()!=null && collection.limit()>100) throw invalid();
        } else if (collection.evidenceType()==EvidenceTypes.Type.LOG_WINDOW) {
            if (collection.sourceId()==null || !collection.sourceId().matches("[a-z][a-z0-9_]{0,63}") || collection.start()==null
                    || collection.end()==null || !collection.start().isBefore(collection.end())
                    || Duration.between(collection.start(),collection.end()).compareTo(Duration.ofMinutes(15))>0
                    || collection.sampleWindowMs()!=null || collection.end().isAfter(clock.instant())) throw invalid();
        } else throw invalid();
        if (collection.limit()!=null && (collection.limit()<1 || collection.limit()>200)
                || collection.sampleWindowMs()!=null && (collection.sampleWindowMs()<250 || collection.sampleWindowMs()>1000)) throw invalid();
    }
    /**
     * 在稳定锁顺序下同时检查两个配额，避免并发穿透或死锁。
     * @param userId 当前用户
     * @param hostId 当前主机
     * @param correlation 当前请求
     * @param now 当前平台时间
     * @throws io.lisops.foundation.http.ApiException 用户或主机已有在途请求，或滚动六十秒内已达到六次预算
     * @throws org.springframework.dao.DataAccessException 当前授权、权限版本、连接状态或双维配额的数据库操作失败
     */
    private void quota(UUID userId,UUID hostId,UUID correlation,Instant now) {
        List<String> keys=new ArrayList<>(List.of("user:"+userId,"host:"+hostId)); keys.sort(String::compareTo);
        for (String key:keys) {
            jdbc.update("INSERT INTO evidence_quota_locks(quota_key) VALUES (?) ON CONFLICT DO NOTHING",key);
            var lock=jdbc.queryForMap("SELECT inflight_until FROM evidence_quota_locks WHERE quota_key=? FOR UPDATE",key);
            var until=(Timestamp)lock.get("inflight_until");
            if (until!=null && until.toInstant().isAfter(now)) throw limited();
        }
        long userCount=jdbc.queryForObject("SELECT count(*) FROM evidence_request_history WHERE user_id=? AND requested_at>?",Long.class,userId,Timestamp.from(now.minusSeconds(60)));
        long hostCount=jdbc.queryForObject("SELECT count(*) FROM evidence_request_history WHERE host_id=? AND requested_at>?",Long.class,hostId,Timestamp.from(now.minusSeconds(60)));
        if (userCount>=6 || hostCount>=6) throw limited();
        jdbc.update("INSERT INTO evidence_request_history(id,user_id,host_id,requested_at) VALUES (?,?,?,?)",correlation,userId,hostId,Timestamp.from(now));
        for (String key:keys) jdbc.update("UPDATE evidence_quota_locks SET inflight_id=?,inflight_until=? WHERE quota_key=?",correlation,Timestamp.from(now.plusSeconds(10)),key);
    }
    /**
     * 仅构造当前类型批准字段，默认值在可信Java边界冻结。
     * @param collection 已验证参数
     * @return 不包含路径/命令的参数映射
     */
    private Map<String,Object> parameters(EvidenceTypes.Collect collection) {
        var parameters=new LinkedHashMap<String,Object>();
        parameters.put("limit",collection.limit()==null?(collection.evidenceType()==EvidenceTypes.Type.PROCESS_SNAPSHOT?100:200):collection.limit());
        if (collection.evidenceType()==EvidenceTypes.Type.PROCESS_SNAPSHOT) parameters.put("sampleWindowMs",collection.sampleWindowMs()==null?500:collection.sampleWindowMs());
        else { parameters.put("sourceId",collection.sourceId()); parameters.put("start",collection.start()); parameters.put("end",collection.end()); }
        return Map.copyOf(parameters);
    }
    /**
     * 构造批准采集参数的边界错误。
     * @return 参数边界错误
     */
    private static ApiException invalid() { return new ApiException("EVIDENCE_REQUEST_INVALID","证据类型或批准参数不合法",HttpStatus.BAD_REQUEST); }
    /**
     * 构造用户或主机双维采集配额错误。
     * @return 双维配额错误
     */
    private static ApiException limited() { return new ApiException("EVIDENCE_QUOTA_EXCEEDED","证据采集在途或每分钟配额已满",HttpStatus.TOO_MANY_REQUESTS); }
    /**
     * 构造明确来源不可用异常。
     * @param reason 固定原因
     * @return 不可用异常
     */
    static ApiException unavailable(String reason) { return new ApiException(reason,"证据来源当前不可用",HttpStatus.SERVICE_UNAVAILABLE); }
}
