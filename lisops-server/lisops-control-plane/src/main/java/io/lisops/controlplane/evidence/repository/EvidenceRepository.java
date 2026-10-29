package io.lisops.controlplane.evidence.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.EvidenceIndexRow;
import io.lisops.controlplane.evidence.dto.EvidenceReservation;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.controlplane.evidence.dto.StoredEvidence;
import io.lisops.controlplane.evidence.mapper.EvidenceMapper;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.time.Clock;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 保存不可变证据索引和清理意图；RESERVED对象不允许对外引用。 */
@Repository
public class EvidenceRepository {
    private final SnowflakeIds ids;
    private final EvidenceMapper mapper;
    private final ObjectMapper json;
    private final Clock clock;
    /**
     * 注入索引数据库、编码和TTL时钟。
     * @param mapper 当前事务数据库
     * @param json JSON编码
     * @param clock 平台时钟
     * @param ids 官方协调的实体雪花发号器
     */
    public EvidenceRepository(EvidenceMapper mapper,ObjectMapper json,Clock clock,SnowflakeIds ids) { this.ids=ids; this.mapper=mapper; this.json=json; this.clock=clock; }
    /**
     * 为本仓储的新实体申请官方协调雪花身份，算法与节点租约由 CosId 负责。
     * @return 正 long 范围的雪花实体身份
     */
    public EntityId newIdentity() { return new EntityId(ids.generate()); }

    /**
     * 上传前先留可清理意图，MinIO成功而PG收尾失败仍可回收。
     * @param stored 元数据和唯一键
     * @param authorization 原始可信权限快照
     * @throws DataAccessException 证据索引、清理台账或配额历史的数据库操作失败
     * @throws IllegalStateException 可信授权范围无法编码为 JSON
     * @throws ApiException 主机、所属探针、当前用户或授权主机绑定已失效
     */
    @Transactional
    public void reserve(StoredEvidence stored,EvidenceTypes.Authorization authorization) {
        var metadata=stored.metadata();
        var roles=mapper.roles(authorization.userId());
        var scope=Map.of("userId",authorization.userId(),"hostId",authorization.hostId(),"action",authorization.action(),
                "recoveryGeneration",authorization.recoveryGeneration(),"permissionVersion",authorization.permissionVersion(),"roleIds",roles);
        int inserted=mapper.reserve(new EvidenceReservation(stored,authorization,encode(scope),
                String.join(",",new TreeSet<>(metadata.quality())),metadata.receivedAt().plusSeconds(60)));
        if (inserted!=1) throw new ApiException("EVIDENCE_AUTHORIZATION_EXPIRED","证据归属关系已失效",HttpStatus.CONFLICT);
    }
    /**
     * 只在对象写入并校验后开放引用。
     * @param id 当前保留意图
     * @throws DataAccessException 证据索引、清理台账或配额历史的数据库操作失败
     * @throws IllegalStateException 归档预留已经到期、被替换或已不处于预留状态
     */
    @Transactional
    public void ready(EntityId id) {
        if (mapper.ready(id)!=1)
            throw new IllegalStateException("Evidence reservation expired or replaced");
    }
    /**
     * 过期边界立即不可读，不等待后台对象删除。
     * @param id 证据标识
     * @return 未过期可引用对象
     * @throws DataAccessException 证据索引、清理台账或配额历史的数据库操作失败
     * @throws ApiException 证据不存在、尚未就绪或已达到读取期限
     */
    public StoredEvidence find(EntityId id) {
        var rows=mapper.find(id,clock.instant());
        if (rows.isEmpty()) throw new ApiException("EVIDENCE_NOT_FOUND_OR_EXPIRED","证据不存在或已过期",HttpStatus.NOT_FOUND);
        return stored(rows.getFirst());
    }
    /**
     * 抢占一个到期清理对象，失败意图可在租约后重新处理。
     * @return 当前清理项，没有到期记录时为空
     * @throws DataAccessException 证据索引、清理台账或配额历史的数据库操作失败
     */
    @Transactional
    public StoredEvidence claimCleanup() {
        var rows=mapper.cleanupCandidates();
        if (rows.isEmpty()) return null;
        var selected=stored(rows.getFirst());
        mapper.leaseCleanup(selected.metadata().evidenceId());
        return selected;
    }
    /**
     * 记录真实对象删除成功，保留来源审计元数据。
     * @param id 清理对象
     * @throws DataAccessException 证据索引、清理台账或配额历史的数据库操作失败
     */
    @Transactional
    public void deleted(EntityId id) { mapper.deleted(id); }
    /**
     * 删除失败保留原因及有界退避，不把失败解释为已清理。
     * @param id 清理对象
     * @throws DataAccessException 证据索引、清理台账或配额历史的数据库操作失败
     */
    @Transactional
    public void cleanupFailed(EntityId id) {
        mapper.cleanupFailed(id);
    }
    /**
     * 清理一分钟以外的请求历史，批次有界且不影响活动十秒租约。
     * @throws DataAccessException 证据索引、清理台账或配额历史的数据库操作失败
     */
    @Transactional
    public void cleanupQuotaHistory() {
        mapper.cleanupQuotaHistory();
    }
    /**
     * 将 MyBatis 索引投影转换为公开引用，保留可空窗口及质量集合。
     * @param row 持久化索引投影
     * @return 不包含正文的内部引用
     */
    private StoredEvidence stored(EvidenceIndexRow row) {
        var metadata=new EvidenceTypes.Metadata(row.id(),row.hostId(),row.agentId(),row.connectionEpoch(),row.correlationId(),
                row.evidenceType(),row.source(),row.sha256(),row.objectSize(),row.collectedAt(),row.receivedAt(),row.expiresAt(),
                row.windowStart(),row.windowEnd(),row.truncated(),Set.copyOf(Arrays.asList(row.quality())));
        return new StoredEvidence(metadata,row.objectKey());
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
}
