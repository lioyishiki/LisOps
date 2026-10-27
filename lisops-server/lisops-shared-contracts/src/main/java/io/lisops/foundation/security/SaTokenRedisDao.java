package io.lisops.foundation.security;

import cn.dev33.satoken.dao.SaTokenDao;
import cn.dev33.satoken.session.SaSession;
import cn.dev33.satoken.exception.SaTokenException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.ApiException;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 把 Sa-Token 存储委托给环境隔离 Redis，以摘要键和有界 TTL 避免令牌泄露及无期限会话。 */
@Component
@ConditionalOnExpression("'${lisops.role}' == 'control-plane' or '${lisops.role}' == 'api-gateway'")
public class SaTokenRedisDao implements SaTokenDao {
    private static final DefaultRedisScript<Long> UPDATE = new DefaultRedisScript<>(
            "if redis.call('EXISTS',KEYS[1])==1 then redis.call('SET',KEYS[1],ARGV[1],'KEEPTTL'); return 1 end; return 0", Long.class);
    private final SecurityRedis redis;
    private final ObjectMapper json;

    /**
     * 绑定环境隔离 Redis 和 JSON 编码器，作为 Sa-Token 的共享持久化实现。
     *
     * @param redis 共享认证状态的环境隔离 Redis 客户端
     * @param json 项目使用的 JSON 编码器；严格边界按需复制配置
     */
    public SaTokenRedisDao(SecurityRedis redis, ObjectMapper json) { this.redis = redis; this.json = json; }
    /**
     * 将框架逻辑键摘要化后加 Sa-Token 前缀，不保存可枚举的原始令牌键。
     *
     * @param saKey Sa-Token 框架生成的原始逻辑键，仅以摘要形式持久化
     * @return sa: 前缀与框架原始键摘要构成的逻辑键
     */
    private String key(String saKey) { return "sa:" + SecuritySecrets.sha256(saKey); }
    /**
     * 读取摘要键对应的框架字符串状态，缺失时返回空值。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     * @return 指定框架状态字符串，键缺失时为 null
     */
    @Override public String get(String key) { return redis.get(key(key)); }
    /**
     * 按会话策略限定 TTL 后写入字符串状态。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     * @param content Sa-Token 框架保存的字符串状态
     * @param timeout 框架记录存活秒数，限定为 1 到 28800
     */
    @Override public void set(String key, String content, long timeout) { redis.put(key(key), content, bounded(timeout)); }
    /**
     * 仅更新已经存在的状态并保留原 TTL，防止更新操作重建已撤销状态。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     * @param content Sa-Token 框架保存的字符串状态
     */
    @Override public void update(String key, String content) { redis.eval(UPDATE, List.of(key(key)), content); }
    /**
     * 删除框架状态的摘要键。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     */
    @Override public void delete(String key) { redis.delete(key(key)); }
    /**
     * 读取框架状态剩余存活秒数，保留 Redis 的缺失状态语义。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     * @return Redis 剩余 TTL 秒数；不存在为 -2，无期限为 -1
     */
    @Override public long getTimeout(String key) { return redis.ttl(key(key)); }
    /**
     * 按平台会话期限策略更新剩余 TTL。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     * @param timeout 框架记录存活秒数，限定为 1 到 28800
     */
    @Override public void updateTimeout(String key, long timeout) { redis.expire(key(key), bounded(timeout)); }
    /**
     * 以声明类型解码框架对象；缺省类型为 SaSession，损坏 JSON 明确报错。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     * @return 按 SaSession 类型解码的对象；键缺失或内容为 JSON null 时为 null
     * @throws ApiException 已有记录不能解码为调用方声明的对象类型
     */
    @Override public Object getObject(String key) { return getObject(key, SaSession.class); }
    /**
     * 以声明类型解码框架对象；缺省类型为 SaSession，损坏 JSON 明确报错。
     *
     * @param <T> 由调用方明确指定而非由缓存正文选择的解码类型
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     * @param type 允许 JSON 解码为的明确 Java 类型，禁止从缓存内容选择任意类型
     * @return 按调用方声明类型解码的对象；键缺失或内容为 JSON null 时为 null
     * @throws ApiException 已有记录不能解码为调用方声明的对象类型
     */
    @Override public <T> T getObject(String key, Class<T> type) {
        String encoded = get(key);
        if (encoded == null) return null;
        try { return json.readValue(encoded, type); }
        catch (JsonProcessingException invalid) { throw corrupt(); }
    }
    /**
     * 把对象编码为 JSON，再按限定 TTL 保存。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     * @param content 由框架调用方确定类型并编码为 JSON 的状态对象
     * @param timeout 框架记录存活秒数，限定为 1 到 28800
     */
    @Override public void setObject(String key, Object content, long timeout) { set(key, encode(content), timeout); }
    /**
     * 编码对象并更新已有状态，保留过期时间。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     * @param content 由框架调用方确定类型并编码为 JSON 的状态对象
     */
    @Override public void updateObject(String key, Object content) { update(key, encode(content)); }
    /**
     * 删除指定对象状态，复用摘要键删除边界。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     */
    @Override public void deleteObject(String key) { delete(key); }
    /**
     * 读取对象状态剩余 TTL。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     * @return 对象键剩余 TTL 秒数；不存在为 -2，无期限为 -1
     */
    @Override public long getObjectTimeout(String key) { return getTimeout(key); }
    /**
     * 更新对象 TTL，仍受平台会话上限约束。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     * @param timeout 框架记录存活秒数，限定为 1 到 28800
     */
    @Override public void updateObjectTimeout(String key, long timeout) { updateTimeout(key, timeout); }
    /**
     * 以固定 SaSession 类型读取会话对象。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     * @return 指定 SaSession；键不存在时为 null
     */
    @Override public SaSession getSession(String key) { return getObject(key, SaSession.class); }
    /**
     * 按会话自身标识保存框架会话对象。
     *
     * @param session 待存储或更新的 Sa-Token 会话对象
     * @param timeout 框架记录存活秒数，限定为 1 到 28800
     */
    @Override public void setSession(SaSession session, long timeout) { setObject(session.getId(), session, timeout); }
    /**
     * 更新已有会话对象而不延长原存活期。
     *
     * @param session 待存储或更新的 Sa-Token 会话对象
     */
    @Override public void updateSession(SaSession session) { updateObject(session.getId(), session); }
    /**
     * 删除指定框架会话对象。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     */
    @Override public void deleteSession(String key) { delete(key); }
    /**
     * 取得框架会话剩余存活秒数。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     * @return 会话键剩余 TTL 秒数；不存在为 -2，无期限为 -1
     */
    @Override public long getSessionTimeout(String key) { return getTimeout(key); }
    /**
     * 按平台策略更新框架会话期限。
     *
     * @param key 框架原始逻辑键，持久化前会转换为摘要键
     * @param timeout 框架记录存活秒数，限定为 1 到 28800
     */
    @Override public void updateSessionTimeout(String key, long timeout) { updateTimeout(key, timeout); }

