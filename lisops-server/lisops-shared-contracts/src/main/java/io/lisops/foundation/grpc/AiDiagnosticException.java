package io.lisops.foundation.grpc;

import io.grpc.Status;
import io.lisops.foundation.http.ApiException;
import org.springframework.http.HttpStatus;

public final class AiDiagnosticException extends ApiException {
    private AiDiagnosticException(String code, HttpStatus status) {
        super(code, "AI transport request failed", status);
    }

    public static AiDiagnosticException from(Status status) {
        return switch (status.getCode()) {
            case DEADLINE_EXCEEDED -> new AiDiagnosticException("AI_TIMEOUT", HttpStatus.GATEWAY_TIMEOUT);
            case INVALID_ARGUMENT -> new AiDiagnosticException("AI_INVALID_ARGUMENT", HttpStatus.BAD_REQUEST);
            case RESOURCE_EXHAUSTED -> new AiDiagnosticException("AI_BUDGET_EXCEEDED", HttpStatus.TOO_MANY_REQUESTS);
            case CANCELLED -> new AiDiagnosticException("AI_CANCELLED", HttpStatus.CONFLICT);
            case UNAVAILABLE -> new AiDiagnosticException("AI_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE);
            case FAILED_PRECONDITION -> new AiDiagnosticException("AI_RUN_CONFLICT", HttpStatus.CONFLICT);
            default -> new AiDiagnosticException("AI_FAILURE", HttpStatus.BAD_GATEWAY);
        };
    }
}
