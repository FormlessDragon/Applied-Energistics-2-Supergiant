package ae2.container.me.starmap;

import ae2.api.stacks.AEItemKey;
import ae2.util.inv.AppEngInternalInventory;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StarmapTransfersTest {
    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    @Test
    void emptyExtractionAfterMutationRestoresTheOriginalCopies() {
        var source = new AppEngInternalInventory(1) {
            @Override
            public ItemStack extractItem(int slot, int amount, boolean simulate) {
                var result = super.extractItem(slot, amount, simulate);
                return simulate ? result : ItemStack.EMPTY;
            }
        };
        source.setItemDirect(0, new ItemStack(Items.PAPER, 3));
        var backpack = new AppEngInternalInventory(1);
        var key = AEItemKey.of(Items.PAPER);

        assertEquals(0, StarmapTransfers.extractSlot(source, 0, key, backpack));
        assertEquals(3, source.getStackInSlot(0).getCount());
        assertTrue(key.matches(source.getStackInSlot(0)));
        assertTrue(backpack.isEmpty());
    }
}