    /**
     * 明确禁止令牌枚举，因为摘要键无法安全支持框架的原始键搜索语义。
     *
     * @param prefix 框架请求的搜索前缀；摘要键实现不支持枚举
     * @param keyword 框架请求的搜索关键字；摘要键实现不支持枚举
     * @param start 框架请求的枚举起始位置；摘要键实现不支持枚举
     * @param size 框架请求的结果数量；摘要键实现始终拒绝该操作
     * @param ascending 框架请求的搜索排序方向；摘要键实现不支持枚举
     * @return 本实现不会正常返回结果，摘要键枚举始终抛出 SaTokenException
     * @throws SaTokenException 始终拒绝枚举不可逆摘要化的令牌键
     */
    @Override public List<String> searchData(String prefix, String keyword, int start, int size, boolean ascending) {
        // 摘要键存储有意禁止令牌枚举；若 Sa-Token 提供不透明键搜索接口，再评估受控支持。
        throw new SaTokenException("Token enumeration is unavailable for digest-only session keys");
    }

    /**
     * 序列化框架对象，失败时映射为安全的身份服务错误。
     *
     * @param content 仅由框架调用方提供的明确对象类型，不从缓存数据选择类型
     * @return 由框架确定类型的对象 JSON 文本，原始对象为 null 时编码为 JSON null
     * @throws ApiException 框架对象无法按固定 JSON 编码器序列化
     */
    private String encode(Object content) {
        try { return json.writeValueAsString(content); }
        catch (JsonProcessingException invalid) { throw corrupt(); }
    }
    /**
     * 只允许大于零且不超过八小时的框架存活期，拒绝无限期会话。
     *
     * @param timeout 允许的框架存活秒数，必须大于零且不超过 28800
     * @return 已经验证大于零且不超过 28800 的原始存活秒数
     * @throws IllegalArgumentException 框架存活秒数非正或超过八小时
     */
    private static long bounded(long timeout) {
        if (timeout <= 0 || timeout > 28800) throw new IllegalArgumentException("Sa-Token TTL outside session policy");
        return timeout;
    }
    /**
     * 生成统一身份存储错误，不公开损坏内容或序列化细节。
     *
     * @return 固定 AUTH_UNAVAILABLE 身份存储错误，尚未抛出
     */
    private static ApiException corrupt() { return new ApiException("AUTH_UNAVAILABLE", "身份服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE); }
}
