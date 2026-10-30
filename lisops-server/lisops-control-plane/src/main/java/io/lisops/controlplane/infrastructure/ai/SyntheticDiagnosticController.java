package io.lisops.controlplane.infrastructure.ai;

import io.lisops.contracts.ai.v1.DiagnoseRequest;
import io.lisops.contracts.ai.v1.DiagnosisEvent;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.http.RequestContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import org.springframework.context.annotation.Profile;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 仅在基础测试配置开放的合成诊断入口，用于验证 Java 到 Python 的真实 RPC 链路。 */
@RestController
@Profile("foundation-test")
@ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
@RequestMapping("/foundation/ai")
public final class SyntheticDiagnosticController {
    /**
     * 合成诊断的场景类型和受限测试延迟输入。
     *
     * @param caseType 合成诊断场景，支持 CPU、MEMORY 或 DISK
     * @param delayMs 合成诊断延迟选项；2000 表示启用固定延迟测试场景
     */
    public record SyntheticRequest(@NotBlank @Pattern(regexp = "CPU|MEMORY|DISK") String caseType,
                                   @Min(0) @Max(2000) int delayMs) {}
    /**
     * 合成链路结果及请求追踪信息，明确标记只支持合成能力。
     *
     * @param capability 公开的合成诊断能力标识
     * @param summary 合成诊断结论摘要
     * @param requestId 跨服务传播的请求标识；非法追踪字符会映射为摘要
     * @param traceId 诊断及链路传播共享的十六进制链路标识
     * @param eventCount 本次合成诊断实际收到的事件数量
     */
    public record SyntheticResponse(String capability, String summary, String requestId,
                                    String traceId, int eventCount) {}

    private final AiDiagnosticClient client;

    /**
     * 注入 AI 客户端；此入口仅提供合成数据传输验证。
     *
     * @param client 可取消且受调用期限约束的 AI gRPC 客户端
     */
    public SyntheticDiagnosticController(AiDiagnosticClient client) {
        this.client = client;
    }

    /**
     * 生成固定合成证据请求，等待诊断流并返回合成结论及追踪信息。
     *
     * @param input 经 Bean 校验的合成诊断场景及测试延迟
     * @return 标记 SYNTHETIC_ONLY 并包含结论、请求标识及事件数量的成功响应
     * @throws AiDiagnosticException 合成诊断 RPC 或响应流验证失败
     * @throws CompletionException 异步诊断以未映射的内部原因失败
     */
    @PostMapping("/diagnose")
    public ApiResponse<SyntheticResponse> diagnose(@Valid @RequestBody SyntheticRequest input) {
        RequestContext context = RequestContext.current();
        DiagnoseRequest request = syntheticRequest(input.caseType(), context.traceId());
        var scenario = input.delayMs() == 2000 ? AiDiagnosticClient.Scenario.TEST_DELAY : AiDiagnosticClient.Scenario.NORMAL;
        try {
            List<DiagnosisEvent> events = client.startDiagnosis(request, context, scenario).completion().join();
            String summary = events.stream().filter(DiagnosisEvent::hasConclusion).findFirst().orElseThrow()
                    .getConclusion().getSummary();
            return ApiResponse.success(new SyntheticResponse("SYNTHETIC_ONLY", summary,
                    context.requestId(), context.traceId(), events.size()));
        } catch (CompletionException exception) {
            if (exception.getCause() instanceof AiDiagnosticException failure) {
                throw failure;
            }
            throw exception;
        }
    }

    /**
     * 构造带独立运行标识和有限预算的合成诊断请求，不读取真实主机证据。
     *
     * @param caseType 合成诊断场景，支持 CPU、MEMORY 或 DISK
     * @param traceId 诊断及链路传播共享的十六进制链路标识
     * @return 具有随机诊断和运行标识、固定合成证据及有限预算的 protobuf 请求
     */
    public static DiagnoseRequest syntheticRequest(String caseType, String traceId) {
        return DiagnoseRequest.newBuilder().setDiagnosisId("synthetic-" + UUID.randomUUID())
                .setRunId("run-" + UUID.randomUUID()).setHostId("synthetic-host")
                .setCaseType(caseType).setWindowStartUnixMs(1).setWindowEndUnixMs(2)
                .setEvidenceSnapshotId("synthetic-snapshot").setPolicyVersion("synthetic-v1")
                .setTraceId(traceId).setToolCallBudget(1).setSuperstepBudget(4).build();
    }
}
