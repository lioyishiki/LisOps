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

@RestController
@Profile("foundation-test")
@ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
@RequestMapping("/internal/foundation/redis")
public class RedisFixtureController {
    private final NamespacedRedis redis;
    private final String secondaryEnvironment;

    public RedisFixtureController(NamespacedRedis redis, RuntimeProperties runtime) {
        this.redis = redis;
        secondaryEnvironment = runtime.environment() + "-other";
    }

    @PostMapping
    public ApiResponse<RedisDocument> document(@Valid @RequestBody RedisFixture fixture) {
        redis.putDocument(fixture.key(), new RedisDocument(fixture.text(), 1), Duration.ofSeconds(fixture.ttlSeconds()));
        return ApiResponse.success(redis.getDocument(fixture.key()));
    }

    @PostMapping("/hash")
    public ApiResponse<RedisDocument> hash(@Valid @RequestBody RedisFixture fixture) {
        redis.putHash(fixture.key(), new RedisDocument(fixture.text(), 1), Duration.ofSeconds(fixture.ttlSeconds()));
        return ApiResponse.success(redis.getHash(fixture.key()));
    }

    @PostMapping("/read")
    public ApiResponse<RedisDocument> read(@Valid @RequestBody ReadFixture fixture) {
        RedisDocument document = switch (fixture.structure()) {
            case DOCUMENT -> redis.getDocument(fixture.key());
            case HASH -> redis.getHash(fixture.key());
        };
        return ApiResponse.success(document);
    }

    @PostMapping("/isolation")
    public ApiResponse<IsolationResult> isolation(@Valid @RequestBody IsolationFixture fixture) {
        if (fixture.primaryText().equals(fixture.secondaryText()))
            throw new IllegalArgumentException("isolation fixture requires distinct documents");
        try (NamespacedRedis secondary = redis.forEnvironment(secondaryEnvironment)) {
            return ApiResponse.success(compareNamespaces(secondary, fixture));
        }
    }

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

    public enum Structure { DOCUMENT, HASH }
    public record RedisFixture(@NotBlank @Size(max = 128) String key, @NotNull @Size(max = 8192) String text,
                               @Min(1) @Max(86400) int ttlSeconds) {}
    public record ReadFixture(@NotBlank @Size(max = 128) String key, @NotNull Structure structure) {}
    public record IsolationFixture(@NotBlank @Size(max = 128) String key,
                                   @NotNull @Size(max = 8192) String primaryText,
                                   @NotNull @Size(max = 8192) String secondaryText,
                                   @Min(1) @Max(86400) int ttlSeconds) {}
    public record IsolationResult(RedisDocument primary, RedisDocument secondary) {}
}
