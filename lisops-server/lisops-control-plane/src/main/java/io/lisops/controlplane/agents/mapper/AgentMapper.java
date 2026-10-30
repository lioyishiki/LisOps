package io.lisops.controlplane.agents.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.dto.AgentRegistrationInsert;
import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.controlplane.agents.entity.AgentEntity;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 映射探针身份条件写入、资源可见查询和连接栅栏，保留原数据库裁决。 */
@Mapper
public interface AgentMapper {
    /**
     * 仅在所属主机有效且平台一致时插入注册身份。
     * @param agent 不含引导令牌的已规范化注册字段
     * @return 实际新增身份数
     */
    int insertRegistered(@Param("agent") AgentRegistrationInsert agent);
    /**
     * 将注册成功的主机标记为已注册。
     * @param hostId 所属主机
     * @return 实际变更行数
     */
    int markHostRegistered(@Param("hostId") EntityId hostId);
    /**
     * 锁定有效主机下的探针身份，串行化连接和凭据变更。
     * @param agentId 探针标识
     * @return 身份实体，未找到时为 null
     */
    AgentEntity lockActive(@Param("agentId") EntityId agentId);
    /**
     * 查询有效主机下的探针。
     * @param agentId 探针标识
     * @return 身份实体，未找到时为 null
     */
    AgentEntity findActive(@Param("agentId") EntityId agentId);
    /**
     * 统计明确授权主机范围内的探针。
     * @param filter 状态和分页过滤
     * @param hosts 明确授权主机
     * @return 过滤总数
     */
    long countVisible(@Param("filter") AgentTypes.Filter filter, @Param("hosts") Set<EntityId> hosts);
    /**
     * 按白名单排序和标识次排序读取探针页。
     * @param filter 已验证过滤
     * @param hosts 明确授权主机
     * @param sorting 已通过排序白名单的固定片段
     * @param offset 分页偏移
     * @return 当前页身份实体
     */
    List<AgentEntity> pageVisible(@Param("filter") AgentTypes.Filter filter, @Param("hosts") Set<EntityId> hosts,
            @Param("sorting") String sorting, @Param("offset") long offset);
    /**
     * 更新显示名称，时间取数据库时钟。
     * @param agentId 探针标识
     * @param name 已规范化名称
     * @return 实际变更行数
     */
    int rename(@Param("agentId") EntityId agentId, @Param("name") String name);
    /**
     * 轮换未撤销凭据并推进版本，使旧连接离线。
     * @param agentId 探针标识
     * @param digest 新凭据摘要
     * @return 实际变更行数
     */
    int rotate(@Param("agentId") EntityId agentId, @Param("digest") String digest);
    /**
     * 不可逆撤销尚未撤销的身份。
     * @param agentId 探针标识
     * @param now 服务端撤销时间
     * @return 实际变更行数
     */
    int revoke(@Param("agentId") EntityId agentId, @Param("now") Instant now);
    /**
     * 读取持久化在线快照供条件归并。
     * @return 当前在线身份实体
     */
    List<AgentEntity> online();
    /**
     * 查询当前连接代际供幂等重放核对。
     * @param agentId 探针标识
     * @return 当前连接代际
     */
    Long connectionEpoch(@Param("agentId") EntityId agentId);
    /**
     * 读取连接替换前状态。
     * @param agentId 探针标识
     * @return 当前生命周期状态
     */
    String status(@Param("agentId") EntityId agentId);
    /**
     * 保存新连接栅栏并先置为离线，等待有效心跳。
     * @param request 已认证分配请求
     * @param epoch 已持久化的新连接代际
     * @return 实际变更行数
     */
    int replaceConnection(@Param("request") AgentTypes.Allocation request, @Param("epoch") long epoch);
    /**
     * 仅更新当前连接的服务端心跳与有效能力。
     * @param request 已核验的心跳请求
     * @param now 服务端接收时间
     * @param declaredCapabilities 探针声明能力文本
     * @param capabilities 已过滤有效能力文本
     * @return 实际变更行数
     */
    int confirmHeartbeat(@Param("request") AgentTypes.HeartbeatRequest request, @Param("now") Instant now,
            @Param("declaredCapabilities") String declaredCapabilities, @Param("capabilities") String capabilities);
    /**
     * 在状态、代际和旧心跳时间仍匹配时转为离线。
     * @param snapshot 先前读取的在线快照
     * @param reason 固定离线原因
     * @param now 服务端归并时间
     * @return 实际变更行数
     */
    int markOffline(@Param("snapshot") AgentTypes.Agent snapshot, @Param("reason") String reason, @Param("now") Instant now);
}
