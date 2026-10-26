package io.lisops.foundation.integration;

import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 仅供基础测试的 Redis 文档、哈希和环境隔离联调入口。 */
@RestController
@Profile("foundation-test")
@ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
@RequestMapping("/internal/foundation/redis")
public class RedisFixtureController {
    private final NamespacedRedis redis;
    private final String secondaryEnvironment;

    /** 绑定主环境缓存，并为隔离测试派生不同的次环境标识。 */
    public RedisFixtureController(NamespacedRedis redis, RuntimeProperties runtime) {
        this.redis = redis;
        secondaryEnvironment = runtime.environment() + "-other";
    }

    /** 写入带存活期的严格文档后立即读回。 */
    @PostMapping
    public ApiResponse<RedisDocument> document(@Valid @RequestBody RedisFixture fixture) {
        redis.putDocument(fixture.key(), new RedisDocument(fixture.text(), 1), Duration.ofSeconds(fixture.ttlSeconds()));
        return ApiResponse.success(redis.getDocument(fixture.key()));
    }

    /** 原子写入固定格式哈希后立即读回。 */
    @PostMapping("/hash")
    public ApiResponse<RedisDocument> hash(@Valid @RequestBody RedisFixture fixture) {
        redis.putHash(fixture.key(), new RedisDocument(fixture.text(), 1), Duration.ofSeconds(fixture.ttlSeconds()));
        return ApiResponse.success(redis.getHash(fixture.key()));
    }

    /** 按指定受支持结构读取缓存，缺失内容保留为空值。 */
    @PostMapping("/read")
    public ApiResponse<RedisDocument> read(@Valid @RequestBody ReadFixture fixture) {
        RedisDocument document = switch (fixture.structure()) {
            case DOCUMENT -> redis.getDocument(fixture.key());
            case HASH -> redis.getHash(fixture.key());
        };
        return ApiResponse.success(document);
    }

    /** 要求两个不同测试文本，用独立环境客户端验证同名逻辑键隔离。 */
    @PostMapping("/isolation")
    public ApiResponse<IsolationResult> isolation(@Valid @RequestBody IsolationFixture fixture) {
        if (fixture.primaryText().equals(fixture.secondaryText()))
            throw new IllegalArgumentException("isolation fixture requires distinct documents");
        try (NamespacedRedis secondary = redis.forEnvironment(secondaryEnvironment)) {
            return ApiResponse.success(compareNamespaces(secondary, fixture));
        }
    }

    /** 分别写入两个环境并读取比较，始终清理两侧夹具键。 */
    private IsolationResult compareNamespaces(NamespacedRedis secondary, IsolationFixture fixture) {
        Duration ttl = Duration.ofSeconds(fixture.ttlSeconds());
        try {
            redis.putDocument(fixture.key(), new RedisDocument(fixture.primaryText(), 1), ttl);
            secondary.putDocument(fixture.key(), new RedisDocument(fixture.secondaryText(), 1), ttl);
            return new IsolationResult(redis.getDocument(fixture.key()), secondary.getDocument(fixture.key()));
        } finally {
            try { redis.delete(fixture.key()); } finally { secondary.delete(fixture.key()); }
        }
    }

    /** Redis 夹具允许读取的固定结构种类。 */
    public enum Structure { DOCUMENT, HASH }
    /** 写入缓存夹具的逻辑键、文本与一秒到一天的存活期。 */
    public record RedisFixture(@NotBlank @Size(max = 128) String key, @NotNull @Size(max = 8192) String text,
                               @Min(1) @Max(86400) int ttlSeconds) {}
    /** 缓存读取夹具，只允许指定文档或哈希结构。 */
    public record ReadFixture(@NotBlank @Size(max = 128) String key, @NotNull Structure structure) {}
    /** 同一逻辑键在两个环境下使用的独立文本及过期配置。 */
    public record IsolationFixture(@NotBlank @Size(max = 128) String key,
                                   @NotNull @Size(max = 8192) String primaryText,
                                   @NotNull @Size(max = 8192) String secondaryText,
                                   @Min(1) @Max(86400) int ttlSeconds) {}
    /** 环境隔离验证读回的主环境与次环境文档。 */
    public record IsolationResult(RedisDocument primary, RedisDocument secondary) {}
}
