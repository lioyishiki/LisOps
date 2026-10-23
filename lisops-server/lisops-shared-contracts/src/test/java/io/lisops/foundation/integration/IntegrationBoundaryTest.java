package io.lisops.foundation.integration;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import org.junit.jupiter.api.Test;

class IntegrationBoundaryTest {
    @Test void objectPathsRejectTraversalBeforeAnyNetworkRequest() {
        for (String forbidden : new String[]{"", "/absolute", "../secret", "a/../b", "a/./b", "a//b",
                "a/", "a\\b", "%2e%2e/secret", "C:secret", "a\nheader"})
            assertThrows(IllegalArgumentException.class, () -> ObjectStorage.objectPath(forbidden));
        assertThrows(IllegalArgumentException.class, () -> ObjectStorage.objectPath(null));
        assertDoesNotThrow(() -> ObjectStorage.objectPath("synthetic/fixture-01.bin"));
    }
}
