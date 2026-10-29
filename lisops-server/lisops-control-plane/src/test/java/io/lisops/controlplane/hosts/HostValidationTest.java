package io.lisops.controlplane.hosts;

import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.controlplane.hosts.validation.HostValidation;
import io.lisops.foundation.http.ApiException;
import jakarta.validation.Validation;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证字面地址、分页排序和批量输入的明确有效与无效边界。 */
class HostValidationTest {
    /**
     * 验证合法 IPv4、IPv6 和主机名仅按字面格式被接受。
     *
     * @param address 待验证或持久化的主机字面地址，不进行网络解析
     */
    @ParameterizedTest
    @ValueSource(strings = {"192.0.2.1", "0.0.0.0", "255.255.255.255", "::", "::1", "2001:db8::1",
            "2001:db8:1:2:3:4:5:6", "::ffff:192.0.2.1", "host-01.example.test", "localhost", "host.example.test."})
    void acceptsLiteralAddressesAndHostnamesWithoutResolution(String address) {
        assertThatCode(() -> HostValidation.address(address)).doesNotThrowAnyException();
    }

    /**
     * 验证畸形地址、URL、端口和非法标签统一返回参数错误。
     *
     * @param address 待验证或持久化的主机字面地址，不进行网络解析
     */
    @ParameterizedTest
    @ValueSource(strings = {"", " ", "999.1.2.3", "192.0.2", "192.0.2.01", "192.0.2.1.", "-host.test",
            "host-.test", "bad..test", "https://example.test", "example.test:22", "[::1]", "fe80::1%eth0",
            "2001:::1", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7:8:9", "1:2:3:4:5:6:7:8::", "::1::2", "::ffff:999.1.2.3"})
    void rejectsMalformedAddresses(String address) {
        assertThatThrownBy(() -> HostValidation.address(address)).isInstanceOfSatisfying(ApiException.class,
                failure -> assertThat(failure.status()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    /**
     * 验证完整、压缩及合法 IPv4 尾部的 IPv6 输入。
     *
     * @param address 待验证或持久化的主机字面地址，不进行网络解析
     */
    @ParameterizedTest
    @ValueSource(strings = {"::", "::1", "1::", "1::2", "1:2:3:4:5:6:7::", "::1:2:3:4:5:6:7",
            "1:2:3:4:5:6:7:8", "FFFF:0:a:B:00:000:0000:1234", "::ffff:192.0.2.1",
            "::192.0.2.1", "1:2:3:4:5:6:192.0.2.1", "1:2:3:4:5::192.0.2.1"})
    void acceptsCompleteAndCompressedIpv6WithAnOptionalIpv4Tail(String address) {
        assertThatCode(() -> HostValidation.address(address)).doesNotThrowAnyException();
    }

    /**
     * 验证孤立冒号、重复压缩、超量分段和非法 IPv4 尾部均拒绝。
     *
     * @param address 待验证或持久化的主机字面地址，不进行网络解析
     */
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

    /** 验证单标签六十三字符允许、六十四字符拒绝的精确边界。 */
    @Test
    void hostnameLabelLengthHasAnExplicitBoundary() {
        assertThatCode(() -> HostValidation.address("a".repeat(63) + ".test")).doesNotThrowAnyException();
        assertThatThrownBy(() -> HostValidation.address("a".repeat(64) + ".test")).isInstanceOf(ApiException.class);
    }

    /** 验证只接受白名单排序，并始终附加稳定 EntityId 次排序。 */
    @Test
    void sortingIsAllowlistedAndAlwaysIncludesStableUuidTieBreaker() {
        assertThat(HostValidation.sort(filter(1, 2, "name", "asc"))).isEqualTo("h.name asc, h.id asc");
        assertThat(HostValidation.sort(filter(1, 2, "createdAt", "desc"))).isEqualTo("h.created_at desc, h.id desc");
        assertThatThrownBy(() -> HostValidation.sort(filter(1, 2, "name; DROP TABLE hosts", "asc")))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> HostValidation.sort(filter(1, 2, "name", "asc;--"))).isInstanceOf(ApiException.class);
    }

    /** 验证零页码、零数量、超量及可能溢出的分页参数被拒绝。 */
    @Test
    void paginationRejectsZeroAndOversizeWithoutOverflow() {
        assertThatThrownBy(() -> HostValidation.sort(filter(0, 20, "name", "asc"))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> HostValidation.sort(filter(1, 0, "name", "asc"))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> HostValidation.sort(filter(1, 101, "name", "asc"))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> HostValidation.sort(filter(Long.MAX_VALUE, 100, "name", "asc"))).isInstanceOf(ApiException.class);
    }

    /** 验证 Bean Validation 拒绝空批量成员与负版本号。 */
    @Test
    void batchRejectsNullMembersAndNegativeVersionsAtTheBoundary() {
        try (var validators = Validation.buildDefaultValidatorFactory()) {
            var validator = validators.getValidator();
            assertThat(validator.validate(new HostTypes.BatchGroup(Arrays.asList((HostTypes.HostVersion) null), null))).isNotEmpty();
            assertThat(validator.validate(new HostTypes.BatchGroup(
                    Arrays.asList(new HostTypes.HostVersion(nextId(), -1L)), null))).isNotEmpty();
        }
    }

    /**
     * 构造不含可选筛选条件的分页排序测试请求。
     *
     * @param page 从 1 开始的请求页码
     * @param size 每页记录数，业务查询上限为 100
     * @param sort 客户端排序字段，只会映射到已知白名单列
     * @param order asc 或 desc 排序方向，查询前统一校验
     * @return 已冻结的主机分页、排序与组合过滤条件
     */
    private static HostTypes.HostFilter filter(long page, int size, String sort, String order) {
        return new HostTypes.HostFilter(page, size, sort, order, null, null, null);
    }
}
