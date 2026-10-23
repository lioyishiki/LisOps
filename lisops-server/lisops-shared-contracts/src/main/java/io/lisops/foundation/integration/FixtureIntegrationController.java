package io.lisops.foundation.integration;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.registry.ServiceRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("foundation-test")
@ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
@RequestMapping("/internal/foundation")
public class FixtureIntegrationController {
    private final ObjectStorage objects;
    private final TimeSeriesClient metrics;
    private final ServiceRegistry registry;

    public FixtureIntegrationController(ObjectStorage objects, TimeSeriesClient metrics, ServiceRegistry registry) {
        this.objects = objects;
        this.metrics = metrics;
        this.registry = registry;
    }

    public record ObjectFixture(@NotBlank @Size(max = 63) String bucket,
                                @NotBlank @Size(max = 512) String path,
                                @NotNull @Size(max = 65536) String text) {}
    @PostMapping("/object")
    public ApiResponse<?> object(@Valid @RequestBody ObjectFixture fixture) throws Exception {
        ObjectStorage.objectPath(fixture.path());
        objects.createBucket(fixture.bucket());
        byte[] original = fixture.text().getBytes(StandardCharsets.UTF_8);
        try {
            objects.put(fixture.bucket(), fixture.path(), original);
            byte[] downloaded = objects.get(fixture.bucket(), fixture.path());
            return ApiResponse.success(Map.of("sha256", HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(downloaded)), "length", downloaded.length));
        } finally {
            try { objects.deleteObject(fixture.bucket(), fixture.path()); }
            finally { objects.deleteBucket(fixture.bucket()); }
        }
    }

    public record MetricFixture(@NotBlank @Pattern(regexp = "[a-z0-9-]{1,40}") String environment, double measurement) {}
    @PostMapping("/metric")
    public ApiResponse<?> metric(@Valid @RequestBody MetricFixture fixture) throws Exception {
        metrics.writeSynthetic(fixture.environment(), fixture.measurement());
        return ApiResponse.success(metrics.query("lisops_foundation_fixture{environment=\"" + fixture.environment() + "\"}"));
    }

    @PostMapping("/discovery")
    public ApiResponse<?> discovery() throws Exception {
        var instances = registry.instances("control-plane").stream().map(instance -> instance.getMetadata()).toList();
        return ApiResponse.success(Map.of("instances", instances));
    }
}
