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

@RestController
@RequestMapping("/api/v1/audit-events")
public class AuditController {
    private final AuditQueryService queries;

    public AuditController(AuditQueryService queries) {
        this.queries = queries;
    }

    @GetMapping
    @RequiresAction("audit:read")
    public ApiResponse<AuditQueryService.Page> list(@RequestParam Map<String, String> filters) {
        return ApiResponse.success(queries.list(AuditQuery.from(filters)));
    }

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
