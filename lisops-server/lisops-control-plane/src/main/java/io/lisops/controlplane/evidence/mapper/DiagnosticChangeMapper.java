package io.lisops.controlplane.evidence.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.DiagnosticChangeRow;
import io.lisops.foundation.persistence.id.EntityIdTypeHandler;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 以 MyBatis 参数绑定执行原业务 SQL，锁与条件写入参与调用方事务。 */
@Mapper
public interface DiagnosticChangeMapper {
    /**
     * 以半开时间窗读取至多201条真实变更。
     *
     * @param hostId 授权主机
     * @param from 包含起点
     * @param to 排除终点
     * @return 命中的记录；无匹配时为空列表
     */
    @ConstructorArgs({
        @Arg(column="id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="actor_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="action", javaType=String.class),
        @Arg(column="outcome", javaType=String.class),
        @Arg(column="correlation_id", javaType=String.class),
        @Arg(column="safe_fields", javaType=String.class),
        @Arg(column="occurred_at", javaType=Instant.class),
        @Arg(column="received_at", javaType=Instant.class)
    })
    @Select("""
            SELECT id,actor_id,action,outcome,correlation_id,safe_fields,occurred_at,received_at FROM host_operation_changes WHERE host_id=#{hostId} AND occurred_at>=#{from} AND occurred_at<#{to} ORDER BY occurred_at,id LIMIT 201
            """)
    List<DiagnosticChangeRow> changes(@Param("hostId") EntityId hostId, @Param("from") Instant from, @Param("to") Instant to);
}
