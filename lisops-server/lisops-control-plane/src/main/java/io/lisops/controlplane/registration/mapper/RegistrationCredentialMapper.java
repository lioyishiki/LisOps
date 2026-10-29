package io.lisops.controlplane.registration.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.registration.dto.CredentialMetadata;
import io.lisops.controlplane.registration.repository.RegistrationCredentialRepository.Consumption;
import io.lisops.controlplane.registration.repository.RegistrationCredentialRepository.NewCredential;
import io.lisops.foundation.persistence.id.EntityIdTypeHandler;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 以 MyBatis 参数绑定执行原业务 SQL，锁与条件写入参与调用方事务。 */
@Mapper
public interface RegistrationCredentialMapper {
    /**
     * 保存摘要和十分钟有效期，秘密不进入数据库。
     *
     * @param credential 摘要及签发身份
     * @param issuedAt 服务端签发时间
     * @param expiresAt 服务端到期时间
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO registration_credentials(id,host_id,secret_digest,recovery_generation,status,issued_by,issued_at,expires_at)
            SELECT #{credential.id},h.id,#{credential.digest},#{credential.generation},'ISSUED',u.id,#{issuedAt},#{expiresAt}
            FROM hosts h JOIN iam_users u ON u.id=#{credential.issuedBy}
            WHERE h.id=#{credential.hostId} AND h.deleted_at IS NULL AND u.enabled AND u.deleted_at IS NULL
                AND u.recovery_generation=#{credential.generation}
            """)
    int insert(@Param("credential") NewCredential credential, @Param("issuedAt") Instant issuedAt, @Param("expiresAt") Instant expiresAt);

    /**
     * 共享锁避免签发与删除交错。
     *
     * @param hostId 目标主机
     * @return 命中的记录；无匹配时为空列表
     */
    @Select("""
            SELECT id FROM hosts WHERE id=#{hostId} AND deleted_at IS NULL FOR SHARE
            """)
    List<EntityId> activeHost(@Param("hostId") EntityId hostId);

    /**
     * 注册消费前持有主机排他锁。
     *
     * @param hostId 目标主机
     * @return 命中的记录；无匹配时为空列表
     */
    @Select("""
            SELECT id FROM hosts WHERE id=#{hostId} AND deleted_at IS NULL FOR UPDATE
            """)
    List<EntityId> registrationHost(@Param("hostId") EntityId hostId);

    /**
     * 仅返回公开生命周期字段。
     *
     * @param id 凭证标识
     * @param hostId 所属主机
     * @return 命中的记录；无匹配时为空列表
     */
    @ConstructorArgs({
        @Arg(column="id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="host_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="status", javaType=String.class),
        @Arg(column="issued_by", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="issued_at", javaType=Instant.class),
        @Arg(column="expires_at", javaType=Instant.class),
        @Arg(column="consumed_at", javaType=Instant.class),
        @Arg(column="revoked_at", javaType=Instant.class)
    })
    @Select("""
            SELECT id,host_id,status,issued_by,issued_at,expires_at,consumed_at,revoked_at FROM registration_credentials WHERE id=#{id} AND host_id=#{hostId}
            """)
    List<CredentialMetadata> metadata(@Param("id") EntityId id, @Param("hostId") EntityId hostId);

    /**
     * 读取分页总数。
     *
     * @param hostId 所属主机
     * @return SQL 计算的计数
     */
    @Select("""
            SELECT count(*) FROM registration_credentials WHERE host_id=#{hostId}
            """)
    long count(@Param("hostId") EntityId hostId);

    /**
     * 保留签发时间及稳定标识排序。
     *
     * @param hostId 所属主机
     * @param size 页大小
     * @param offset 页偏移
     * @return 命中的记录；无匹配时为空列表
     */
    @ConstructorArgs({
        @Arg(column="id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="host_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="status", javaType=String.class),
        @Arg(column="issued_by", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="issued_at", javaType=Instant.class),
        @Arg(column="expires_at", javaType=Instant.class),
        @Arg(column="consumed_at", javaType=Instant.class),
        @Arg(column="revoked_at", javaType=Instant.class)
    })
    @Select("""
            SELECT id,host_id,status,issued_by,issued_at,expires_at,consumed_at,revoked_at FROM registration_credentials WHERE host_id=#{hostId} ORDER BY issued_at DESC,id LIMIT #{size} OFFSET #{offset}
            """)
    List<CredentialMetadata> page(@Param("hostId") EntityId hostId, @Param("size") int size, @Param("offset") int offset);

