package ae2.tile.storage;

import ae2.api.storage.StorageCells;
import ae2.core.definitions.AEItems;
import ae2.me.cells.BasicCellHandler;
import ae2.util.HeightTestWorld;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumFacing;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IOPortAutomationTest {
    @Test
    void sidedAndUnsidedAutomationOnlyInsertsRegisteredCellsIntoInputs() throws Exception {
        try (var ignored = HeightTestWorld.bootstrap()) {
            var item = AEItems.ITEM_CELL_1K.stack();
            var fluid = AEItems.FLUID_CELL_1K.stack();
            var registry = StorageCells.class.getDeclaredField("handlers");
            registry.setAccessible(true);
            var handlers = (List<?>) registry.get(null);
            boolean register = !handlers.contains(BasicCellHandler.INSTANCE);
            if (register) StorageCells.addCellHandler(BasicCellHandler.INSTANCE);
            try {
                var port = new TileIOPort();
                for (var side : new EnumFacing[]{EnumFacing.UP, EnumFacing.DOWN, null}) {
                    var input = port.getExposedItemHandler(side);
                    assertFalse(input.insertItem(0, new ItemStack(Items.APPLE), false).isEmpty());
                    assertTrue(input.insertItem(0, item, true).isEmpty());
                    assertTrue(input.insertItem(0, fluid, true).isEmpty());
                }
                var all = port.getExposedItemHandler(null);
                assertTrue(all.insertItem(0, item, false).isEmpty());
                assertTrue(all.extractItem(0, 1, false).isEmpty());
                assertFalse(all.insertItem(6, item, true).isEmpty());
                assertFalse(port.getExposedItemHandler(EnumFacing.NORTH).insertItem(0, item, true).isEmpty());
                port.getInternalInventory().setItemDirect(6, fluid);
                assertFalse(all.extractItem(6, 1, false).isEmpty());
            } finally {
                if (register) handlers.remove(BasicCellHandler.INSTANCE);
            }
        }
    }
}
