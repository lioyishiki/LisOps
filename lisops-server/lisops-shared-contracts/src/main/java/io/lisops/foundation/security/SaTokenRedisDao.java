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

@Component
@ConditionalOnExpression("'${lisops.role}' == 'control-plane' or '${lisops.role}' == 'api-gateway'")
public class SaTokenRedisDao implements SaTokenDao {
    private static final DefaultRedisScript<Long> UPDATE = new DefaultRedisScript<>(
            "if redis.call('EXISTS',KEYS[1])==1 then redis.call('SET',KEYS[1],ARGV[1],'KEEPTTL'); return 1 end; return 0", Long.class);
    private final SecurityRedis redis;
    private final ObjectMapper json;

    public SaTokenRedisDao(SecurityRedis redis, ObjectMapper json) { this.redis = redis; this.json = json; }
    private String key(String saKey) { return "sa:" + SecuritySecrets.sha256(saKey); }
    @Override public String get(String key) { return redis.get(key(key)); }
    @Override public void set(String key, String content, long timeout) { redis.put(key(key), content, bounded(timeout)); }
    @Override public void update(String key, String content) { redis.eval(UPDATE, List.of(key(key)), content); }
    @Override public void delete(String key) { redis.delete(key(key)); }
    @Override public long getTimeout(String key) { return redis.ttl(key(key)); }
    @Override public void updateTimeout(String key, long timeout) { redis.expire(key(key), bounded(timeout)); }
    @Override public Object getObject(String key) { return getObject(key, SaSession.class); }
    @Override public <T> T getObject(String key, Class<T> type) {
        String encoded = get(key);
        if (encoded == null) return null;
        try { return json.readValue(encoded, type); }
        catch (JsonProcessingException invalid) { throw corrupt(); }
    }
    @Override public void setObject(String key, Object content, long timeout) { set(key, encode(content), timeout); }
    @Override public void updateObject(String key, Object content) { update(key, encode(content)); }
    @Override public void deleteObject(String key) { delete(key); }
    @Override public long getObjectTimeout(String key) { return getTimeout(key); }
    @Override public void updateObjectTimeout(String key, long timeout) { updateTimeout(key, timeout); }
    @Override public SaSession getSession(String key) { return getObject(key, SaSession.class); }
    @Override public void setSession(SaSession session, long timeout) { setObject(session.getId(), session, timeout); }
    @Override public void updateSession(SaSession session) { updateObject(session.getId(), session); }
    @Override public void deleteSession(String key) { delete(key); }
    @Override public long getSessionTimeout(String key) { return getTimeout(key); }
    @Override public void updateSessionTimeout(String key, long timeout) { updateTimeout(key, timeout); }

    @Override public List<String> searchData(String prefix, String keyword, int start, int size, boolean ascending) {
        // Digest-only storage deliberately narrows token enumeration; revisit if Sa-Token adds an opaque-key search API.
        throw new SaTokenException("Token enumeration is unavailable for digest-only session keys");
    }

    private String encode(Object content) {
        try { return json.writeValueAsString(content); }
        catch (JsonProcessingException invalid) { throw corrupt(); }
    }
    private static long bounded(long timeout) {
        if (timeout <= 0 || timeout > 28800) throw new IllegalArgumentException("Sa-Token TTL outside session policy");
        return timeout;
    }
    private static ApiException corrupt() { return new ApiException("AUTH_UNAVAILABLE", "身份服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE); }
}
