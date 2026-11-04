package io.lisops.controlplane.task.validation;

import io.lisops.contracts.task.CommandCatalog;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecuritySecrets;
import java.util.Map;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 将固定目录与严格参数验证集中为一处，审批和调度不能各自定义命令摘要。 */
@Component
public class TaskCommandPolicy {
    /** 服务端规范化后的不可变命令配置。 */
    public record Snapshot(String commandId, Map<String,Object> parameters, int timeoutSeconds,
                           int catalogVersion, String commandHash, boolean readOnly, boolean safeRetry) {}
    /**
     * 只接受目录明示的单个选项，拒绝未知字段和自由 shell 内容。
     * @param commandId 目录编码
     * @param parameters 仅含 args 列表的对象，空对象等价于无参数
     * @param timeoutSeconds 一至三百秒期限
     * @return 服务端计算的命令配置与摘要
     */
    public Snapshot snapshot(String commandId, Map<String,Object> parameters, int timeoutSeconds) {
        final CommandCatalog.Command command;
        try { command = CommandCatalog.require(commandId); }
        catch (IllegalArgumentException unknown) { throw invalid(); }
        if (parameters == null || !Set.of("args").containsAll(parameters.keySet())
                || timeoutSeconds < 1 || timeoutSeconds > 300) throw invalid();
        Object supplied = parameters.getOrDefault("args", List.of());
        if (!(supplied instanceof List<?> args) || args.size() > 1) throw invalid();
        Set<String> allowed = "uname".equals(commandId) ? Set.of("-a","-s","-r","-m") : Set.of("-u","-g","-G");
        if (args.stream().anyMatch(arg -> !(arg instanceof String text) || !allowed.contains(text))) throw invalid();
        List<String> arguments = args.stream().map(String.class::cast).toList();
        String canonical = command.id()+"\n"+command.version()+"\n"+String.join("\n", arguments);
        return new Snapshot(command.id(), Map.of("args", arguments), timeoutSeconds, command.version(),
                SecuritySecrets.sha256(canonical),command.readOnly(),command.safeRetry());
    }
    /**
     * 返回稳定无敏感内容的参数错误。
     * @return 目录或参数拒绝异常
     */
    private static ApiException invalid() {
        return new ApiException("TASK_COMMAND_INVALID", "命令、参数或执行期限不符合目录", HttpStatus.BAD_REQUEST);
    }
}
