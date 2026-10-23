package io.lisops.foundation.http;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@Profile("foundation-test")
@RestController
public class FoundationTestController {
    @PostMapping("/foundation/http/validate")
    public ApiResponse<ValidatedPayload> validate(@Valid @RequestBody ValidatedPayload payload) {
        return ApiResponse.success(payload);
    }

    @PostMapping("/foundation/http/conflict")
    public void conflict() {
        throw new ApiException("CONFLICT", "数据版本冲突", HttpStatus.CONFLICT);
    }

    @PostMapping("/foundation/http/failure")
    public void failure() {
        throw new IllegalStateException("SELECT synthetic_sql; password=synthetic_secret; third_party_token");
    }

    public record ValidatedPayload(@NotBlank @Size(max = 32) String label) {}
}
