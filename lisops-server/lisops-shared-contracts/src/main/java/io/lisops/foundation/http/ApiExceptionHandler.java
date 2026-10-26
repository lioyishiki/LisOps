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

/** 把控制器和框架异常映射为统一响应，禁止将底层异常正文传给调用方。 */
@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /** 按业务异常指定的状态和公开消息返回统一错误信封。 */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiResponse<Void>> application(ApiException failure) {
        return ResponseEntity.status(failure.status()).body(ApiResponse.failure(failure.code(), failure.getMessage()));
    }

    /** 将 Bean 校验中的必填、长度和其它约束映射为稳定错误码。 */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> validation(MethodArgumentNotValidException failure) {
        FieldError fieldError = failure.getBindingResult().getFieldErrors().getFirst();
        String constraint = fieldError.getCode();
        String code = "NotBlank".equals(constraint) || "NotNull".equals(constraint)
                ? "VALIDATION_REQUIRED" : "Size".equals(constraint) ? "VALIDATION_SIZE" : "INVALID_ARGUMENT";
        return ResponseEntity.badRequest().body(ApiResponse.failure(code, "请求参数不符合约束"));
    }

    /** 将无法解析的请求体或方法校验错误转换为参数格式错误。 */
    @ExceptionHandler({HttpMessageNotReadableException.class, HandlerMethodValidationException.class})
    public ResponseEntity<ApiResponse<Void>> invalidPayload(Exception failure) {
        return ResponseEntity.badRequest().body(ApiResponse.failure("INVALID_ARGUMENT", "请求参数格式错误"));
    }

    /** 将查询参数绑定失败转换为安全参数错误。 */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<ApiResponse<Void>> queryBinding(BindException failure) {
        return ResponseEntity.badRequest().body(ApiResponse.failure("INVALID_ARGUMENT", "查询参数不符合约束"));
    }

    /** 把持久化完整性冲突映射为 HTTP 409，隐藏数据库细节。 */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiResponse<Void>> dataConflict(DataIntegrityViolationException failure) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.failure("DATA_CONFLICT", "数据状态发生冲突"));
    }

    /** 把数据库访问异常映射为服务不可用，避免暴露 SQL 或连接信息。 */
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ApiResponse<Void>> dataUnavailable(DataAccessException failure) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiResponse.failure("PERSISTENCE_UNAVAILABLE", "数据服务暂时不可用"));
    }

    /** 统一处理类型转换、缺少参数及边界约束错误。 */
    @ExceptionHandler({IllegalArgumentException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class, ConstraintViolationException.class})
    public ResponseEntity<ApiResponse<Void>> boundaryArgument(Exception failure) {
        return ResponseEntity.badRequest().body(ApiResponse.failure("INVALID_ARGUMENT", "请求参数不符合约束"));
    }

    /** 将不存在的控制器或资源统一返回 HTTP 404。 */
    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    public ResponseEntity<ApiResponse<Void>> missing(Exception failure) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.failure("NOT_FOUND", "接口不存在"));
    }

    /** 记录固定内部错误事件并返回通用失败，禁止把异常正文写入响应。 */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> unexpected(Exception failure) {
        LOG.error("event=http_failure code=INTERNAL_ERROR");
        return ResponseEntity.internalServerError().body(ApiResponse.failure("INTERNAL_ERROR", "服务暂时不可用"));
    }
}
