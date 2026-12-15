package ae2.integration.modules.itemlists.transfer;

import ae2.api.integrations.recipetransfer.RecipeTransferContext;
import ae2.api.stacks.AEItemKey;
import ae2.util.inv.PlayerInternalInventory;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InternalInventoryRecipeTransferSourceTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        Bootstrap.register();
    }

    @ParameterizedTest
    @CsvSource({"10,64,64,15", "64,64,10,15", "8,64,0,8", "1,8,9,2"})
    void maximumTransferFillsNineEqualSlotsAcrossStacks(int first, int second, int third, int sets) {
        var inventory = new InventoryPlayer(null);
        inventory.mainInventory.set(0, new ItemStack(Items.IRON_NUGGET, first));
        inventory.mainInventory.set(9, new ItemStack(Items.IRON_NUGGET, second));
        inventory.mainInventory.set(35, new ItemStack(Items.IRON_NUGGET, third));
        var key = AEItemKey.of(Items.IRON_NUGGET);
        var source = new CompositeRecipeTransferSource(List.of(new InternalInventoryRecipeTransferSource(
            new PlayerInternalInventory(inventory), slot -> true)));
        var grid = new int[9];
        var inputs = new ObjectArrayList<RecipeTransferExecutor.Input>(9);
        for (int slot = 0; slot < 9; slot++) {
            int index = slot;
            inputs.add(new RecipeTransferExecutor.Input(slot, key, 1, 64, stack -> {
                grid[index] += stack.getCount();
                return InsertionReceipt.accepted(stack);
            }));
        }

        var result = RecipeTransferExecutor.execute(new RecipeTransferContext(source),
            new RecipeTransferExecutor.Request(inputs, true, false, true, null), null);

        for (int amount : grid) assertEquals(sets, amount);
        assertEquals(sets * 9, result.movedAmount());
        assertEquals(first + second + third - sets * 9, source.available(key));
        assertTrue(result.complete());
    }

    @Test
    void extractionSkipsLockedSlotsAndOtherNbtAndRefundsOnlyRejectedItems() {
        var inventory = new InventoryPlayer(null);
        inventory.mainInventory.set(0, new ItemStack(Items.IRON_NUGGET, 2));
        inventory.mainInventory.set(1, new ItemStack(Items.IRON_NUGGET, 20));
        inventory.mainInventory.set(2, new ItemStack(Items.IRON_NUGGET, 10).setStackDisplayName("reserved"));
        inventory.mainInventory.set(3, new ItemStack(Items.IRON_NUGGET, 5));
        var key = AEItemKey.of(Items.IRON_NUGGET);
        var source = new InternalInventoryRecipeTransferSource(new PlayerInternalInventory(inventory), slot -> slot != 1);

        assertEquals(7, source.available(key));
        var stack = source.extract(key, 12);
        assertEquals(7, stack.getCount());
        assertEquals(0, source.available(key));
        assertTrue(source.refund(stack.splitStack(4)).isEmpty());
        assertEquals(4, source.available(key));
        assertEquals(20, inventory.mainInventory.get(1).getCount());
        assertEquals(10, inventory.mainInventory.get(2).getCount());
    }
}
