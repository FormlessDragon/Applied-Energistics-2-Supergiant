package ae2.core.network.clientbound;

import ae2.container.me.patternencode.ProviderDirectoryPage;
import ae2.container.me.patternencode.ProviderPageLimits;
import ae2.text.TextComponentItemStack;
import io.netty.buffer.Unpooled;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextComponentTranslation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProviderDirectoryPagePacketTest {
    @Test
    void directoryRetainsProviderAndRecipeOrderWithMultibyteNames() {
        Bootstrap.register();
        var first = new ProviderDirectoryPage.Entry(7, null, new TextComponentString("铜".repeat(256)), true, 1, 4,
            List.of("mod:z", "mod:a"), true, false, 0, 0L, -1);
        var second = new ProviderDirectoryPage.Entry(2, null, new TextComponentTranslation("test.machine", "🔧"),
            false, 0, 0, List.of(), false,
            true, 3, 123L, 1);
        var third = new ProviderDirectoryPage.Entry(9, null, TextComponentItemStack.of(new ItemStack(Items.STICK)),
            false, 1, 0, List.of(), false, false, 0, 0L, -1);
        var page = new ProviderDirectoryPage(1, 2, 3, 0, 3, List.of(first, second, third));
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
