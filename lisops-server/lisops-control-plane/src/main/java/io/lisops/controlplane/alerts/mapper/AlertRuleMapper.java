package io.lisops.controlplane.alerts.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertRuleRow;
import io.lisops.controlplane.alerts.dto.AlertTypes.Operator;
import io.lisops.controlplane.alerts.dto.AlertTypes.RuleRequest;
import io.lisops.controlplane.alerts.dto.AlertTypes.Severity;
import io.lisops.foundation.persistence.id.EntityIdTypeHandler;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 以 MyBatis 参数绑定执行原业务 SQL，锁与条件写入参与调用方事务。 */
@Mapper
public interface AlertRuleMapper {
    /**
     * 只读取非空授权集合中的有效规则。
     *
     * @param hosts 已验证授权主机集合
     * @return 命中的记录；无匹配时为空列表
     */
    @ConstructorArgs({
        @Arg(column="id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="host_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="agent_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="name", javaType=String.class),
        @Arg(column="metric", javaType=String.class),
        @Arg(column="dimensions", javaType=String.class),
        @Arg(column="trigger_operator", javaType=Operator.class),
        @Arg(column="trigger_threshold", javaType=double.class),
        @Arg(column="recovery_operator", javaType=Operator.class),
        @Arg(column="recovery_threshold", javaType=double.class),
        @Arg(column="severity", javaType=Severity.class),
        @Arg(column="enabled", javaType=boolean.class),
        @Arg(column="version", javaType=long.class),
        @Arg(column="created_at", javaType=Instant.class),
        @Arg(column="updated_at", javaType=Instant.class)
    })
    @Select("""
            <script>SELECT * FROM alert_rules WHERE deleted_at IS NULL AND host_id IN
            <foreach collection="hosts" item="host" open="(" separator="," close=")">#{host}</foreach>
            ORDER BY created_at,id LIMIT 1000</script>
            """)
    List<AlertRuleRow> visible(@Param("hosts") Set<EntityId> hosts);

    /**
     * 读取有效规则的真实字段。
     *
     * @param id 规则标识
     * @return 命中的记录；无匹配时为空列表
     */
    @ConstructorArgs({
        @Arg(column="id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="host_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="agent_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="name", javaType=String.class),
        @Arg(column="metric", javaType=String.class),
        @Arg(column="dimensions", javaType=String.class),
        @Arg(column="trigger_operator", javaType=Operator.class),
        @Arg(column="trigger_threshold", javaType=double.class),
        @Arg(column="recovery_operator", javaType=Operator.class),
        @Arg(column="recovery_threshold", javaType=double.class),
        @Arg(column="severity", javaType=Severity.class),
        @Arg(column="enabled", javaType=boolean.class),
        @Arg(column="version", javaType=long.class),
        @Arg(column="created_at", javaType=Instant.class),
        @Arg(column="updated_at", javaType=Instant.class)
    })
    @Select("""
            SELECT * FROM alert_rules WHERE id=#{id} AND deleted_at IS NULL
            """)
    List<AlertRuleRow> find(@Param("id") EntityId id);

    /**
     * 规则与空窗口及历史版本参与同一外层事务。
     *
     * @param id 新规则标识
     * @param request 验证后的规则配置
     * @param dimensions 规范编码维度
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO alert_rules(id,host_id,agent_id,name,metric,dimensions,trigger_operator,trigger_threshold,
            recovery_operator,recovery_threshold,severity,enabled) VALUES (#{id},#{request.hostId},#{request.agentId},#{request.name},#{request.metric},#{dimensions}::jsonb,#{request.triggerOperator},#{request.triggerThreshold},#{request.recoveryOperator},#{request.recoveryThreshold},#{request.severity},#{request.enabled})
            """)
    int insert(@Param("id") EntityId id, @Param("request") RuleRequest request, @Param("dimensions") String dimensions);

    /**
     * 为新规则建立可恢复的空窗口。
     *
     * @param id 新规则标识
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO alert_evaluation_state(rule_id,rule_version) VALUES (#{id},0)
            """)
    int initializeState(@Param("id") EntityId id);

    /**
     * 修改仅允许目标版本，不搬迁规则所属series。
     *
     * @param id 规则标识
     * @param request 验证后的配置及预期版本
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE alert_rules SET name=#{request.name},trigger_operator=#{request.triggerOperator},trigger_threshold=#{request.triggerThreshold},recovery_operator=#{request.recoveryOperator},
            recovery_threshold=#{request.recoveryThreshold},severity=#{request.severity},enabled=#{request.enabled},version=version+1,updated_at=CURRENT_TIMESTAMP
            WHERE id=#{id} AND version=#{request.version} AND deleted_at IS NULL
            """)
    int update(@Param("id") EntityId id, @Param("request") RuleRequest request);

    /**
     * 逻辑删除保留告警历史。
     *
     * @param id 规则标识
     * @param version 预期版本
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE alert_rules SET deleted_at=CURRENT_TIMESTAMP,enabled=false,version=version+1 WHERE id=#{id} AND version=#{version} AND deleted_at IS NULL
            """)
    int delete(@Param("id") EntityId id, @Param("version") long version);

    /**
     * 后台有界读取有效主机中的启用规则。
     *
     * @return 命中的记录；无匹配时为空列表
     */
    @ConstructorArgs({
        @Arg(column="id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="host_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="agent_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="name", javaType=String.class),
        @Arg(column="metric", javaType=String.class),
        @Arg(column="dimensions", javaType=String.class),
        @Arg(column="trigger_operator", javaType=Operator.class),
        @Arg(column="trigger_threshold", javaType=double.class),
        @Arg(column="recovery_operator", javaType=Operator.class),
        @Arg(column="recovery_threshold", javaType=double.class),
        @Arg(column="severity", javaType=Severity.class),
        @Arg(column="enabled", javaType=boolean.class),
        @Arg(column="version", javaType=long.class),
        @Arg(column="created_at", javaType=Instant.class),
        @Arg(column="updated_at", javaType=Instant.class)
    })
    @Select("""
            SELECT r.* FROM alert_rules r JOIN hosts h ON h.id=r.host_id WHERE r.enabled AND r.deleted_at IS NULL AND h.deleted_at IS NULL ORDER BY r.id LIMIT 1000
            """)
    List<AlertRuleRow> enabled();

    /**
     * 读取不可变历史配置，避免后来阈值改写历史解释。
     *
     * @param id 规则标识
     * @param version 触发版本
     * @return 查询字段或投影；无匹配时为空
     */
    @Select("""
            SELECT configuration::text FROM alert_rule_revisions WHERE rule_id=#{id} AND version=#{version}
            """)
    String revision(@Param("id") EntityId id, @Param("version") long version);

    /**
     * 保存与规则修改同事务的完整快照。
     *
     * @param id 规则标识
     * @param version 配置版本
     * @param configuration 完整规则JSON
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO alert_rule_revisions(rule_id,version,configuration) VALUES (#{id},#{version},#{configuration}::jsonb)
            """)
    int snapshot(@Param("id") EntityId id, @Param("version") long version, @Param("configuration") String configuration);
}