    /**
     * 只撤销当前仍有效且未消费的凭证。
     *
     * @param id 凭证标识
     * @param hostId 所属主机
     * @param revokedAt 撤销时间
     * @param expiresAfter 到期比较时间
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE registration_credentials SET status='REVOKED',revoked_at=#{revokedAt} WHERE id=#{id} AND host_id=#{hostId} AND status='ISSUED' AND expires_at>#{expiresAfter}
            """)
    int revoke(@Param("id") EntityId id, @Param("hostId") EntityId hostId, @Param("revokedAt") Instant revokedAt, @Param("expiresAfter") Instant expiresAfter);

    /**
     * 按服务端时钟归并到期状态。
     *
     * @param hostId 所属主机
     * @param now 到期比较时间
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE registration_credentials SET status='EXPIRED' WHERE host_id=#{hostId} AND status='ISSUED' AND expires_at<=#{now}
            """)
    int expire(@Param("hostId") EntityId hostId, @Param("now") Instant now);

    /**
     * 单条条件更新重验当前签发者动作及主机授权。
     *
     * @param consumption 原子消费条件
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE registration_credentials c SET status='CONSUMED',consumed_at=clock_timestamp()
            WHERE c.id=#{consumption.id} AND c.host_id=#{consumption.hostId} AND c.recovery_generation=#{consumption.generation} AND c.secret_digest=#{consumption.digest} AND c.status='ISSUED'
                AND c.expires_at>clock_timestamp() AND c.issued_at<=clock_timestamp()
                AND EXISTS (SELECT 1 FROM iam_users u WHERE u.id=c.issued_by AND u.enabled=true
                    AND u.deleted_at IS NULL AND u.recovery_generation=c.recovery_generation)
                AND EXISTS (SELECT 1 FROM iam_user_roles ur JOIN iam_role_actions a ON a.role_id=ur.role_id
                    WHERE ur.user_id=c.issued_by AND a.action='credential:issue')
                AND EXISTS (SELECT 1 FROM host_grants g WHERE g.host_id=c.host_id
                    AND g.recovery_generation=c.recovery_generation AND (g.user_id=c.issued_by OR g.role_id IN
                        (SELECT role_id FROM iam_user_roles WHERE user_id=c.issued_by)))
            """)
    int consume(@Param("consumption") Consumption consumption);

    /**
     * 内部摘要仅供恒定时间比较，不输出到日志。
     *
     * @param id 凭证标识
     * @param hostId 所属主机
     * @return 命中的记录；无匹配时为空列表
     */
    @Select("""
            SELECT secret_digest FROM registration_credentials WHERE id=#{id} AND host_id=#{hostId}
            """)
    List<String> digest(@Param("id") EntityId id, @Param("hostId") EntityId hostId);

    /**
     * 以唯一约束维持一次凭证仅一个绑定。
     *
     * @param bindingId 新绑定标识
     * @param credentialId 凭证标识
     * @param hostId 所属主机
     * @param generation 恢复代际
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO registration_bindings(id,credential_id,host_id,recovery_generation,bound_at)
            SELECT #{bindingId},c.id,h.id,#{generation},clock_timestamp()
            FROM registration_credentials c JOIN hosts h ON h.id=c.host_id
            WHERE c.id=#{credentialId} AND c.host_id=#{hostId} AND c.recovery_generation=#{generation}
                AND c.status='CONSUMED' AND h.deleted_at IS NULL
            """)
    int bind(@Param("bindingId") EntityId bindingId, @Param("credentialId") EntityId credentialId, @Param("hostId") EntityId hostId, @Param("generation") String generation);
}
