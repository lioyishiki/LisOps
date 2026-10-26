package io.lisops.controlplane.audit;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 提供受审计读取权限保护的事件分页与当前页 JSON 导出接口。 */
@RestController
@RequestMapping("/api/v1/audit-events")
public class AuditController {
    private final AuditQueryService queries;

    /** 注入审计查询服务，使列表和导出共享校验及分页规则。 */
    public AuditController(AuditQueryService queries) {
        this.queries = queries;
    }

    /** 校验查询条件并返回当前页审计事件。 */
    @GetMapping
    @RequiresAction("audit:read")
    public ApiResponse<AuditQueryService.Page> list(@RequestParam Map<String, String> filters) {
        return ApiResponse.success(queries.list(AuditQuery.from(filters)));
    }

    /** 使用与分页读取相同的校验和投影导出当前页，并设置禁止缓存及安全下载响应头。 */
    @GetMapping("/export")
    @RequiresAction("audit:read")
    public ResponseEntity<ApiResponse<AuditQueryService.Page>> export(@RequestParam Map<String, String> filters) {
        AuditQueryService.Page page = queries.list(AuditQuery.from(filters));
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"lisops-audit-events.json\"")
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(page));
    }
}
