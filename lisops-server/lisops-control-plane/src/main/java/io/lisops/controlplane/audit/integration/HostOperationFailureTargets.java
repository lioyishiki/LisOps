package io.lisops.controlplane.audit.integration;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.util.ContentCachingRequestWrapper;

/** 将有限写路由解析成实际失败目标，仅提取标识符，不保留任何业务原文。 */
@Component
public final class HostOperationFailureTargets {
    private static final Pattern HOST=Pattern.compile("/api/v1/hosts/([a-fA-F0-9-]{36})(/metrics/registrations)?");
    private static final Pattern RULE=Pattern.compile("/api/v1/alert-rules/([a-fA-F0-9-]{36})");
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    /**
     * 复用数据库与严格JSON策略，失败正文只能在内存中短暂识别目标。
     * @param jdbc 已有规则的主机关联权威
     * @param json 平台JSON编码器
     */
    public HostOperationFailureTargets(JdbcTemplate jdbc,ObjectMapper json) {
        this.jdbc=jdbc;
        this.json=json.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    /**
     * 仅覆盖真实资产、规则与采集登记写入，读查询失败不会伪装成配置变更。
     * @param request 经过浏览器安全边界的原始请求
     * @return 请求是否属于可归属主机的固定写路由
     */
    public boolean applies(HttpServletRequest request) {
        if (!Set.of("POST","PUT","DELETE").contains(request.getMethod())) return false;
        String path=request.getRequestURI();
        return HOST.matcher(path).matches() || RULE.matcher(path).matches()
                || path.equals("/api/v1/alert-rules") || path.equals("/api/v1/hosts/batch-group");
    }

    /**
     * 解析实际请求目标，未知或格式非法目标保留为不可归属，不制造主机事实。
     * @param request 已缓存至多64KiB的失败请求
     * @return 固定动作及最多100个明确主机标识
     * @throws IOException 读取尚未被MVC消费的有界正文失败
     * @throws org.springframework.dao.DataAccessException 读取现存规则对应的真实主机失败
     */
    public Target target(ContentCachingRequestWrapper request) throws IOException {
        String path=request.getRequestURI();
        var host=HOST.matcher(path);
        if (host.matches()) return hostTarget(request.getMethod(),host.group(1),host.group(2));
        var rule=RULE.matcher(path);
        if (rule.matches()) return ruleTarget(request.getMethod(),rule.group(1));
        JsonNode body=body(request);
        if (path.equals("/api/v1/alert-rules") && request.getMethod().equals("POST"))
            return new Target("alert-rule:create",ids(List.of(body.path("hostId").asText())));
        if (path.equals("/api/v1/hosts/batch-group") && body.path("hosts").isArray() && body.path("hosts").size()<=100)
            return new Target("host:assign-group",ids(java.util.stream.StreamSupport.stream(body.path("hosts").spliterator(),false)
                    .map(entry->entry.path("id").asText()).toList()));
        return new Target("host:update",List.of());
    }

    /**
     * 主机路由无需读取正文，允许动作与HTTP方法必须精确匹配。
     * @param method 请求方法
     * @param hostId 路由中的目标标识
     * @param registration 仅登记路由具有此后缀
     * @return 合法方法目标或空目标
     */
    private static Target hostTarget(String method,String hostId,String registration) {
        if (registration!=null) return new Target("metric-dimension:register",method.equals("POST")?ids(List.of(hostId)):List.of());
        return new Target(method.equals("DELETE")?"host:delete":"host:update",Set.of("PUT","DELETE").contains(method)?ids(List.of(hostId)):List.of());
    }

    /**
     * 规则所属主机从现存记录取得，不能由失败更新正文另报主机。
     * @param method 请求方法
     * @param ruleId 路由规则标识
     * @return 实际所属主机，未知规则为空
     * @throws org.springframework.dao.DataAccessException 读取现存规则对应的真实主机失败
     */
    private Target ruleTarget(String method,String ruleId) {
        var ids=ids(List.of(ruleId));
        if (ids.isEmpty() || !Set.of("PUT","DELETE").contains(method)) return new Target("alert-rule:update",List.of());
        var hosts=jdbc.query("SELECT host_id FROM alert_rules WHERE id=?",(row,index)->row.getObject("host_id",UUID.class),ids.getFirst());
        return new Target(method.equals("DELETE")?"alert-rule:delete":"alert-rule:update",hosts);
    }

    /**
     * 有界读取失败请求；格式错误仅意味着无法可信归属，不将原文写入日志。
     * @param request 有界缓存包装
     * @return 完整合法JSON或明确缺少目标的空对象
     * @throws IOException 底层正文读取失败
     */
    private JsonNode body(ContentCachingRequestWrapper request) throws IOException {
        if (request.getContentLengthLong()>65536) return json.createObjectNode();
        if (request.getContentAsByteArray().length==0) request.getInputStream().readNBytes(65537);
        byte[] content=request.getContentAsByteArray();
        if (content.length==0 || content.length>=65536) return json.createObjectNode();
        try {
            JsonNode parsed=json.readTree(content);
            return parsed!=null && parsed.isObject()?parsed:json.createObjectNode();
        }
        catch (JsonProcessingException invalid) { return json.createObjectNode(); }
    }

    /**
     * UUID解析只保留合法标识，重复主机仅记录一次失败。
     * @param candidates 请求中的有限标识文本
     * @return 标准UUID集合
     */
    private static List<UUID> ids(List<String> candidates) {
        return candidates.stream().filter(candidate->candidate.matches("[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}"))
                .map(UUID::fromString).distinct().toList();
    }

    /**
     * 失败用例的固定业务动作与实际主机集合。
     * @param action 允许的业务动作
     * @param hosts 已解析目标，存在性仍由事务写入核验
     */
    public record Target(String action,List<UUID> hosts) {}
}
