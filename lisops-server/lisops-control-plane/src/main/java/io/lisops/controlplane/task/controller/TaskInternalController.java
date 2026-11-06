package io.lisops.controlplane.task.controller;

import io.lisops.contracts.task.TaskTransportTypes;
import io.lisops.controlplane.task.service.TaskExecutionService;
import io.lisops.foundation.http.StrictRequestJson;
import org.springframework.web.bind.annotation.*;

/** 仅机器令牌边界可达的任务领取与网关回执入口。 */
@RestController
@RequestMapping("/internal/tasks/v1")
public class TaskInternalController {
    private final TaskExecutionService execution;
    private final StrictRequestJson json;
    /**
     * 注入事务执行合同。
     * @param execution 执行用例
     * @param json 严格输入
     */
    public TaskInternalController(TaskExecutionService execution,StrictRequestJson json) {this.execution=execution;this.json=json;}
    /**
     * 消费提交后领取同一执行attempt。
     * @param body 稳定事件
     * @return 派发或明确延后
     */
    @PostMapping("/claim") public TaskTransportTypes.ClaimResponse claim(@RequestBody byte[] body) {
        return execution.claim(json.read(body,TaskTransportTypes.ClaimRequest.class));
    }
    /**
     * 保存完整身份上下文的回执。
     * @param body 网关可信上下文
     * @return 持久接收结果
     */
    @PostMapping("/report") public TaskTransportTypes.ReportResponse report(@RequestBody byte[] body) {
        return execution.report(json.read(body,TaskTransportTypes.Report.class));
    }
}
