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

@RestController
@Profile("foundation-test")
@ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
@RequestMapping("/foundation/ai")
public final class SyntheticDiagnosticController {
    public record SyntheticRequest(@NotBlank @Pattern(regexp = "CPU|MEMORY|DISK") String caseType,
                                   @Min(0) @Max(2000) int delayMs) {}
    public record SyntheticResponse(String capability, String summary, String requestId,
                                    String traceId, int eventCount) {}

    private final AiDiagnosticClient client;

    public SyntheticDiagnosticController(AiDiagnosticClient client) {
        this.client = client;
    }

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

    public static DiagnoseRequest syntheticRequest(String caseType, String traceId) {
        return DiagnoseRequest.newBuilder().setDiagnosisId("synthetic-" + UUID.randomUUID())
                .setRunId("run-" + UUID.randomUUID()).setHostId("synthetic-host")
                .setCaseType(caseType).setWindowStartUnixMs(1).setWindowEndUnixMs(2)
                .setEvidenceSnapshotId("synthetic-snapshot").setPolicyVersion("synthetic-v1")
                .setTraceId(traceId).setToolCallBudget(1).setSuperstepBudget(4).build();
    }
}
