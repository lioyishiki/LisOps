package io.lisops.contracts.task;

import io.lisops.contracts.EntityId;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Worker、网关和控制面共享的任务传输合同，不依赖运行基础设施。 */
public final class TaskTransportTypes {
    /** 禁止实例化合同容器。 */
    private TaskTransportTypes() {}
    /** 重复消费保持相同 eventId，不把发布重试变成新执行。 */
    public record ClaimRequest(EntityId eventId, EntityId taskId, String recoveryGeneration) {
        /** 纯契约自身拒绝不完整机器请求，无需依赖Spring验证运行体。 */
        public ClaimRequest {
            java.util.Objects.requireNonNull(eventId);java.util.Objects.requireNonNull(taskId);
            if(recoveryGeneration==null||recoveryGeneration.isBlank()||recoveryGeneration.length()>64)throw new IllegalArgumentException("恢复代际缺失");
        }
    }
    /** WSS 执行载荷，agentId 和连接栅栏由外层路由携带。 */
    public record Dispatch(EntityId taskId, int attempt, EntityId hostId, String commandId, int catalogVersion,
                           List<String> args, String commandHash, Instant deadline, String recoveryGeneration) {}
    /** accepted 只表示可派发，不能表示已经开始执行。 */
    public record ClaimResponse(boolean accepted, boolean cancel, Dispatch dispatch, EntityId agentId,
                                Long connectionEpoch, String reason) {}
    /** 当前网关经过机器授权后提交的完整连接身份和已校验任务载荷。 */
    public record Report(EntityId agentId, EntityId hostId, long connectionEpoch, String recoveryGeneration,
                         String connectionId, String gatewayId, long credentialVersion, String type,
                         Map<String,Object> payload) {
        /** 当前连接字段不允许缺省值，避免缺失身份落成内部成功路径。 */
        public Report {
            java.util.Objects.requireNonNull(agentId);java.util.Objects.requireNonNull(hostId);java.util.Objects.requireNonNull(payload);
            if(connectionEpoch<1||connectionEpoch>9007199254740991L||credentialVersion<1||payload.size()>20
                    ||!text(recoveryGeneration,64)||!text(connectionId,128)||!text(gatewayId,128)
                    ||!java.util.Set.of("TASK_ACK","TASK_OUTPUT","TASK_RESULT").contains(type))throw new IllegalArgumentException("任务连接上下文不完整");
        }
    }
    /** 持久接收最终输出与结果之后，Agent 才可以删除原账本输出。 */
    public record ResultAck(EntityId taskId, int attempt, String commandHash, String outputHash) {}
    /** 未齐全的输出返回 accepted=false，允许 Agent 重放原块与结果。 */
    public record ReportResponse(boolean accepted, ResultAck resultAck, String reason) {}
    /**
     * 校验机器身份文本的存在和预算。
     * @param text 字段
     * @param limit 最大字符
     * @return 是否合法
     */
    private static boolean text(String text,int limit) {return text!=null&&!text.isBlank()&&text.length()<=limit;}
}
