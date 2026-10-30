package io.lisops.controlplane.evidence.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.EvidenceIndexRow;
import io.lisops.controlplane.evidence.dto.EvidenceReservation;
import io.lisops.controlplane.evidence.dto.EvidenceTypes.Type;
import io.lisops.foundation.persistence.id.EntityIdTypeHandler;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.type.ArrayTypeHandler;
import org.apache.ibatis.type.ObjectTypeHandler;

/** 以 MyBatis 参数绑定执行原业务 SQL，锁与条件写入参与调用方事务。 */
@Mapper
public interface EvidenceMapper {
    /**
     * 按稳定顺序冻结原始权限角色。
     *
     * @param userId 授权用户
     * @return 命中的记录；无匹配时为空列表
     */
    @Select("""
            SELECT role_id FROM iam_user_roles WHERE user_id=#{userId} ORDER BY role_id
            """)
    List<EntityId> roles(@Param("userId") EntityId userId);

    /**
     * 上传前建立可清理意图，跨存储失败也能回收。
     *
     * @param reservation 预留字段
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO diagnostic_evidence(id,host_id,agent_id,connection_epoch,correlation_id,evidence_type,source,
            collected_at,received_at,expires_at,owner_id,authorization_scope,policy_version,object_key,object_size,sha256,
            window_start,window_end,truncated,quality,status,next_cleanup_at)
            SELECT #{reservation.stored.metadata.evidenceId},h.id,#{reservation.stored.metadata.agentId},#{reservation.stored.metadata.connectionEpoch},#{reservation.stored.metadata.correlationId},#{reservation.stored.metadata.evidenceType},#{reservation.stored.metadata.source},
            #{reservation.stored.metadata.collectedAt},#{reservation.stored.metadata.receivedAt},#{reservation.stored.metadata.expiresAt},#{reservation.authorization.userId},#{reservation.scope}::jsonb,#{reservation.authorization.policyVersion},#{reservation.stored.objectKey},#{reservation.stored.metadata.objectSize},#{reservation.stored.metadata.sha256},
            #{reservation.stored.metadata.windowStart},#{reservation.stored.metadata.windowEnd},#{reservation.stored.metadata.truncated},string_to_array(#{reservation.quality},','),'RESERVED',#{reservation.nextCleanupAt}
            FROM hosts h JOIN iam_users u ON u.id=#{reservation.authorization.userId}
            WHERE h.id=#{reservation.stored.metadata.hostId} AND h.id=#{reservation.authorization.hostId}
                AND h.deleted_at IS NULL AND u.enabled AND u.deleted_at IS NULL
                AND u.recovery_generation=#{reservation.authorization.recoveryGeneration}
                AND (CAST(#{reservation.stored.metadata.agentId} AS bigint) IS NULL OR EXISTS (
                    SELECT 1 FROM agents a WHERE a.id=#{reservation.stored.metadata.agentId} AND a.host_id=h.id
                ))
            """)
    int reserve(@Param("reservation") EvidenceReservation reservation);

    /**
     * 只有未到期预留可以开放引用。
     *
     * @param id 证据标识
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE diagnostic_evidence SET status='READY',next_cleanup_at=expires_at WHERE id=#{id} AND status='RESERVED' AND expires_at>CURRENT_TIMESTAMP
            """)
    int ready(@Param("id") EntityId id);

    /**
     * 到期边界立即不可读。
     *
     * @param id 证据标识
     * @param now 读取时间
     * @return 命中的记录；无匹配时为空列表
     */
    @ConstructorArgs({
        @Arg(column="id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="host_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="agent_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="connection_epoch", javaType=long.class),
        @Arg(column="correlation_id", javaType=UUID.class, typeHandler=ObjectTypeHandler.class),
        @Arg(column="evidence_type", javaType=Type.class),
        @Arg(column="source", javaType=String.class),
        @Arg(column="sha256", javaType=String.class),
        @Arg(column="object_size", javaType=int.class),
        @Arg(column="collected_at", javaType=Instant.class),
        @Arg(column="received_at", javaType=Instant.class),
        @Arg(column="expires_at", javaType=Instant.class),
        @Arg(column="window_start", javaType=Instant.class),
        @Arg(column="window_end", javaType=Instant.class),
        @Arg(column="truncated", javaType=boolean.class),
        @Arg(column="quality", javaType=String[].class, typeHandler=ArrayTypeHandler.class),
        @Arg(column="object_key", javaType=String.class)
    })
    @Select("""
            SELECT * FROM diagnostic_evidence WHERE id=#{id} AND status='READY' AND expires_at>#{now}
            """)
    List<EvidenceIndexRow> find(@Param("id") EntityId id, @Param("now") Instant now);

    /**
     * 跳过其他实例清理锁并保留稳定优先级。
     *
     * @return 命中的记录；无匹配时为空列表
     */
    @ConstructorArgs({
        @Arg(column="id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="host_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="agent_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="connection_epoch", javaType=long.class),
        @Arg(column="correlation_id", javaType=UUID.class, typeHandler=ObjectTypeHandler.class),
        @Arg(column="evidence_type", javaType=Type.class),
        @Arg(column="source", javaType=String.class),
        @Arg(column="sha256", javaType=String.class),
        @Arg(column="object_size", javaType=int.class),
        @Arg(column="collected_at", javaType=Instant.class),
        @Arg(column="received_at", javaType=Instant.class),
        @Arg(column="expires_at", javaType=Instant.class),
        @Arg(column="window_start", javaType=Instant.class),
        @Arg(column="window_end", javaType=Instant.class),
        @Arg(column="truncated", javaType=boolean.class),
        @Arg(column="quality", javaType=String[].class, typeHandler=ArrayTypeHandler.class),
        @Arg(column="object_key", javaType=String.class)
    })
    @Select("""
            SELECT * FROM diagnostic_evidence WHERE status<>'DELETED' AND next_cleanup_at<=CURRENT_TIMESTAMP ORDER BY next_cleanup_at,id FOR UPDATE SKIP LOCKED LIMIT 1
            """)
    List<EvidenceIndexRow> cleanupCandidates();

    /**
     * 先持久化租约及尝试次数再删除对象。
     *
     * @param id 证据标识
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE diagnostic_evidence SET status='DELETING',cleanup_attempts=cleanup_attempts+1,next_cleanup_at=CURRENT_TIMESTAMP+interval '60 seconds' WHERE id=#{id}
            """)
    int leaseCleanup(@Param("id") EntityId id);

    /**
     * 对象删除成功后保留来源审计元数据。
     *
     * @param id 证据标识
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE diagnostic_evidence SET status='DELETED',deleted_at=CURRENT_TIMESTAMP,cleanup_reason=NULL WHERE id=#{id} AND status='DELETING'
            """)
    int deleted(@Param("id") EntityId id);

    /**
     * 失败保留原因及有界退避。
     *
     * @param id 证据标识
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE diagnostic_evidence SET cleanup_reason='OBJECT_DELETE_FAILED',next_cleanup_at=CURRENT_TIMESTAMP+(least(3600,cleanup_attempts*60)*interval '1 second') WHERE id=#{id} AND status='DELETING'
            """)
    int cleanupFailed(@Param("id") EntityId id);

    /**
     * 有界清理历史，保留活动十秒租约。
     *
     * @return 实际插入、更新或删除的行数
     */
    @Delete("""
            DELETE FROM evidence_request_history WHERE id IN (SELECT id FROM evidence_request_history WHERE requested_at<CURRENT_TIMESTAMP-interval '2 minutes' LIMIT 1000)
            """)
    int cleanupQuotaHistory();
}
