package io.lisops.controlplane.agents.repository;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.dto.AgentRegistrationInsert;
import io.lisops.controlplane.agents.dto.AgentTypes.Filter;
import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.controlplane.agents.entity.AgentEntity;
import io.lisops.controlplane.agents.mapper.AgentMapper;
import io.lisops.controlplane.agents.validation.AgentQueryPolicy;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;

/** 持久化探针公开资料、凭据摘要和连接身份，隔离敏感数据投影。 */
@Repository
public class AgentRepository {
    private final SnowflakeIds ids;
    private final AgentMapper mapper;

    /**
     * 注入探针身份映射，用于条件持久化与公开投影。
     *
     * @param mapper 探针身份持久化映射
     * @param ids 官方协调的实体雪花发号器
     */
    public AgentRepository(AgentMapper mapper,SnowflakeIds ids) { this.ids=ids; this.mapper = mapper; }

    /**
     * 为本仓储的新实体申请官方协调雪花身份，算法与节点租约由 CosId 负责。
     * @return 正 long 范围的雪花实体身份
     */
    public EntityId newIdentity() { return new EntityId(ids.generate()); }

    /**
     * 承载仅供内部认证与连接校验使用的探针敏感身份快照。
     *
     * @param agent 当前探针的不含凭据的公开资料与状态
     * @param digest 持久化的凭据 SHA-256 摘要，不是凭据明文
     * @param generation 目标身份或证明绑定的恢复代际
     * @param credentialVersion 当前探针凭据版本，用于隔离轮换前连接
     * @param gatewayId 当前连接所属的网关实例标识
     * @param connectionId 由网关分配的具体连接标识
     * @param connectionCredentialVersion 当前连接建立时绑定的凭据版本
     */
    public record Secret(AgentTypes.Agent agent, String digest, String generation, long credentialVersion,
                         String gatewayId, String connectionId, long connectionCredentialVersion) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "AgentSecret[credentials=REDACTED]"; }
    }
    /**
     * 聚合新探针持久化所需的注册绑定、摘要及有效能力。
     *
     * @param id 目标探针的唯一标识
     * @param bindingId 消费引导凭证时创建的注册绑定标识
     * @param registration 包含主机、平台、引导凭证与声明能力的注册请求
     * @param digest 持久化的凭据 SHA-256 摘要，不是凭据明文
     * @param generation 目标身份或证明绑定的恢复代际
     * @param capabilities 平台当前策略允许启用的有效探针能力集合
     */
    public record NewAgent(EntityId id, EntityId bindingId, AgentTypes.Registration registration, String digest, String generation,
                           List<String> capabilities) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "NewAgent[id="+id+",credentials=REDACTED]"; }
    }

    /**
     * 仅在主机存在且平台相符时建立探针，并将主机登记为已注册。
     *
     * @param agent 包含注册绑定、摘要与有效能力的新探针资料
     * @throws ApiException 目标主机不存在、已删除或平台与注册请求不一致
     */
    public void insert(NewAgent agent) {
        var registration=agent.registration();
        int inserted=mapper.insertRegistered(new AgentRegistrationInsert(agent.id(),registration.hostId(),agent.bindingId(),
                registration.name().strip(),registration.platform(),String.join(",",agent.capabilities()),
                String.join(",",registration.capabilities()),agent.digest(),agent.generation()));
        if (inserted!=1) throw new ApiException("AGENT_PLATFORM_MISMATCH","探针平台与主机资产不一致",HttpStatus.BAD_REQUEST);
        mapper.markHostRegistered(agent.registration().hostId());
    }

    /**
     * 锁定探针身份行，将同探针的分配、心跳和凭据变更串行化。
     *
     * @param id 目标探针的唯一标识
     * @return 包含摘要、凭据版本和连接栅栏的内部探针身份快照
     * @throws ApiException 探针不存在，或其关联主机已经删除
     */
    public Secret secret(EntityId id) {
        var agent=mapper.lockActive(id);
        if (agent==null) throw missing();
        return secret(agent);
    }

    /**
     * 返回仍属于有效主机的探针公开投影，不将凭据摘要映射到响应。
     *
     * @param id 目标探针的唯一标识
     * @return 不含凭据秘密的当前探针资料及平台在线状态
     * @throws ApiException 目标探针不存在
     */
    public AgentTypes.Agent find(EntityId id) {
        var agent=mapper.findActive(id);
        if (agent==null) throw missing();
        return agent(agent);
    }

    /**
     * 仅查询明确授权的主机集合，使用白名单排序和稳定标识符分页。
     *
     * @param filter 已校验页码、数量、状态和排序的探针过滤条件
     * @param hosts 本次查询明确授权的主机标识集合；空集不匹配任何探针
     * @return 当前用户可见探针的当前页、过滤总数与分页边界
     */
    public AgentTypes.Page page(Filter filter, Set<EntityId> hosts) {
        if (hosts.isEmpty()) return new AgentTypes.Page(List.of(),0,filter.page(),filter.size());
        long total=mapper.countVisible(filter,hosts);
        String sorting=AgentQueryPolicy.sortColumn(filter.sort())+" "+filter.direction();
        var agents=mapper.pageVisible(filter,hosts,sorting,((long)filter.page()-1)*filter.size()).stream().map(AgentRepository::agent).toList();
        return new AgentTypes.Page(agents,total,filter.page(),filter.size());
    }

    /**
     * 更新探针名称与数据库修改时间。
     *
     * @param id 目标探针的唯一标识
     * @param name 探针显示名称，服务端按 Unicode 码点限制长度
     */
    public void rename(EntityId id, String name) { mapper.rename(id,name.strip()); }
    /**
     * 替换凭据摘要并递增版本，同时将未撤销探针置为离线。
     *
     * @param id 目标探针的唯一标识
     * @param digest 持久化的凭据 SHA-256 摘要，不是凭据明文
     */
    public void rotate(EntityId id, String digest) {
        mapper.rotate(id,digest);
    }
    /**
     * 仅为尚未撤销的身份记录撤销时间，保持撤销状态不可逆。
     *
     * @param id 目标探针的唯一标识
     * @param now 平台用于时限判断与持久化的当前时刻
     */
    public void revoke(EntityId id, Instant now) {
        mapper.revoke(id,now);
    }
    /**
     * 读取待归并的在线身份快照，用于超时和路由失效判断。
     *
     * @return 持久化标为在线的内部身份快照列表；没有在线记录时为空列表
     */
    public List<Secret> online() { return mapper.online().stream().map(AgentRepository::secret).toList(); }

    /**
     * 将已核验心跳写入当前连接，保留声明与有效能力的不同含义。
     * @param request 已核验心跳
     * @param now 服务端接收时间
     * @param effective 平台有效能力
     */
    public void confirmHeartbeat(AgentTypes.HeartbeatRequest request,Instant now,List<String> effective) {
        mapper.confirmHeartbeat(request,now,String.join(",",request.capabilities()),String.join(",",effective));
    }
    /**
     * 按旧状态、代际和心跳时间条件转离线，防止覆盖并发新心跳。
     * @param snapshot 原在线快照
     * @param reason 固定离线原因
     * @param now 服务端归并时间
     * @return 实际变更行数
     */
    public int markOffline(AgentTypes.Agent snapshot,String reason,Instant now) { return mapper.markOffline(snapshot,reason,now); }
    /**
     * 还原内部身份，数据库空连接凭据版本仍按原 JDBC 读取语义投影为零。
     * @param row 探针持久化实体
     * @return 含摘要与连接栅栏的内部快照
     */
    private static Secret secret(AgentEntity row) {
        return new Secret(agent(row),row.secretDigest(),row.recoveryGeneration(),row.credentialVersion(),row.gatewayId(),
                row.connectionId(),row.connectionCredentialVersion()==null?0:row.connectionCredentialVersion());
    }
    /**
     * 公开投影仅保留探针资料和生命周期，不带凭据摘要。
     * @param row 探针持久化实体
     * @return 不含秘密的公开资料
     */
    private static AgentTypes.Agent agent(AgentEntity row) {
        return new AgentTypes.Agent(row.id(),row.hostId(),row.name(),row.platform(),List.copyOf(Arrays.asList(row.capabilities())),
                row.status(),row.lastValidHeartbeatAt(),row.connectionEpoch(),row.disconnectReason(),row.createdAt(),row.revokedAt());
    }
    /**
     * 将缺失探针或已删除主机统一映射为未找到。
     *
     * @return 错误码为 {@code NOT_FOUND} 的业务异常对象，由调用方决定何时抛出
     */
    static ApiException missing() { return new ApiException("NOT_FOUND","探针不存在",HttpStatus.NOT_FOUND); }
}
