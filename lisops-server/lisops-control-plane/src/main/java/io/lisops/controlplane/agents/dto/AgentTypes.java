package io.lisops.controlplane.agents.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.validation.AgentQueryPolicy;
import io.lisops.foundation.http.ApiException;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/** 集中定义探针 HTTP 请求、公开响应及内部连接身份契约。 */
public final class AgentTypes {
    /** 禁止实例化只提供静态规则与类型定义的工具容器。 */
    private AgentTypes() {}
    /** 显式列出支持的平台，协议值与内部枚举名称分开。 */
    public enum Platform {
        LINUX("linux-amd64"), WINDOWS("windows-amd64");
        private final String wire;
        /**
         * 绑定内部平台枚举和对外协议字符串。
         *
         * @param wire 协议规定的平台字符串，只允许明确支持的值
         */
        Platform(String wire) { this.wire=wire; }
        /**
         * 返回协议规定的平台字符串，避免直接序列化 Java 枚举名称。
         *
         * @return 协议规定的 linux-amd64 或 windows-amd64 平台值
         */
        @JsonValue public String wire() { return wire; }
        /**
         * 只接受明确支持的平台协议值，未知平台在反序列化边界被拒绝。
         *
         * @param wire 协议规定的平台字符串，只允许明确支持的值
         * @return 与协议字符串精确匹配的受支持平台
         * @throws IllegalArgumentException 平台字符串不是明确支持的协议值
         */
        @JsonCreator public static Platform parse(String wire) {
            for (Platform platform:values()) if (platform.wire.equals(wire)) return platform;
            throw new IllegalArgumentException("Unsupported agent platform");
        }
    }
    /** 定义探针在线、离线和已撤销的生命周期状态。 */
    public enum Status { ONLINE, OFFLINE, REVOKED }
    /**
     * 承载一次性引导注册输入，包含主机绑定与声明能力。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param bootstrapToken 与目标主机绑定、尚未消费的一次性引导凭证
     * @param name 探针显示名称，服务端按 Unicode 码点限制长度
     * @param platform 目标主机或探针所属的受支持操作系统类型
     * @param capabilities 探针自报能力集合，注册时允许包含尚未开放的能力
     */
    public record Registration(@NotNull EntityId hostId, @NotBlank @Size(max=512) String bootstrapToken,
                               @NotBlank @Size(max=256) String name, @NotNull Platform platform,
                               @NotNull @Size(max=64) List<@NotBlank @Pattern(regexp="[A-Z][A-Z0-9_]{0,63}") String> capabilities) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "Registration[bootstrapToken=REDACTED]"; }
    }
    /**
     * 承载新探针凭据的一次性响应，文本输出须隐藏凭据。
     *
     * @param agentId 目标探针的唯一标识
     * @param credential 带格式版本、恢复代际、身份标识和秘密的完整探针凭据
     * @param recoveryGeneration 该身份或连接绑定的恢复代际
     */
    public record Identity(EntityId agentId, String credential, String recoveryGeneration) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "Identity[agentId=" + agentId + ",credential=REDACTED]"; }
    }
    /**
     * 承载不含秘密的探针资料与服务端权威在线状态。
     *
     * @param id 目标探针的唯一标识
     * @param hostId 目标主机资产的唯一标识
     * @param name 探针显示名称，服务端按 Unicode 码点限制长度
     * @param platform 目标主机或探针所属的受支持操作系统类型
     * @param capabilities 平台当前策略允许启用的有效探针能力集合
     * @param status 需要记录或展示的探针在线生命周期状态
     * @param lastValidHeartbeatAt 平台收到最近一次有效心跳的时刻；从未收到时为 null
     * @param connectionEpoch 当前连接代际，必须处于协议安全整数范围
     * @param disconnectReason 平台记录的固定离线或身份失效原因
     * @param createdAt 记录创建时刻
     * @param revokedAt 身份或凭证被撤销的时刻；尚未撤销时为 null
     */
    public record Agent(EntityId id, EntityId hostId, String name, Platform platform, List<String> capabilities,
                        Status status, Instant lastValidHeartbeatAt, long connectionEpoch, String disconnectReason,
                        Instant createdAt, Instant revokedAt) {}
    /**
     * 承载当前页记录、总数和分页边界。
     *
     * @param items 当前页的记录列表，当前页无匹配记录时为空列表
     * @param total 当前过滤范围内全部记录数量
     * @param page 从 1 开始的请求页码
     * @param size 每页记录数，业务查询上限为 100
     */
    public record Page(List<Agent> items, long total, int page, int size) {}
    /**
     * 承载需要校验非空及长度的探针名称修改请求。
     *
     * @param name 探针显示名称，服务端按 Unicode 码点限制长度
     */
    public record Rename(@NotBlank @Size(max=256) String name) {}
    /**
     * 承载与连接代际关联的基础信息探测结果。
     *
     * @param agentId 目标探针的唯一标识
     * @param connectionEpoch 当前连接代际，必须处于协议安全整数范围
     * @param correlationId 此次探测请求与响应使用的关联标识
     * @param receivedAt 平台确认该消息有效时记录的接收时刻
     * @param platform 目标主机或探针所属的受支持操作系统类型
     * @param hostname 探针自报主机名，不作为认证或授权依据
     * @param agentVersion 探针自报版本号，长度由请求边界校验
     * @param capabilities 平台当前策略允许启用的有效探针能力集合
     */
    public record Probe(EntityId agentId, long connectionEpoch, String correlationId, Instant receivedAt,
                        Platform platform, String hostname, String agentVersion, List<String> capabilities) {}
    /**
     * 承载探针凭据认证请求，禁止在日志文本中暴露凭据。
     *
     * @param agentId 目标探针的唯一标识
     * @param credential 带格式版本、恢复代际、身份标识和秘密的完整探针凭据
     */
    public record Authentication(@NotNull EntityId agentId, @NotBlank @Size(max=512) String credential) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "Authentication[credential=REDACTED]"; }
    }
    /**
     * 承载认证通过后的主机、平台、能力及凭据版本。
     *
     * @param agentId 目标探针的唯一标识
     * @param hostId 目标主机资产的唯一标识
     * @param recoveryGeneration 该身份或连接绑定的恢复代际
     * @param platform 目标主机或探针所属的受支持操作系统类型
     * @param capabilities 平台当前策略允许启用的有效探针能力集合
     * @param credentialVersion 当前探针凭据版本，用于隔离轮换前连接
     */
    public record Authenticated(EntityId agentId, EntityId hostId, String recoveryGeneration, Platform platform,
                                List<String> capabilities, long credentialVersion) {}
    /**
     * 承载带凭据的连接分配请求，以请求标识支持幂等重试。
     *
     * @param requestId 同一连接分配的幂等请求标识
     * @param agentId 目标探针的唯一标识
     * @param credential 带格式版本、恢复代际、身份标识和秘密的完整探针凭据
     * @param gatewayId 当前连接所属的网关实例标识
     * @param connectionId 由网关分配的具体连接标识
     * @param recoveryGeneration 该身份或连接绑定的恢复代际
     */
    public record Allocation(@NotNull UUID requestId, @NotNull EntityId agentId, @NotBlank @Size(max=512) String credential,
                             @NotBlank @Size(max=128) String gatewayId, @NotBlank @Size(max=128) String connectionId,
                             @NotBlank @Size(max=64) String recoveryGeneration) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "Allocation[agentId=" + agentId + ",credential=REDACTED]"; }
    }
    /**
     * 返回已经持久化的连接代际与恢复代际。
     *
     * @param agentId 目标探针的唯一标识
     * @param connectionEpoch 当前连接代际，必须处于协议安全整数范围
     * @param recoveryGeneration 该身份或连接绑定的恢复代际
     */
    public record Allocated(EntityId agentId, long connectionEpoch, String recoveryGeneration) {}
    /**
     * 组合探针、网关、连接和代际，作为旧连接隔离栅栏。
     *
     * @param agentId 目标探针的唯一标识
     * @param gatewayId 当前连接所属的网关实例标识
     * @param connectionId 由网关分配的具体连接标识
     * @param connectionEpoch 当前连接代际，必须处于协议安全整数范围
     * @param recoveryGeneration 该身份或连接绑定的恢复代际
     */
    public record Connection(@NotNull EntityId agentId, @NotBlank @Size(max=128) String gatewayId,
                             @NotBlank @Size(max=128) String connectionId, @Min(1) @Max(9007199254740991L) long connectionEpoch,
                             @NotBlank @Size(max=64) String recoveryGeneration) {}
    /**
     * 承载连接关闭请求及经过白名单处理的断开原因。
     *
     * @param agentId 目标探针的唯一标识
     * @param gatewayId 当前连接所属的网关实例标识
     * @param connectionId 由网关分配的具体连接标识
     * @param connectionEpoch 当前连接代际，必须处于协议安全整数范围
     * @param recoveryGeneration 该身份或连接绑定的恢复代际
     * @param reason 平台记录的固定连接关闭或状态变更原因
     */
    public record Close(@NotNull EntityId agentId, @NotBlank @Size(max=128) String gatewayId,
                        @NotBlank @Size(max=128) String connectionId, @Min(1) @Max(9007199254740991L) long connectionEpoch,
                        @NotBlank @Size(max=64) String recoveryGeneration, @NotBlank @Size(max=64) String reason) {
        /**
         * 提取不含凭据的连接栅栏，供在线状态与连接有效性判断使用。
         *
         * @return 不含凭据明文的探针连接栅栏
         */
        public Connection connection() { return new Connection(agentId,gatewayId,connectionId,connectionEpoch,recoveryGeneration); }
    }
    /**
     * 承载带凭据的连接复核请求，文本输出不得泄露凭据。
     *
     * @param agentId 目标探针的唯一标识
     * @param gatewayId 当前连接所属的网关实例标识
     * @param connectionId 由网关分配的具体连接标识
     * @param connectionEpoch 当前连接代际，必须处于协议安全整数范围
     * @param recoveryGeneration 该身份或连接绑定的恢复代际
     * @param credential 带格式版本、恢复代际、身份标识和秘密的完整探针凭据
     */
    public record Validation(@NotNull EntityId agentId, @NotBlank @Size(max=128) String gatewayId,
                             @NotBlank @Size(max=128) String connectionId, @Min(1) @Max(9007199254740991L) long connectionEpoch,
                             @NotBlank @Size(max=64) String recoveryGeneration, @NotBlank @Size(max=512) String credential) {
        /**
         * 提取不含凭据的连接栅栏，供在线状态与连接有效性判断使用。
         *
         * @return 不含凭据明文的探针连接栅栏
         */
        public Connection connection() { return new Connection(agentId,gatewayId,connectionId,connectionEpoch,recoveryGeneration); }
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "Validation[agentId=" + agentId + ",credential=REDACTED]"; }
    }
    /**
     * 返回心跳是否被接受及服务端权威状态与接收时间。
     *
     * @param accepted 当前连接的请求是否被接受
     * @param lastValidHeartbeatAt 平台收到最近一次有效心跳的时刻；从未收到时为 null
     * @param status 需要记录或展示的探针在线生命周期状态
     */
    public record Heartbeat(boolean accepted, Instant lastValidHeartbeatAt, Status status) {}
    /**
     * 承载连接身份和基础采集信息，供有效心跳确认上线。
     *
     * @param agentId 目标探针的唯一标识
     * @param gatewayId 当前连接所属的网关实例标识
     * @param connectionId 由网关分配的具体连接标识
     * @param connectionEpoch 当前连接代际，必须处于协议安全整数范围
     * @param recoveryGeneration 该身份或连接绑定的恢复代际
     * @param platform 目标主机或探针所属的受支持操作系统类型
     * @param hostname 探针自报主机名，不作为认证或授权依据
     * @param agentVersion 探针自报版本号，长度由请求边界校验
     * @param capabilities 探针自报能力集合，注册时允许包含尚未开放的能力
     */
    public record HeartbeatRequest(@NotNull EntityId agentId,@NotBlank @Size(max=128) String gatewayId,
                                   @NotBlank @Size(max=128) String connectionId,@Min(1) @Max(9007199254740991L) long connectionEpoch,
                                   @NotBlank @Size(max=64) String recoveryGeneration,@NotNull Platform platform,
                                   @NotBlank @Size(max=506) String hostname,@NotBlank @Size(max=128) String agentVersion,
                                   @NotNull @Size(max=64) List<@NotBlank @Pattern(regexp="[A-Z][A-Z0-9_]{0,63}") String> capabilities) {
        /**
         * 提取不含凭据的连接栅栏，供在线状态与连接有效性判断使用。
         *
         * @return 不含凭据明文的探针连接栅栏
         */
        public Connection connection() { return new Connection(agentId,gatewayId,connectionId,connectionEpoch,recoveryGeneration); }
    }
    /**
     * 返回状态变更是否仍适用于当前连接。
     *
     * @param accepted 当前连接的请求是否被接受
     */
    public record Accepted(boolean accepted) {}
    /**
     * 返回当前连接身份复核的布尔结论。
     *
     * @param valid 连接身份与当前权威是否一致
     */
    public record Valid(boolean valid) {}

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
            if (page < 1 || size < 1 || size > 100 || AgentQueryPolicy.sortColumn(sort)==null || !Set.of("asc","desc").contains(direction)) {
                throw new ApiException("VALIDATION_ERROR", "探针分页或排序参数无效", HttpStatus.BAD_REQUEST);
            }
        }
    }
    /**
     * 携带身份变更前的连接与在线状态，供同事务状态事件使用，不传递凭据摘要。
     * @param connection 原持久化连接栅栏
     * @param previousStatus 变更前在线状态
     * @param status 变更后状态
     * @param reason 固定变更原因
     * @param occurredAt 平台记录时刻
     */
    public record PresenceChange(Connection connection,Status previousStatus,String status,String reason,Instant occurredAt) {}
}
