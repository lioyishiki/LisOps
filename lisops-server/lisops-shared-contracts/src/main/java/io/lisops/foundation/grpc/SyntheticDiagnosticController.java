package io.lisops.foundation.grpc;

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
    /** 合成诊断的场景类型和受限测试延迟输入。 */
    public record SyntheticRequest(@NotBlank @Pattern(regexp = "CPU|MEMORY|DISK") String caseType,
                                   @Min(0) @Max(2000) int delayMs) {}
    /** 合成链路结果及请求追踪信息，明确标记只支持合成能力。 */
    public record SyntheticResponse(String capability, String summary, String requestId,
                                    String traceId, int eventCount) {}

    private final AiDiagnosticClient client;

    /** 注入 AI 客户端；此入口仅提供合成数据传输验证。 */
    public SyntheticDiagnosticController(AiDiagnosticClient client) {
        this.client = client;
    }

    /** 生成固定合成证据请求，等待诊断流并返回合成结论及追踪信息。 */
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

    /** 构造带独立运行标识和有限预算的合成诊断请求，不读取真实主机证据。 */
    public static DiagnoseRequest syntheticRequest(String caseType, String traceId) {
        return DiagnoseRequest.newBuilder().setDiagnosisId("synthetic-" + UUID.randomUUID())
                .setRunId("run-" + UUID.randomUUID()).setHostId("synthetic-host")
                .setCaseType(caseType).setWindowStartUnixMs(1).setWindowEndUnixMs(2)
                .setEvidenceSnapshotId("synthetic-snapshot").setPolicyVersion("synthetic-v1")
                .setTraceId(traceId).setToolCallBudget(1).setSuperstepBudget(4).build();
    }
}
