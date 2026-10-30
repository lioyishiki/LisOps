package io.lisops.controlplane.audit.dto;

import io.lisops.contracts.EntityId;
import io.lisops.foundation.http.ApiException;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * 约束审计分页与过滤条件，阻止无界读取或非法过滤参数进入查询。
 *
 * @param page 从 1 开始的请求页码
 * @param size 每页记录数，业务查询上限为 100
 * @param traceId 用于关联同一调用链的追踪标识
 * @param action 需要校验或记录的固定动作权限标识
 * @param outcome 固定审计结果，限定为 SUCCESS、DENIED 或 FAILURE
 * @param actorId 审计事件的操作主体标识
 */
public record AuditQuery(int page, int size, String traceId, String action, String outcome, EntityId actorId) {
    /**
     * 限制页码、每页数量和过滤值格式，防止非法条件进入数据库查询。
     *
     * @param page 从 1 开始的请求页码
     * @param size 每页记录数，业务查询上限为 100
     * @param traceId 用于关联同一调用链的追踪标识
     * @param action 需要校验或记录的固定动作权限标识
     * @param outcome 固定审计结果，限定为 SUCCESS、DENIED 或 FAILURE
     * @param actorId 审计事件的操作主体标识
     * @throws ApiException 分页范围或审计过滤值格式不符合约束
     */
    public AuditQuery {
        if (page < 1 || page > 100000 || size < 1 || size > 100
                || (traceId != null && !traceId.matches("[0-9a-f]{32}"))
                || (action != null && !action.matches("[a-zA-Z0-9:_.-]{1,64}"))
                || (outcome != null && !Set.of("SUCCESS", "DENIED", "FAILURE").contains(outcome))) {
            throw new ApiException("INVALID_ARGUMENT", "审计查询条件不符合约束", HttpStatus.BAD_REQUEST);
        }
    }

    /**
     * 应用分页默认值并解析标识符，将所有格式错误转换为统一参数错误。
     *
     * @param filters HTTP 查询字符串中的审计分页与过滤条件
     * @return 应用默认分页并完成格式与范围校验的审计查询条件
     * @throws ApiException 页码、数量、用户标识无法解析或过滤条件无效
     */
    public static AuditQuery from(Map<String, String> filters) {
        try {
            return new AuditQuery(Integer.parseInt(filters.getOrDefault("page", "1")),
                    Integer.parseInt(filters.getOrDefault("size", "20")), filters.get("traceId"),
                    filters.get("action"), filters.get("outcome"),
                    filters.containsKey("actorId") ? EntityId.parse(filters.get("actorId")) : null);
        } catch (IllegalArgumentException malformed) {
            throw new ApiException("INVALID_ARGUMENT", "审计查询条件不符合约束", HttpStatus.BAD_REQUEST);
        }
    }
}
