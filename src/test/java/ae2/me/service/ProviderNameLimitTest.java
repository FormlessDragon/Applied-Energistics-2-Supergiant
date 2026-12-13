package ae2.me.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProviderNameLimitTest {
    @Test
    void truncationKeepsWholeSurrogatePairs() {
        var prefix = "铜".repeat(254);
        assertEquals(prefix + "🔧", ActivePatternProviderDirectory.limitProviderName(prefix + "🔧X", 1));
        assertEquals(prefix + "X", ActivePatternProviderDirectory.limitProviderName(prefix + "X🔧", 1));
    }
}
