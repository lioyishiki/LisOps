package io.lisops.controlplane.agents;

import io.lisops.foundation.http.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 持久化探针公开资料、凭据摘要和连接身份，隔离敏感数据投影。 */
@Repository
public class AgentRepository {
    private static final Map<String,String> SORTS = Map.of("createdAt", "created_at", "name", "name", "lastValidHeartbeatAt", "last_valid_heartbeat_at");
    private final JdbcTemplate jdbc;

    /**
     * 注入控制面 JDBC 数据源，用于探针身份与连接状态持久化。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     */
    public AgentRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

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
    public record NewAgent(UUID id, UUID bindingId, AgentTypes.Registration registration, String digest, String generation,
                           List<String> capabilities) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "NewAgent[id="+id+",credentials=REDACTED]"; }
    }
    /**
     * 限定探针分页、状态和排序条件，构造时完成边界校验。
     *
     * @param page 从 1 开始的请求页码
     * @param size 每页记录数，业务查询上限为 100
     * @param status 可选探针状态；null 表示不按在线状态过滤
     * @param sort 客户端排序字段，只会映射到已知白名单列
     * @param direction 已限制为 asc 或 desc 的排序方向
     */
    public record Filter(int page, int size, AgentTypes.Status status, String sort, String direction) {
        /**
         * 构造时限制页码、每页数量与排序白名单，避免非法请求进入 SQL。
         *
         * @param page 从 1 开始的请求页码
         * @param size 每页记录数，业务查询上限为 100
         * @param status 可选探针状态；null 表示不按在线状态过滤
         * @param sort 客户端排序字段，只会映射到已知白名单列
         * @param direction 已限制为 asc 或 desc 的排序方向
         * @throws ApiException 探针分页数量、页码或排序条件不符合允许范围
         */
        public Filter {
            if (page < 1 || size < 1 || size > 100 || !SORTS.containsKey(sort) || !Set.of("asc","desc").contains(direction)) {
                throw new ApiException("VALIDATION_ERROR", "探针分页或排序参数无效", HttpStatus.BAD_REQUEST);
            }
        }
    }

    /**
     * 仅在主机存在且平台相符时建立探针，并将主机登记为已注册。
     *
     * @param agent 包含注册绑定、摘要与有效能力的新探针资料
     * @throws ApiException 目标主机不存在、已删除或平台与注册请求不一致
     */
    public void insert(NewAgent agent) {
        var registration = agent.registration();
        int inserted=jdbc.update("""
                INSERT INTO agents(id,host_id,binding_id,name,platform,capabilities,declared_capabilities,secret_digest,recovery_generation)
                SELECT ?,?,?,?, ?,string_to_array(?,','),string_to_array(?,','),?,?
                WHERE EXISTS (SELECT 1 FROM hosts WHERE id=? AND platform=? AND deleted_at IS NULL)
                """, agent.id(),registration.hostId(),agent.bindingId(),registration.name().strip(),registration.platform().name(),
                String.join(",",agent.capabilities()),String.join(",",registration.capabilities()),agent.digest(),agent.generation(),
                registration.hostId(),registration.platform().name());
        if (inserted!=1) throw new ApiException("AGENT_PLATFORM_MISMATCH","探针平台与主机资产不一致",HttpStatus.BAD_REQUEST);
        jdbc.update("UPDATE hosts SET registration_status='REGISTERED',updated_at=clock_timestamp() WHERE id=?",registration.hostId());
    }

    /**
     * 锁定探针身份行，将同探针的分配、心跳和凭据变更串行化。
     *
     * @param id 目标探针的唯一标识
     * @return 包含摘要、凭据版本和连接栅栏的内部探针身份快照
     * @throws ApiException 探针不存在，或其关联主机已经删除
     */
    public Secret secret(UUID id) {
        List<Secret> agents = jdbc.query("SELECT a.* FROM agents a JOIN hosts h ON h.id=a.host_id WHERE a.id=? AND h.deleted_at IS NULL FOR UPDATE OF a",
                this::secretRow,id);
        if (agents.isEmpty()) throw missing();
        return agents.getFirst();
    }

    /**
     * 返回仍属于有效主机的探针公开投影，不将凭据摘要映射到响应。
     *
     * @param id 目标探针的唯一标识
     * @return 不含凭据秘密的当前探针资料及平台在线状态
     * @throws ApiException 目标探针不存在
     */
    public AgentTypes.Agent find(UUID id) {
        List<AgentTypes.Agent> agents = jdbc.query("SELECT a.* FROM agents a JOIN hosts h ON h.id=a.host_id WHERE a.id=? AND h.deleted_at IS NULL",this::agentRow,id);
        if (agents.isEmpty()) throw missing();
        return agents.getFirst();
    }

    /**
     * 仅查询明确授权的主机集合，使用白名单排序和稳定标识符分页。
     *
     * @param filter 已校验页码、数量、状态和排序的探针过滤条件
     * @param hosts 本次查询明确授权的主机标识集合；空集不匹配任何探针
     * @return 当前用户可见探针的当前页、过滤总数与分页边界
     */
    public AgentTypes.Page page(Filter filter, Set<UUID> hosts) {
        if (hosts.isEmpty()) return new AgentTypes.Page(List.of(),0,filter.page(),filter.size());
        List<Object> parameters = new ArrayList<>(hosts);
        String predicate = " FROM agents a JOIN hosts h ON h.id=a.host_id WHERE h.deleted_at IS NULL AND a.host_id IN ("
                + String.join(",",java.util.Collections.nCopies(hosts.size(),"?")) + ")";
        if (filter.status()!=null) { predicate += " AND a.status=?"; parameters.add(filter.status().name()); }
        Long total = jdbc.queryForObject("SELECT count(*)"+predicate,Long.class,parameters.toArray());
        parameters.add(filter.size()); parameters.add(((long)filter.page()-1)*filter.size());
        List<AgentTypes.Agent> agents = jdbc.query("SELECT a.*"+predicate+" ORDER BY a."+SORTS.get(filter.sort())+" "+filter.direction()
                +" NULLS LAST,a.id LIMIT ? OFFSET ?",this::agentRow,parameters.toArray());
        return new AgentTypes.Page(agents,total,filter.page(),filter.size());
    }

    /**
     * 更新探针名称与数据库修改时间。
     *
     * @param id 目标探针的唯一标识
     * @param name 探针显示名称，服务端按 Unicode 码点限制长度
     */
    public void rename(UUID id, String name) { jdbc.update("UPDATE agents SET name=?,updated_at=clock_timestamp() WHERE id=?",name.strip(),id); }
    /**
     * 替换凭据摘要并递增版本，同时将未撤销探针置为离线。
     *
     * @param id 目标探针的唯一标识
     * @param digest 持久化的凭据 SHA-256 摘要，不是凭据明文
     */
    public void rotate(UUID id, String digest) {
        jdbc.update("""
                UPDATE agents SET secret_digest=?,credential_version=credential_version+1,status='OFFLINE',
                    disconnect_reason='CREDENTIAL_ROTATED',updated_at=clock_timestamp() WHERE id=? AND revoked_at IS NULL
                """,digest,id);
    }
    /**
     * 仅为尚未撤销的身份记录撤销时间，保持撤销状态不可逆。
     *
     * @param id 目标探针的唯一标识
     * @param now 平台用于时限判断与持久化的当前时刻
     */
    public void revoke(UUID id, Instant now) {
        jdbc.update("UPDATE agents SET status='REVOKED',revoked_at=?,disconnect_reason='CREDENTIAL_REVOKED',updated_at=? WHERE id=? AND revoked_at IS NULL",
                Timestamp.from(now),Timestamp.from(now),id);
    }
    /**
     * 读取待归并的在线身份快照，用于超时和路由失效判断。
     *
     * @return 持久化标为在线的内部身份快照列表；没有在线记录时为空列表
     */
    public List<Secret> online() { return jdbc.query("SELECT * FROM agents WHERE status='ONLINE'",this::secretRow); }

    /**
     * 映射内部身份投影，额外包含摘要、凭据版本和网关连接信息。
     *
     * @param row 当前 JDBC 查询返回的数据库行
     * @param index JDBC 行映射回调提供的行序号，本映射不依赖该值
     * @return 包含摘要、凭据版本和连接栅栏的内部探针身份快照
     * @throws SQLException 读取当前数据库行的字段、数组或时间失败
     */
    private Secret secretRow(ResultSet row, int index) throws SQLException {
        return new Secret(agentRow(row,index),row.getString("secret_digest"),row.getString("recovery_generation"),
                row.getLong("credential_version"),row.getString("gateway_id"),row.getString("connection_id"),row.getLong("connection_credential_version"));
    }
    /**
     * 映射面向 API 的探针资料，敏感凭据字段不会进入此类型。
     *
     * @param row 当前 JDBC 查询返回的数据库行
     * @param index JDBC 行映射回调提供的行序号，本映射不依赖该值
     * @return 不含凭据秘密的当前探针资料及平台在线状态
     * @throws SQLException 读取当前数据库行的字段、数组或时间失败
     */
    private AgentTypes.Agent agentRow(ResultSet row, int index) throws SQLException {
        String[] capabilities = (String[])row.getArray("capabilities").getArray();
        return new AgentTypes.Agent(row.getObject("id",UUID.class),row.getObject("host_id",UUID.class),row.getString("name"),
                AgentTypes.Platform.valueOf(row.getString("platform")),List.copyOf(Arrays.asList(capabilities)),
                AgentTypes.Status.valueOf(row.getString("status")),instant(row.getTimestamp("last_valid_heartbeat_at")),
                row.getLong("connection_epoch"),row.getString("disconnect_reason"),instant(row.getTimestamp("created_at")),instant(row.getTimestamp("revoked_at")));
    }
    /**
     * 转换可空数据库时间，保留尚未心跳或尚未撤销的空值语义。
     *
     * @param stamp 可空数据库时间；null 需保留为尚未发生事件的语义
     * @return 对应的 Instant；数据库时间为 null 时仍返回 null
     */
    private static Instant instant(Timestamp stamp) { return stamp==null ? null : stamp.toInstant(); }
    /**
     * 将缺失探针或已删除主机统一映射为未找到。
     *
     * @return 错误码为 {@code NOT_FOUND} 的业务异常对象，由调用方决定何时抛出
     */
    static ApiException missing() { return new ApiException("NOT_FOUND","探针不存在",HttpStatus.NOT_FOUND); }
}
