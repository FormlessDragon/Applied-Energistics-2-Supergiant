package ae2.core.network.clientbound;

import ae2.container.me.patternencode.ProviderDirectoryPage;
import ae2.container.me.patternencode.ProviderPageLimits;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProviderDirectoryPagePacketTest {
    @Test
    void directoryRetainsProviderAndRecipeOrderWithMultibyteNames() {
        var first = new ProviderDirectoryPage.Entry(7, null, "铜".repeat(256), 1, 4,
            List.of("mod:z", "mod:a"), true, false, 0, 0L, -1);
        var second = new ProviderDirectoryPage.Entry(2, null, "🔧", 0, 0, List.of(), false,
            true, 3, 123L, 1);
        var page = new ProviderDirectoryPage(1, 2, 3, 0, 2, List.of(first, second));
        var data = Unpooled.buffer();
        try {
            new ProviderDirectoryPagePacket(page).write(data);
            var decoded = new ProviderDirectoryPagePacket();
            decoded.read(data);
            assertEquals(page, decoded.page());
            assertEquals(0, data.readableBytes());
        } finally {
            data.release();
        }
    }

    @Test
    void tighterByteBudgetStillValidatesUtf8() {
        assertEquals("铜", ProviderPageLimits.requireBoundedText("name", "铜", 2, 3));
        assertThrows(IllegalArgumentException.class,
            () -> ProviderPageLimits.requireBoundedText("name", "铜", 2, 2));
        assertThrows(IllegalArgumentException.class,
            () -> ProviderPageLimits.requireBoundedText("name", "🔧", 2, 3));
    }
}
