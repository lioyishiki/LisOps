package io.lisops.controlplane.audit;

import io.lisops.foundation.http.ApiException;
import java.util.Set;
import java.util.UUID;
import java.util.Map;
import org.springframework.http.HttpStatus;

/** 约束审计分页与过滤条件，阻止无界读取或非法过滤参数进入查询。 */
public record AuditQuery(int page, int size, String traceId, String action, String outcome, UUID actorId) {
    /** 限制页码、每页数量和过滤值格式，防止非法条件进入数据库查询。 */
    public AuditQuery {
        if (page < 1 || page > 100000 || size < 1 || size > 100
                || (traceId != null && !traceId.matches("[0-9a-f]{32}"))
                || (action != null && !action.matches("[a-zA-Z0-9:_.-]{1,64}"))
                || (outcome != null && !Set.of("SUCCESS", "DENIED", "FAILURE").contains(outcome))) {
            throw new ApiException("INVALID_ARGUMENT", "审计查询条件不符合约束", HttpStatus.BAD_REQUEST);
        }
    }

    /** 应用分页默认值并解析标识符，将所有格式错误转换为统一参数错误。 */
    public static AuditQuery from(Map<String, String> filters) {
        try {
            return new AuditQuery(Integer.parseInt(filters.getOrDefault("page", "1")),
                    Integer.parseInt(filters.getOrDefault("size", "20")), filters.get("traceId"),
                    filters.get("action"), filters.get("outcome"),
                    filters.containsKey("actorId") ? UUID.fromString(filters.get("actorId")) : null);
        } catch (IllegalArgumentException malformed) {
            throw new ApiException("INVALID_ARGUMENT", "审计查询条件不符合约束", HttpStatus.BAD_REQUEST);
        }
    }
}
