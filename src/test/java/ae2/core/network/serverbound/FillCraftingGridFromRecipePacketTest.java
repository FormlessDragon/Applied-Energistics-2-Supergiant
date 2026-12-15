package ae2.core.network.serverbound;

import ae2.api.inventories.InternalInventory;
import ae2.api.networking.IGridNode;
import ae2.api.networking.energy.IEnergySource;
import ae2.container.me.items.ContainerCraftingTerm;
import ae2.util.inv.AppEngInternalInventory;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FillCraftingGridFromRecipePacketTest {
    private EntityPlayerMP player;
    private Terminal terminal;
    private AppEngInternalInventory grid;

    @BeforeEach
    void setUp() throws Exception {
        Bootstrap.register();
        var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var unsafe = (Unsafe) field.get(null);
        player = (EntityPlayerMP) unsafe.allocateInstance(EntityPlayerMP.class);
        player.inventory = new InventoryPlayer(player);
        terminal = (Terminal) unsafe.allocateInstance(Terminal.class);
        grid = new AppEngInternalInventory(9);
        terminal.grid = grid;
        player.openContainer = terminal;
    }

    private void transfer(boolean craftMissing) {
        var templates = new ObjectArrayList<List<ItemStack>>(9);
        for (int i = 0; i < 9; i++) templates.add(List.of());
        templates.set(0, List.of(new ItemStack(Items.COAL)));
        templates.set(3, List.of(new ItemStack(Items.IRON_INGOT, 3)));
        templates.set(4, List.of(new ItemStack(Items.APPLE)));
        new FillCraftingGridFromRecipePacket(terminal.windowId, new ResourceLocation("test", "transfer"),
            templates, craftMissing, List.of(), List.of()).handleServer(player);
    }

    @Test
    void missingFirstIngredientDoesNotDiscardLaterGridAndPlayerMaterials() {
        grid.setItemDirect(8, new ItemStack(Items.APPLE));
        player.inventory.mainInventory.set(0, new ItemStack(Items.IRON_INGOT, 1));
        player.inventory.mainInventory.set(1, new ItemStack(Items.IRON_INGOT, 4));
        transfer(false);
        assertTrue(grid.getStackInSlot(0).isEmpty());
        assertEquals(3, grid.getStackInSlot(3).getCount());
        assertEquals(Items.APPLE, grid.getStackInSlot(4).getItem());
        assertTrue(grid.getStackInSlot(8).isEmpty());
        assertTrue(player.inventory.mainInventory.get(0).isEmpty());
        assertEquals(2, player.inventory.mainInventory.get(1).getCount());
        assertEquals(1, terminal.updates);
        assertEquals(0, terminal.recipeSelections);
    }

    @Test
    void noMatchingMaterialLeavesPreviousGridAndLockedSlotUntouched() {
        grid.setItemDirect(7, new ItemStack(Items.GOLD_INGOT, 2));
        player.inventory.mainInventory.set(2, new ItemStack(Items.APPLE));
        transfer(false);
        transfer(true);
        assertEquals(2, grid.getStackInSlot(7).getCount());
        assertEquals(1, player.inventory.mainInventory.get(2).getCount());
        assertEquals(0, terminal.updates);
        assertEquals(0, terminal.recipeSelections);
    }

    @Test
    void completedTransferSelectsRecipeAfterGridUpdate() {
        player.inventory.mainInventory.set(0, new ItemStack(Items.COAL));
        player.inventory.mainInventory.set(1, new ItemStack(Items.IRON_INGOT, 3));
        player.inventory.mainInventory.set(3, new ItemStack(Items.APPLE));
        transfer(false);
        assertEquals(1, terminal.updates);
        assertEquals(1, terminal.recipeSelections);
        assertEquals(Items.COAL, grid.getStackInSlot(0).getItem());
        assertEquals(3, grid.getStackInSlot(3).getCount());
        assertEquals(Items.APPLE, grid.getStackInSlot(4).getItem());
    }

    private static final class Terminal extends ContainerCraftingTerm {
        InternalInventory grid;
        int updates;
        int recipeSelections;

        private Terminal() {
            super(null, null);
        }

        @Override
        public IGridNode getGridNode() {
            return null;
        }

        @Override
        public IEnergySource getEnergySource() {
            return IEnergySource.empty();
        }

        @Override
        public InternalInventory getCraftingMatrix() {
            return grid;
        }

        @Override
        public List<ItemStack> getViewCells() {
            return List.of();
        }

        @Override
        public boolean isPlayerInventorySlotLocked(int slot) {
            return slot == 2;
        }

        @Override
        public void onCraftMatrixChanged(@NotNull IInventory inventory) {
            updates++;
        }

        @Override
        public boolean applyHeiCraftingRecipe(ResourceLocation recipeId) {
            assertEquals(1, updates);
            recipeSelections++;
            return true;
        }
    }
}
