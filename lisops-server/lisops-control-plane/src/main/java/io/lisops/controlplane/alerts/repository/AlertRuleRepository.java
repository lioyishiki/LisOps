package io.lisops.controlplane.alerts.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertRuleRow;
import io.lisops.controlplane.alerts.dto.AlertTypes;
import io.lisops.controlplane.alerts.mapper.AlertRuleMapper;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;

/** 持久化规则和乐观锁；查询始终接收明确的授权主机集合。 */
@Repository
public class AlertRuleRepository {
    private final SnowflakeIds ids;
    private final AlertRuleMapper mapper;
    private final ObjectMapper json;
    /**
     * 绑定参数化数据库与规则维度编码器。
     * @param mapper 当前事务数据库
     * @param json JSON编码器
     * @param ids 官方协调的实体雪花发号器
     */
    public AlertRuleRepository(AlertRuleMapper mapper,ObjectMapper json,SnowflakeIds ids) { this.ids=ids; this.mapper=mapper; this.json=json; }

    /**
     * 为本仓储的新实体申请官方协调雪花身份，算法与节点租约由 CosId 负责。
     * @return 正 long 范围的雪花实体身份
     */
    public EntityId newIdentity() { return new EntityId(ids.generate()); }

    /**
     * 只返回授权范围中的有效规则。
     * @param visibleHosts 授权主机
     * @return 按创建时间排序的规则，至多1000条
     * @throws DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws IllegalStateException 持久化规则维度不是有效的 JSON 映射
     */
    public List<AlertTypes.Rule> list(Set<EntityId> visibleHosts) {
        if (visibleHosts.isEmpty()) return List.of();
        return mapper.visible(visibleHosts).stream().map(this::rule).toList();
    }
    /**
     * 读取指定有效规则，不存在时明确拒绝。
     * @param id 规则标识
     * @return 规则
     * @throws DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws ApiException 指定规则不存在或已被逻辑删除
     * @throws IllegalStateException 持久化规则维度不是有效的 JSON 映射
     */
    public AlertTypes.Rule find(EntityId id) {
        var matches=mapper.find(id);
        if (matches.isEmpty()) throw missing();
        return rule(matches.getFirst());
    }
    /**
     * 插入规则及空窗口，使重启不丢评估权威。
     * @param id 新规则标识
     * @param request 已验证配置
     * @throws DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws ApiException 写入后读取的规则已不存在
     * @throws IllegalStateException 规则维度或历史快照无法编码为 JSON
     */
    public void insert(EntityId id,AlertTypes.RuleRequest request) {
        mapper.insert(id,request,encode(request.dimensions()));
        mapper.initializeState(id);
        snapshot(find(id));
    }
    /**
     * 在目标版本上替换规则；修改不搬迁所属series。
     * @param id 规则标识
     * @param request 已验证配置
     * @throws DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws ApiException 规则版本冲突、规则不存在或已被逻辑删除
     * @throws IllegalStateException 规则维度或历史快照无法编码为 JSON
     */
    public void update(EntityId id,AlertTypes.RuleRequest request) {
        int count=mapper.update(id,request);
        if (count!=1) throw conflict();
        snapshot(find(id));
    }
    /**
     * 逻辑删除指定版本规则，已有告警保留历史。
     * @param id 规则标识
     * @param version 调用方版本
     * @throws DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws ApiException 规则版本冲突、规则不存在或已被逻辑删除
     */
    public void delete(EntityId id,long version) {
        if (mapper.delete(id,version)!=1)
            throw conflict();
    }
    /**
     * 给后台返回有界有效规则，不使用浏览器权限上下文。
     * @return 启用的规则
     * @throws DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws IllegalStateException 持久化规则维度不是有效的 JSON 映射
     */
    public List<AlertTypes.Rule> enabled() {
        return mapper.enabled().stream().map(this::rule).toList();
    }
    /**
     * 读取触发时版本的不可变规则，不用后来阈值解释旧告警。
     * @param id 规则标识
     * @param version 触发版本
     * @return 当时规则快照
     * @throws DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws IllegalStateException 持久化规则历史快照无法解码
     */
    public AlertTypes.Rule revision(EntityId id,long version) {
        String encoded=mapper.revision(id,version);
        if (encoded==null) throw new EmptyResultDataAccessException(1);
        try { return json.readValue(encoded,AlertTypes.Rule.class); }
        catch (JsonProcessingException corrupt) { throw new IllegalStateException("Stored rule revision invalid",corrupt); }
    }
    /**
     * 与规则提交同事务保留完整历史配置。
     * @param rule 当前已写入规则
     * @throws DataAccessException 规则或历史版本的数据库读取、写入失败
     * @throws IllegalStateException 规则维度或历史快照无法编码为 JSON
     */
    private void snapshot(AlertTypes.Rule rule) {
        try { mapper.snapshot(rule.id(),rule.configuration().version(),json.writeValueAsString(rule)); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Rule revision cannot encode",failure); }
    }
    /**
     * 从真实行投影构建公开规则，保留既有 JSON 维度错误合同。
     * @param row MyBatis 规则行投影
     * @return 公开规则配置及审计时间
     */
    private AlertTypes.Rule rule(AlertRuleRow row) {
        var configuration=new AlertTypes.RuleRequest(row.hostId(),row.agentId(),row.name(),row.metric(),dimensions(row.dimensions()),
                row.triggerOperator(),row.triggerThreshold(),row.recoveryOperator(),row.recoveryThreshold(),row.severity(),row.enabled(),row.version());
        return new AlertTypes.Rule(row.id(),configuration,row.createdAt(),row.updatedAt());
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
        try { return json.writeValueAsString(new TreeMap<>(dimensions)); }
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
