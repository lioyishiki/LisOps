package io.lisops.controlplane.agents;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 集中定义探针 HTTP 请求、公开响应及内部连接身份契约。 */
public final class AgentTypes {
    /** 禁止实例化只提供静态规则与类型定义的工具容器。 */
    private AgentTypes() {}
    /** 显式列出支持的平台，协议值与内部枚举名称分开。 */
    public enum Platform {
        LINUX("linux-amd64"), WINDOWS("windows-amd64");
        private final String wire;
        /** 绑定内部平台枚举和对外协议字符串。 */
        Platform(String wire) { this.wire=wire; }
        /** 返回协议规定的平台字符串，避免直接序列化 Java 枚举名称。 */
        @JsonValue public String wire() { return wire; }
        /** 只接受明确支持的平台协议值，未知平台在反序列化边界被拒绝。 */
        @JsonCreator public static Platform parse(String wire) {
            for (Platform platform:values()) if (platform.wire.equals(wire)) return platform;
            throw new IllegalArgumentException("Unsupported agent platform");
        }
    }
    /** 定义探针在线、离线和已撤销的生命周期状态。 */
    public enum Status { ONLINE, OFFLINE, REVOKED }
    /** 承载一次性引导注册输入，包含主机绑定与声明能力。 */
    public record Registration(@NotNull UUID hostId, @NotBlank @Size(max=512) String bootstrapToken,
                               @NotBlank @Size(max=256) String name, @NotNull Platform platform,
                               @NotNull @Size(max=64) List<@NotBlank @Pattern(regexp="[A-Z][A-Z0-9_]{0,63}") String> capabilities) {
        /** 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。 */
        @Override public String toString() { return "Registration[bootstrapToken=REDACTED]"; }
    }
    /** 承载新探针凭据的一次性响应，文本输出须隐藏凭据。 */
    public record Identity(UUID agentId, String credential, String recoveryGeneration) {
        /** 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。 */
        @Override public String toString() { return "Identity[agentId=" + agentId + ",credential=REDACTED]"; }
    }
    /** 承载不含秘密的探针资料与服务端权威在线状态。 */
    public record Agent(UUID id, UUID hostId, String name, Platform platform, List<String> capabilities,
                        Status status, Instant lastValidHeartbeatAt, long connectionEpoch, String disconnectReason,
                        Instant createdAt, Instant revokedAt) {}
    /** 承载当前页记录、总数和分页边界。 */
    public record Page(List<Agent> items, long total, int page, int size) {}
    /** 承载需要校验非空及长度的探针名称修改请求。 */
    public record Rename(@NotBlank @Size(max=256) String name) {}
    /** 承载与连接代际关联的基础信息探测结果。 */
    public record Probe(UUID agentId, long connectionEpoch, String correlationId, Instant receivedAt,
                        Platform platform, String hostname, String agentVersion, List<String> capabilities) {}
    /** 承载探针凭据认证请求，禁止在日志文本中暴露凭据。 */
    public record Authentication(@NotNull UUID agentId, @NotBlank @Size(max=512) String credential) {
        /** 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。 */
        @Override public String toString() { return "Authentication[credential=REDACTED]"; }
    }
    /** 承载认证通过后的主机、平台、能力及凭据版本。 */
    public record Authenticated(UUID agentId, UUID hostId, String recoveryGeneration, Platform platform,
                                List<String> capabilities, long credentialVersion) {}
    /** 承载带凭据的连接分配请求，以请求标识支持幂等重试。 */
    public record Allocation(@NotNull UUID requestId, @NotNull UUID agentId, @NotBlank @Size(max=512) String credential,
                             @NotBlank @Size(max=128) String gatewayId, @NotBlank @Size(max=128) String connectionId,
                             @NotBlank @Size(max=64) String recoveryGeneration) {
        /** 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。 */
        @Override public String toString() { return "Allocation[agentId=" + agentId + ",credential=REDACTED]"; }
    }
    /** 返回已经持久化的连接代际与恢复代际。 */
    public record Allocated(UUID agentId, long connectionEpoch, String recoveryGeneration) {}
    /** 组合探针、网关、连接和代际，作为旧连接隔离栅栏。 */
    public record Connection(@NotNull UUID agentId, @NotBlank @Size(max=128) String gatewayId,
                             @NotBlank @Size(max=128) String connectionId, @Min(1) @Max(9007199254740991L) long connectionEpoch,
                             @NotBlank @Size(max=64) String recoveryGeneration) {}
    /** 承载连接关闭请求及经过白名单处理的断开原因。 */
    public record Close(@NotNull UUID agentId, @NotBlank @Size(max=128) String gatewayId,
                        @NotBlank @Size(max=128) String connectionId, @Min(1) @Max(9007199254740991L) long connectionEpoch,
                        @NotBlank @Size(max=64) String recoveryGeneration, @NotBlank @Size(max=64) String reason) {
        /** 提取不含凭据的连接栅栏，供在线状态与连接有效性判断使用。 */
        public Connection connection() { return new Connection(agentId,gatewayId,connectionId,connectionEpoch,recoveryGeneration); }
    }
    /** 承载带凭据的连接复核请求，文本输出不得泄露凭据。 */
    public record Validation(@NotNull UUID agentId, @NotBlank @Size(max=128) String gatewayId,
                             @NotBlank @Size(max=128) String connectionId, @Min(1) @Max(9007199254740991L) long connectionEpoch,
                             @NotBlank @Size(max=64) String recoveryGeneration, @NotBlank @Size(max=512) String credential) {
        /** 提取不含凭据的连接栅栏，供在线状态与连接有效性判断使用。 */
        public Connection connection() { return new Connection(agentId,gatewayId,connectionId,connectionEpoch,recoveryGeneration); }
        /** 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。 */
        @Override public String toString() { return "Validation[agentId=" + agentId + ",credential=REDACTED]"; }
    }
    /** 返回心跳是否被接受及服务端权威状态与接收时间。 */
    public record Heartbeat(boolean accepted, Instant lastValidHeartbeatAt, Status status) {}
    /** 承载连接身份和基础采集信息，供有效心跳确认上线。 */
    public record HeartbeatRequest(@NotNull UUID agentId,@NotBlank @Size(max=128) String gatewayId,
                                   @NotBlank @Size(max=128) String connectionId,@Min(1) @Max(9007199254740991L) long connectionEpoch,
                                   @NotBlank @Size(max=64) String recoveryGeneration,@NotNull Platform platform,
                                   @NotBlank @Size(max=506) String hostname,@NotBlank @Size(max=128) String agentVersion,
                                   @NotNull @Size(max=64) List<@NotBlank @Pattern(regexp="[A-Z][A-Z0-9_]{0,63}") String> capabilities) {
        /** 提取不含凭据的连接栅栏，供在线状态与连接有效性判断使用。 */
        public Connection connection() { return new Connection(agentId,gatewayId,connectionId,connectionEpoch,recoveryGeneration); }
    }
    /** 返回状态变更是否仍适用于当前连接。 */
    public record Accepted(boolean accepted) {}
    /** 返回当前连接身份复核的布尔结论。 */
    public record Valid(boolean valid) {}
}
