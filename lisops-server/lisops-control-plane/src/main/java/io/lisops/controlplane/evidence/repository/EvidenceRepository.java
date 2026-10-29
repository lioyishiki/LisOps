package io.lisops.controlplane.evidence.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.foundation.http.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 保存不可变证据索引和清理意图；RESERVED对象不允许对外引用。 */
@Repository
public class EvidenceRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    /**
     * 注入索引数据库、编码和TTL时钟。
     * @param jdbc 当前事务数据库
     * @param json JSON编码
     * @param clock 平台时钟
     */
    public EvidenceRepository(JdbcTemplate jdbc,ObjectMapper json,Clock clock) { this.jdbc=jdbc; this.json=json; this.clock=clock; }
    /**
     * 内部对象定位不暴露给API。
     * @param metadata 公开引用元数据
     * @param objectKey 服务器对象键
     */
    public record Stored(EvidenceTypes.Metadata metadata,String objectKey) {}
    /**
     * 上传前先留可清理意图，MinIO成功而PG收尾失败仍可回收。
     * @param stored 元数据和唯一键
     * @param authorization 原始可信权限快照
     * @throws org.springframework.dao.DataAccessException 证据索引、清理台账或配额历史的数据库操作失败
     * @throws IllegalStateException 可信授权范围无法编码为 JSON
     */
    @Transactional
    public void reserve(Stored stored,EvidenceTypes.Authorization authorization) {
        var metadata=stored.metadata();
        var roles=jdbc.queryForList("SELECT role_id FROM iam_user_roles WHERE user_id=? ORDER BY role_id",UUID.class,authorization.userId());
        var scope=Map.of("userId",authorization.userId(),"hostId",authorization.hostId(),"action",authorization.action(),
                "recoveryGeneration",authorization.recoveryGeneration(),"permissionVersion",authorization.permissionVersion(),"roleIds",roles);
        jdbc.update("""
                INSERT INTO diagnostic_evidence(id,host_id,agent_id,connection_epoch,correlation_id,evidence_type,source,
                collected_at,received_at,expires_at,owner_id,authorization_scope,policy_version,object_key,object_size,sha256,
                window_start,window_end,truncated,quality,status,next_cleanup_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?,?,?,?,?,?,?,string_to_array(?,','),'RESERVED',?)
                """,metadata.evidenceId(),metadata.hostId(),metadata.agentId(),metadata.connectionEpoch(),metadata.correlationId(),metadata.evidenceType().name(),metadata.source(),
                Timestamp.from(metadata.collectedAt()),Timestamp.from(metadata.receivedAt()),Timestamp.from(metadata.expiresAt()),authorization.userId(),
                encode(scope),authorization.policyVersion(),stored.objectKey(),metadata.objectSize(),metadata.sha256(),timestamp(metadata.windowStart()),
                timestamp(metadata.windowEnd()),metadata.truncated(),String.join(",",new java.util.TreeSet<>(metadata.quality())),Timestamp.from(metadata.receivedAt().plusSeconds(60)));
    }
    /**
     * 只在对象写入并校验后开放引用。
     * @param id 当前保留意图
     * @throws org.springframework.dao.DataAccessException 证据索引、清理台账或配额历史的数据库操作失败
     * @throws IllegalStateException 归档预留已经到期、被替换或已不处于预留状态
     */
    @Transactional
    public void ready(UUID id) {
        if (jdbc.update("UPDATE diagnostic_evidence SET status='READY',next_cleanup_at=expires_at WHERE id=? AND status='RESERVED' AND expires_at>CURRENT_TIMESTAMP",id)!=1)
            throw new IllegalStateException("Evidence reservation expired or replaced");
    }
    /**
     * 过期边界立即不可读，不等待后台对象删除。
     * @param id 证据标识
     * @return 未过期可引用对象
     * @throws org.springframework.dao.DataAccessException 证据索引、清理台账或配额历史的数据库操作失败
     * @throws io.lisops.foundation.http.ApiException 证据不存在、尚未就绪或已达到读取期限
     */
    public Stored find(UUID id) {
        var rows=jdbc.query("SELECT * FROM diagnostic_evidence WHERE id=? AND status='READY' AND expires_at>?",this::stored,id,Timestamp.from(clock.instant()));
        if (rows.isEmpty()) throw new ApiException("EVIDENCE_NOT_FOUND_OR_EXPIRED","证据不存在或已过期",HttpStatus.NOT_FOUND);
        return rows.getFirst();
    }
    /**
     * 抢占一个到期清理对象，失败意图可在租约后重新处理。
     * @return 当前清理项，没有到期记录时为空
     * @throws org.springframework.dao.DataAccessException 证据索引、清理台账或配额历史的数据库操作失败
     */
    @Transactional
    public Stored claimCleanup() {
        var rows=jdbc.query("SELECT * FROM diagnostic_evidence WHERE status<>'DELETED' AND next_cleanup_at<=CURRENT_TIMESTAMP ORDER BY next_cleanup_at,id FOR UPDATE SKIP LOCKED LIMIT 1",this::stored);
        if (rows.isEmpty()) return null;
        var selected=rows.getFirst();
        jdbc.update("UPDATE diagnostic_evidence SET status='DELETING',cleanup_attempts=cleanup_attempts+1,next_cleanup_at=CURRENT_TIMESTAMP+interval '60 seconds' WHERE id=?",selected.metadata().evidenceId());
        return selected;
    }
    /**
     * 记录真实对象删除成功，保留来源审计元数据。
     * @param id 清理对象
     * @throws org.springframework.dao.DataAccessException 证据索引、清理台账或配额历史的数据库操作失败
     */
    @Transactional
    public void deleted(UUID id) { jdbc.update("UPDATE diagnostic_evidence SET status='DELETED',deleted_at=CURRENT_TIMESTAMP,cleanup_reason=NULL WHERE id=? AND status='DELETING'",id); }
    /**
     * 删除失败保留原因及有界退避，不把失败解释为已清理。
     * @param id 清理对象
     * @throws org.springframework.dao.DataAccessException 证据索引、清理台账或配额历史的数据库操作失败
     */
    @Transactional
    public void cleanupFailed(UUID id) {
        jdbc.update("UPDATE diagnostic_evidence SET cleanup_reason='OBJECT_DELETE_FAILED',next_cleanup_at=CURRENT_TIMESTAMP+(least(3600,cleanup_attempts*60)*interval '1 second') WHERE id=? AND status='DELETING'",id);
    }
    /**
     * 清理一分钟以外的请求历史，批次有界且不影响活动十秒租约。
     * @throws org.springframework.dao.DataAccessException 证据索引、清理台账或配额历史的数据库操作失败
     */
    @Transactional
    public void cleanupQuotaHistory() {
        jdbc.update("DELETE FROM evidence_request_history WHERE id IN (SELECT id FROM evidence_request_history WHERE requested_at<CURRENT_TIMESTAMP-interval '2 minutes' LIMIT 1000)");
    }
    /**
     * 映射来源元数据而不读取证据正文。
     * @param row 当前行
     * @param index 行号
     * @return 内部索引
     * @throws SQLException 数据库字段不可读取
     */
    private Stored stored(ResultSet row,int index) throws SQLException {
        String[] quality=(String[])row.getArray("quality").getArray();
        var metadata=new EvidenceTypes.Metadata(row.getObject("id",UUID.class),row.getObject("host_id",UUID.class),row.getObject("agent_id",UUID.class),
                row.getLong("connection_epoch"),row.getObject("correlation_id",UUID.class),EvidenceTypes.Type.valueOf(row.getString("evidence_type")),
                row.getString("source"),row.getString("sha256"),row.getInt("object_size"),row.getTimestamp("collected_at").toInstant(),
                row.getTimestamp("received_at").toInstant(),row.getTimestamp("expires_at").toInstant(),instant(row,"window_start"),instant(row,"window_end"),
                row.getBoolean("truncated"),Set.copyOf(Arrays.asList(quality)));
        return new Stored(metadata,row.getString("object_key"));
    }
    /**
     * 编码权限快照，仅保存主体/角色/主机/策略和版本。
     * @param scope 权限范围
     * @return JSON对象
     * @throws IllegalStateException 可信授权范围无法编码为 JSON
     */
    private String encode(Map<String,Object> scope) {
        try { return json.writeValueAsString(scope); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Evidence authorization cannot encode",failure); }
    }
    /**
     * 保留空窗口语义。
     * @param instant 可空窗口时刻
     * @return 可空SQL时刻
     */
    private static Timestamp timestamp(Instant instant) { return instant==null?null:Timestamp.from(instant); }
    /**
     * 读取可空窗口时刻。
     * @param row 当前行
     * @param column 窗口字段
     * @return 可空时刻
     * @throws SQLException 读取失败
     */
    private static Instant instant(ResultSet row,String column) throws SQLException { var timestamp=row.getTimestamp(column); return timestamp==null?null:timestamp.toInstant(); }
}
