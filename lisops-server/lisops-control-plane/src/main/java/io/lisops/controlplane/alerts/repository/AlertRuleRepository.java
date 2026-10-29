package io.lisops.controlplane.alerts.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.controlplane.alerts.dto.AlertTypes;
import io.lisops.foundation.http.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** 持久化规则和乐观锁；查询始终接收明确的授权主机集合。 */
@Repository
public class AlertRuleRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    /**
     * 绑定参数化数据库与规则维度编码器。
     * @param jdbc 当前事务数据库
     * @param json JSON编码器
     */
    public AlertRuleRepository(JdbcTemplate jdbc,ObjectMapper json) { this.jdbc=jdbc; this.json=json; }

    /**
     * 只返回授权范围中的有效规则。
     * @param visibleHosts 授权主机
     * @return 按创建时间排序的规则，至多1000条
     * @throws org.springframework.dao.DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws IllegalStateException 持久化规则维度不是有效的 JSON 映射
     */
    public List<AlertTypes.Rule> list(Set<UUID> visibleHosts) {
        if (visibleHosts.isEmpty()) return List.of();
        return new NamedParameterJdbcTemplate(jdbc).query("SELECT * FROM alert_rules WHERE deleted_at IS NULL AND host_id IN (:hosts) ORDER BY created_at,id LIMIT 1000",
                Map.of("hosts",visibleHosts),this::rule);
    }
    /**
     * 读取指定有效规则，不存在时明确拒绝。
     * @param id 规则标识
     * @return 规则
     * @throws org.springframework.dao.DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws io.lisops.foundation.http.ApiException 指定规则不存在或已被逻辑删除
     * @throws IllegalStateException 持久化规则维度不是有效的 JSON 映射
     */
    public AlertTypes.Rule find(UUID id) {
        var matches=jdbc.query("SELECT * FROM alert_rules WHERE id=? AND deleted_at IS NULL",this::rule,id);
        if (matches.isEmpty()) throw missing();
        return matches.getFirst();
    }
    /**
     * 插入规则及空窗口，使重启不丢评估权威。
     * @param id 新规则标识
     * @param request 已验证配置
     * @throws org.springframework.dao.DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws io.lisops.foundation.http.ApiException 写入后读取的规则已不存在
     * @throws IllegalStateException 规则维度或历史快照无法编码为 JSON
     */
    public void insert(UUID id,AlertTypes.RuleRequest request) {
        jdbc.update("""
                INSERT INTO alert_rules(id,host_id,agent_id,name,metric,dimensions,trigger_operator,trigger_threshold,
                recovery_operator,recovery_threshold,severity,enabled) VALUES (?,?,?,?,?,?::jsonb,?,?,?,?,?,?)
                """,id,request.hostId(),request.agentId(),request.name(),request.metric(),encode(request.dimensions()),
                request.triggerOperator().name(),request.triggerThreshold(),request.recoveryOperator().name(),
                request.recoveryThreshold(),request.severity().name(),request.enabled());
        jdbc.update("INSERT INTO alert_evaluation_state(rule_id,rule_version) VALUES (?,0)",id);
        snapshot(find(id));
    }
    /**
     * 在目标版本上替换规则；修改不搬迁所属series。
     * @param id 规则标识
     * @param request 已验证配置
     * @throws org.springframework.dao.DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws io.lisops.foundation.http.ApiException 规则版本冲突、规则不存在或已被逻辑删除
     * @throws IllegalStateException 规则维度或历史快照无法编码为 JSON
     */
    public void update(UUID id,AlertTypes.RuleRequest request) {
        int count=jdbc.update("""
                UPDATE alert_rules SET name=?,trigger_operator=?,trigger_threshold=?,recovery_operator=?,
                recovery_threshold=?,severity=?,enabled=?,version=version+1,updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND version=? AND deleted_at IS NULL
                """,request.name(),request.triggerOperator().name(),request.triggerThreshold(),request.recoveryOperator().name(),
                request.recoveryThreshold(),request.severity().name(),request.enabled(),id,request.version());
        if (count!=1) throw conflict();
        snapshot(find(id));
    }
    /**
     * 逻辑删除指定版本规则，已有告警保留历史。
     * @param id 规则标识
     * @param version 调用方版本
     * @throws org.springframework.dao.DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws io.lisops.foundation.http.ApiException 规则版本冲突、规则不存在或已被逻辑删除
     */
    public void delete(UUID id,long version) {
        if (jdbc.update("UPDATE alert_rules SET deleted_at=CURRENT_TIMESTAMP,enabled=false,version=version+1 WHERE id=? AND version=? AND deleted_at IS NULL",id,version)!=1)
            throw conflict();
    }
    /**
     * 给后台返回有界有效规则，不使用浏览器权限上下文。
     * @return 启用的规则
     * @throws org.springframework.dao.DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws IllegalStateException 持久化规则维度不是有效的 JSON 映射
     */
    public List<AlertTypes.Rule> enabled() {
        return jdbc.query("SELECT r.* FROM alert_rules r JOIN hosts h ON h.id=r.host_id WHERE r.enabled AND r.deleted_at IS NULL AND h.deleted_at IS NULL ORDER BY r.id LIMIT 1000",this::rule);
    }
    /**
     * 读取触发时版本的不可变规则，不用后来阈值解释旧告警。
     * @param id 规则标识
     * @param version 触发版本
     * @return 当时规则快照
     * @throws org.springframework.dao.DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws IllegalStateException 持久化规则历史快照无法解码
     */
    public AlertTypes.Rule revision(UUID id,long version) {
        String encoded=jdbc.queryForObject("SELECT configuration::text FROM alert_rule_revisions WHERE rule_id=? AND version=?",String.class,id,version);
        try { return json.readValue(encoded,AlertTypes.Rule.class); }
        catch (JsonProcessingException corrupt) { throw new IllegalStateException("Stored rule revision invalid",corrupt); }
    }
    /**
     * 与规则提交同事务保留完整历史配置。
     * @param rule 当前已写入规则
     * @throws org.springframework.dao.DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws IllegalStateException 规则维度或历史快照无法编码为 JSON
     */
    private void snapshot(AlertTypes.Rule rule) {
        try { jdbc.update("INSERT INTO alert_rule_revisions(rule_id,version,configuration) VALUES (?,?,?::jsonb)",rule.id(),rule.configuration().version(),json.writeValueAsString(rule)); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Rule revision cannot encode",failure); }
    }
    /**
     * 将数据库记录映射为公开规则。
     * @param row 数据库游标
     * @param index 当前行号
     * @return 规则
     * @throws SQLException 数据库列读取失败
     * @throws IllegalStateException 持久化规则维度不是有效的 JSON 映射
     */
    private AlertTypes.Rule rule(ResultSet row,int index) throws SQLException {
        var configuration=new AlertTypes.RuleRequest(row.getObject("host_id",UUID.class),row.getObject("agent_id",UUID.class),
                row.getString("name"),row.getString("metric"),dimensions(row.getString("dimensions")),
                AlertTypes.Operator.valueOf(row.getString("trigger_operator")),row.getDouble("trigger_threshold"),
                AlertTypes.Operator.valueOf(row.getString("recovery_operator")),row.getDouble("recovery_threshold"),
                AlertTypes.Severity.valueOf(row.getString("severity")),row.getBoolean("enabled"),row.getLong("version"));
        return new AlertTypes.Rule(row.getObject("id",UUID.class),configuration,row.getTimestamp("created_at").toInstant(),row.getTimestamp("updated_at").toInstant());
    }
    /**
     * 读取服务端写入的有限维度。
     * @param encoded JSON维度
     * @return 不可变维度映射
     * @throws IllegalStateException 持久化规则维度不是有效的 JSON 映射
     */
    private Map<String,String> dimensions(String encoded) {
        try { return Map.copyOf(json.readValue(encoded,new TypeReference<Map<String,String>>() {})); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Stored alert dimensions invalid",failure); }
    }
    /**
     * 规范编码已校验的维度。
     * @param dimensions 固定series维度
     * @return JSON正文
     * @throws IllegalStateException 规则维度无法编码为 JSON
     */
    private String encode(Map<String,String> dimensions) {
        try { return json.writeValueAsString(new java.util.TreeMap<>(dimensions)); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Alert dimensions cannot encode",failure); }
    }
    /**
     * 构造统一的规则或告警不存在异常。
     * @return 固定的资源不存在异常
     */
    public static ApiException missing() { return new ApiException("ALERT_NOT_FOUND","规则或告警不存在",HttpStatus.NOT_FOUND); }
    /**
     * 构造统一的规则乐观锁冲突异常。
     * @return 固定的乐观锁冲突异常
     */
    public static ApiException conflict() { return new ApiException("ALERT_VERSION_CONFLICT","规则版本已经变化",HttpStatus.CONFLICT); }
}
