package io.lisops.controlplane.infrastructure.storage;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import org.junit.jupiter.api.Test;

/** 验证对象路径在发起网络操作之前已受严格相对路径边界保护。 */
class IntegrationBoundaryTest {
    /** 覆盖空值、绝对路径、点段、编码和控制字符，合法相对路径应通过。 */
    @Test void objectPathsRejectTraversalBeforeAnyNetworkRequest() {
        for (String forbidden : new String[]{"", "/absolute", "../secret", "a/../b", "a/./b", "a//b",
                "a/", "a\\b", "%2e%2e/secret", "C:secret", "a\nheader"})
            assertThrows(IllegalArgumentException.class, () -> ObjectStorage.objectPath(forbidden));
        assertThrows(IllegalArgumentException.class, () -> ObjectStorage.objectPath(null));
        assertDoesNotThrow(() -> ObjectStorage.objectPath("synthetic/fixture-01.bin"));
    }
}
