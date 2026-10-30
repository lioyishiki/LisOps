package io.lisops.controlplane.evidence.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.EvidenceAgentConnection;
import io.lisops.controlplane.evidence.dto.EvidenceRequestHistory;
import io.lisops.controlplane.evidence.dto.EvidenceTypes.Request;
import io.lisops.foundation.persistence.id.EntityIdTypeHandler;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.dao.EmptyResultDataAccessException;

/** 以 MyBatis 参数绑定执行原业务 SQL，锁与条件写入参与调用方事务。 */
@Mapper
public interface EvidenceAuthorizationMapper {
    /**
     * 冻结当前代际最新在线探针。
     *
     * @param hostId 授权主机
     * @param generation 恢复代际
     * @return 命中的记录；无匹配时为空列表
     */
    @ConstructorArgs({
        @Arg(column="id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="connection_epoch", javaType=long.class)
    })
    @Select("""
            SELECT id,connection_epoch FROM agents WHERE host_id=#{hostId} AND status='ONLINE' AND revoked_at IS NULL AND recovery_generation=#{generation} ORDER BY created_at DESC LIMIT 1
            """)
    List<EvidenceAgentConnection> onlineAgent(@Param("hostId") EntityId hostId, @Param("generation") String generation);

    /**
     * 重读当前权限版本。
     *
     * @param userId 当前用户
     * @return 查询字段或投影；无匹配时为空
     */
    @Select("""
            SELECT permission_version FROM iam_users WHERE id=#{userId}
            """)
    Long permissionVersionValue(@Param("userId") EntityId userId);

    /**
     * 维持原单行读取的缺失错误，避免将主体消失变成空值拆箱异常。
     * @param userId 当前用户
     * @return 当前权限版本
     * @throws EmptyResultDataAccessException 当前用户已不存在
     */
    default long permissionVersion(EntityId userId) {
        Long version=permissionVersionValue(userId);
        if (version==null) throw new EmptyResultDataAccessException(1);
        return version;
    }

    /**
     * 交付前重验连接未被替换。
     *
     * @param request 原始可信请求
     * @param generation 当前恢复代际
     * @return SQL 计算的计数
     */
    @Select("""
            SELECT count(*) FROM agents WHERE id=#{request.agentId} AND host_id=#{request.hostId} AND connection_epoch=#{request.connectionEpoch} AND status='ONLINE' AND revoked_at IS NULL AND recovery_generation=#{generation}
            """)
    long currentConnection(@Param("request") Request request, @Param("generation") String generation);

    /**
     * 迟到释放不得清除下一请求租约。
     *
     * @param correlation 本请求关联
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE evidence_quota_locks SET inflight_id=NULL,inflight_until=NULL WHERE inflight_id=#{correlation}
            """)
    int release(@Param("correlation") UUID correlation);

    /**
     * 在锁定前确保配额行存在。
     *
     * @param key 稳定配额键
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO evidence_quota_locks(quota_key) VALUES (#{key}) ON CONFLICT DO NOTHING
            """)
    int ensureQuota(@Param("key") String key);

    /**
     * 按调用方稳定顺序持有用户和主机锁。
     *
     * @param key 稳定配额键
     * @return 查询字段或投影；无匹配时为空
     */
    @Select("""
            SELECT inflight_until FROM evidence_quota_locks WHERE quota_key=#{key} FOR UPDATE
            """)
    Instant lockQuota(@Param("key") String key);

    /**
     * 读取滚动六十秒内的配额用量。
     *
     * @param id 配额主体
     * @param after 滚动窗口边界
     * @return SQL 计算的计数
     */
    @Select("""
            SELECT count(*) FROM evidence_request_history WHERE user_id=#{id} AND requested_at>#{after}
            """)
    long userRequests(@Param("id") EntityId id, @Param("after") Instant after);

    /**
     * 读取滚动六十秒内的配额用量。
     *
     * @param id 配额主体
     * @param after 滚动窗口边界
     * @return SQL 计算的计数
     */
    @Select("""
            SELECT count(*) FROM evidence_request_history WHERE host_id=#{id} AND requested_at>#{after}
            """)
    long hostRequests(@Param("id") EntityId id, @Param("after") Instant after);

    /**
     * 双维配额均通过后记录本次使用。
     *
     * @param history 实体主键、随机关联与请求归属
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO evidence_request_history(id,correlation_id,user_id,host_id,requested_at)
            VALUES (#{history.id},#{history.correlationId},#{history.userId},#{history.hostId},#{history.requestedAt})
            """)
    int recordRequest(@Param("history") EvidenceRequestHistory history);

    /**
     * 同一事务占用两项配额租约。
     *
     * @param correlation 关联标识
     * @param until 十秒租约终点
     * @param key 配额键
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE evidence_quota_locks SET inflight_id=#{correlation},inflight_until=#{until} WHERE quota_key=#{key}
            """)
    int leaseQuota(@Param("correlation") UUID correlation, @Param("until") Instant until, @Param("key") String key);
}
