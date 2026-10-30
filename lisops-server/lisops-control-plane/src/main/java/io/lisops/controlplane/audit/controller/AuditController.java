package io.lisops.controlplane.audit.controller;

import io.lisops.controlplane.audit.dto.AuditQuery;
import io.lisops.controlplane.audit.dto.AuditTypes;
import io.lisops.controlplane.audit.service.AuditQueryService;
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

    /**
     * 注入审计查询服务，使列表和导出共享校验及分页规则。
     *
     * @param queries 共用分页与字段白名单的审计查询服务
     */
    public AuditController(AuditQueryService queries) {
        this.queries = queries;
    }

    /**
     * 校验查询条件并返回当前页审计事件。
     *
     * @param filters HTTP 查询字符串中的审计分页与过滤条件
     * @return 成功响应，其中 data 为白名单投影的当前页审计事件、过滤总数与分页边界
     */
    @GetMapping
    @RequiresAction("audit:read")
    public ApiResponse<AuditTypes.Page> list(@RequestParam Map<String, String> filters) {
        return ApiResponse.success(queries.list(AuditQuery.from(filters)));
    }

    /**
     * 使用与分页读取相同的校验和投影导出当前页，并设置禁止缓存及安全下载响应头。
     *
     * @param filters HTTP 查询字符串中的审计分页与过滤条件
     * @return 包含当前页审计结果并设置禁止缓存和安全下载头的 JSON 附件响应
     */
    @GetMapping("/export")
    @RequiresAction("audit:read")
    public ResponseEntity<ApiResponse<AuditTypes.Page>> export(@RequestParam Map<String, String> filters) {
        AuditTypes.Page page = queries.list(AuditQuery.from(filters));
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"lisops-audit-events.json\"")
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(page));
    }
}
