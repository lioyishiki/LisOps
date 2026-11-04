package io.lisops.controlplane.agents.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskTransportTypes;
import io.lisops.controlplane.agents.dto.TaskAgentRoute;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 探针业务内部的任务平台与精确连接身份查询。 */
@Mapper
public interface TaskAgentMapper {
    /**
     * 统计当前代际有效Linux。
     * @param host 主机
     * @param generation 可信代际
     * @return 命中数
     */
    @Select("SELECT count(*) FROM agents a JOIN hosts h ON h.id=a.host_id WHERE a.host_id=#{host} AND a.platform='LINUX' AND 'TASK_EXECUTION'=ANY(a.capabilities) AND a.revoked_at IS NULL AND h.deleted_at IS NULL AND a.recovery_generation=#{generation}")
    int linux(@Param("host") EntityId host,@Param("generation") String generation);
    /**
     * 只选择最近30秒有效心跳连接。
     * @param host 主机
     * @param generation 可信代际
     * @return 在线候选或空
     */
    @Select("SELECT id AS agent_id,host_id,connection_epoch,gateway_id,connection_id FROM agents WHERE host_id=#{host} AND platform='LINUX' AND 'TASK_EXECUTION'=ANY(capabilities) AND recovery_generation=#{generation} AND revoked_at IS NULL AND status='ONLINE' AND last_valid_heartbeat_at>CURRENT_TIMESTAMP-INTERVAL '30 seconds' ORDER BY id LIMIT 1")
    TaskAgentRoute route(@Param("host") EntityId host,@Param("generation") String generation);
    /**
     * 复用当前探针凭据与连接事实。
     * @param r 网关上下文
     * @return 精确命中数
     */
    @Select("SELECT count(*) FROM agents a JOIN hosts h ON h.id=a.host_id WHERE a.id=#{r.agentId} AND a.host_id=#{r.hostId} AND a.credential_version=#{r.credentialVersion} AND a.connection_credential_version=#{r.credentialVersion} AND a.connection_epoch=#{r.connectionEpoch} AND a.gateway_id=#{r.gatewayId} AND a.connection_id=#{r.connectionId} AND a.recovery_generation=#{r.recoveryGeneration} AND a.revoked_at IS NULL AND h.deleted_at IS NULL")
    int report(@Param("r") TaskTransportTypes.Report r);
}
