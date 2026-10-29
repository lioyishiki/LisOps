package io.lisops.controlplane.agents.validation;

import java.util.Map;

/** 维护探针列表唯一排序白名单，同时供请求验证与 SQL 列投影使用。 */
public final class AgentQueryPolicy {
    private static final Map<String,String> SORTS = Map.of("createdAt", "created_at", "name", "name", "lastValidHeartbeatAt", "last_valid_heartbeat_at");
    /** 禁止实例化静态排序策略。 */
    private AgentQueryPolicy() {}
    /**
     * 将公开排序字段映射到固定数据库列，未知字段返回 null 供边界拒绝。
     * @param sort 公开排序字段
     * @return 白名单列；未知字段为 null
     */
    public static String sortColumn(String sort) { return SORTS.get(sort); }
}
