package io.lisops.controlplane.hosts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.lisops.foundation.http.ApiException;
import jakarta.validation.Validation;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

class HostValidationTest {
    @ParameterizedTest
    @ValueSource(strings = {"192.0.2.1", "0.0.0.0", "255.255.255.255", "::", "::1", "2001:db8::1",
            "2001:db8:1:2:3:4:5:6", "::ffff:192.0.2.1", "host-01.example.test", "localhost", "host.example.test."})
    void acceptsLiteralAddressesAndHostnamesWithoutResolution(String address) {
        assertThatCode(() -> HostValidation.address(address)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "999.1.2.3", "192.0.2", "192.0.2.01", "192.0.2.1.", "-host.test",
            "host-.test", "bad..test", "https://example.test", "example.test:22", "[::1]", "fe80::1%eth0",
            "2001:::1", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7:8:9", "1:2:3:4:5:6:7:8::", "::1::2", "::ffff:999.1.2.3"})
    void rejectsMalformedAddresses(String address) {
        assertThatThrownBy(() -> HostValidation.address(address)).isInstanceOfSatisfying(ApiException.class,
                failure -> assertThat(failure.status()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @ParameterizedTest
    @ValueSource(strings = {"::", "::1", "1::", "1::2", "1:2:3:4:5:6:7::", "::1:2:3:4:5:6:7",
            "1:2:3:4:5:6:7:8", "FFFF:0:a:B:00:000:0000:1234", "::ffff:192.0.2.1",
            "::192.0.2.1", "1:2:3:4:5:6:192.0.2.1", "1:2:3:4:5::192.0.2.1"})
    void acceptsCompleteAndCompressedIpv6WithAnOptionalIpv4Tail(String address) {
        assertThatCode(() -> HostValidation.address(address)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {":", ":1::2", "1::2:", ":1::", "::1:", ":1:2:3:4:5:6:7", "1:2:3:4:5:6:7:",
            "1::2::3", ":::1", "1:::2", "1:::", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7:8:9",
            "1:2:3:4:5:6:7:8::", "::1:2:3:4:5:6:7:8", "1:2:3:4:5:6::7:8", "12345::1",
            "::ffff:192.0.2.256", "::ffff:192.0.2.01", "::ffff:192.0.2", "192.0.2.1::",
            "1:192.0.2.1::2", "1:2:3:4:5:192.0.2.1", "1:2:3:4:5:6:7:192.0.2.1",
            "1:2:3:4:5:6::192.0.2.1", ":1::192.0.2.1", "::192.0.2.1:"})
    void rejectsUnmatchedColonsAndInvalidIpv6ExpansionOrIpv4Tail(String address) {
        assertThatThrownBy(() -> HostValidation.address(address)).isInstanceOfSatisfying(ApiException.class,
                failure -> assertThat(failure.status()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void hostnameLabelLengthHasAnExplicitBoundary() {
        assertThatCode(() -> HostValidation.address("a".repeat(63) + ".test")).doesNotThrowAnyException();
        assertThatThrownBy(() -> HostValidation.address("a".repeat(64) + ".test")).isInstanceOf(ApiException.class);
    }

    @Test
    void sortingIsAllowlistedAndAlwaysIncludesStableUuidTieBreaker() {
        assertThat(HostValidation.sort(filter(1, 2, "name", "asc"))).isEqualTo("h.name asc, h.id asc");
        assertThat(HostValidation.sort(filter(1, 2, "createdAt", "desc"))).isEqualTo("h.created_at desc, h.id desc");
        assertThatThrownBy(() -> HostValidation.sort(filter(1, 2, "name; DROP TABLE hosts", "asc")))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> HostValidation.sort(filter(1, 2, "name", "asc;--"))).isInstanceOf(ApiException.class);
    }

    @Test
    void paginationRejectsZeroAndOversizeWithoutOverflow() {
        assertThatThrownBy(() -> HostValidation.sort(filter(0, 20, "name", "asc"))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> HostValidation.sort(filter(1, 0, "name", "asc"))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> HostValidation.sort(filter(1, 101, "name", "asc"))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> HostValidation.sort(filter(Long.MAX_VALUE, 100, "name", "asc"))).isInstanceOf(ApiException.class);
    }

    @Test
    void batchRejectsNullMembersAndNegativeVersionsAtTheBoundary() {
        try (var validators = Validation.buildDefaultValidatorFactory()) {
            var validator = validators.getValidator();
            assertThat(validator.validate(new HostTypes.BatchGroup(Arrays.asList((HostTypes.HostVersion) null), null))).isNotEmpty();
            assertThat(validator.validate(new HostTypes.BatchGroup(
                    Arrays.asList(new HostTypes.HostVersion(UUID.randomUUID(), -1L)), null))).isNotEmpty();
        }
    }

    private static HostTypes.HostFilter filter(long page, int size, String sort, String order) {
        return new HostTypes.HostFilter(page, size, sort, order, null, null, null);
    }
}
