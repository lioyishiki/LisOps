package io.lisops.foundation.http;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.validation.BindException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import jakarta.validation.ConstraintViolationException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiResponse<Void>> application(ApiException failure) {
        return ResponseEntity.status(failure.status()).body(ApiResponse.failure(failure.code(), failure.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> validation(MethodArgumentNotValidException failure) {
        FieldError fieldError = failure.getBindingResult().getFieldErrors().getFirst();
        String constraint = fieldError.getCode();
        String code = "NotBlank".equals(constraint) || "NotNull".equals(constraint)
                ? "VALIDATION_REQUIRED" : "Size".equals(constraint) ? "VALIDATION_SIZE" : "INVALID_ARGUMENT";
        return ResponseEntity.badRequest().body(ApiResponse.failure(code, "请求参数不符合约束"));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, HandlerMethodValidationException.class})
    public ResponseEntity<ApiResponse<Void>> invalidPayload(Exception failure) {
        return ResponseEntity.badRequest().body(ApiResponse.failure("INVALID_ARGUMENT", "请求参数格式错误"));
    }

    @ExceptionHandler(BindException.class)
    public ResponseEntity<ApiResponse<Void>> queryBinding(BindException failure) {
        return ResponseEntity.badRequest().body(ApiResponse.failure("INVALID_ARGUMENT", "查询参数不符合约束"));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiResponse<Void>> dataConflict(DataIntegrityViolationException failure) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.failure("DATA_CONFLICT", "数据状态发生冲突"));
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ApiResponse<Void>> dataUnavailable(DataAccessException failure) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiResponse.failure("PERSISTENCE_UNAVAILABLE", "数据服务暂时不可用"));
    }

    @ExceptionHandler({IllegalArgumentException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class, ConstraintViolationException.class})
    public ResponseEntity<ApiResponse<Void>> boundaryArgument(Exception failure) {
        return ResponseEntity.badRequest().body(ApiResponse.failure("INVALID_ARGUMENT", "请求参数不符合约束"));
    }

    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    public ResponseEntity<ApiResponse<Void>> missing(Exception failure) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.failure("NOT_FOUND", "接口不存在"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> unexpected(Exception failure) {
        LOG.error("event=http_failure code=INTERNAL_ERROR");
        return ResponseEntity.internalServerError().body(ApiResponse.failure("INTERNAL_ERROR", "服务暂时不可用"));
    }
}
