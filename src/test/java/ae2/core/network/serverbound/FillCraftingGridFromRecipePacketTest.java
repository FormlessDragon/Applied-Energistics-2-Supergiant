package ae2.core.network.serverbound;

import ae2.api.inventories.InternalInventory;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.networking.crafting.ICraftingService;
import ae2.api.networking.energy.IEnergySource;
import ae2.api.networking.storage.IStorageService;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.api.storage.ILinkStatus;
import ae2.container.interfaces.ICraftingGridContainer.GridFill;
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

import java.lang.reflect.Proxy;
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

    @Test
    void partialTransferOrdersOnlyTheMissingCountOfTheStackableVariant() {
        var loader = getClass().getClassLoader();
        var storage = (IStorageService) Proxy.newProxyInstance(loader, new Class<?>[]{IStorageService.class},
            (_, method, _) -> method.getName().equals("getCachedInventory") ? new KeyCounter() : null);
        var crafting = (ICraftingService) Proxy.newProxyInstance(loader, new Class<?>[]{ICraftingService.class},
            (_, method, args) -> {
                if (method.getName().equals("getFuzzyCraftable")) return args[0];
                throw new AssertionError(method.getName());
            });
        var network = (IGrid) Proxy.newProxyInstance(loader, new Class<?>[]{IGrid.class},
            (_, method, _) -> switch (method.getName()) {
                case "getStorageService" -> storage;
                case "getCraftingService" -> crafting;
                default -> throw new AssertionError(method.getName());
            });
        terminal.node = (IGridNode) Proxy.newProxyInstance(loader, new Class<?>[]{IGridNode.class},
            (_, method, _) -> method.getName().equals("grid") ? network : null);
        var iron = AEItemKey.of(Items.IRON_INGOT);
        var gold = AEItemKey.of(Items.GOLD_INGOT);
        grid.setItemDirect(0, iron.toStack(2));
        var templates = new ObjectArrayList<List<ItemStack>>(9);
        for (int i = 0; i < 9; i++) templates.add(List.of());
        templates.set(0, List.of(gold.toStack(3), iron.toStack(3)));
        templates.set(1, List.of(gold.toStack(1), iron.toStack(1)));
        new FillCraftingGridFromRecipePacket(terminal.windowId, null, templates, true,
            List.of(new GenericStack(gold, 4)), List.of(new GenericStack(AEItemKey.of(Items.APPLE), 1)))
            .handleServer(player);
        assertEquals(2, grid.getStackInSlot(0).getCount());
        assertEquals(List.of(new GridFill(0, iron, 1), new GridFill(1, gold, 1)), terminal.order);
    }

    private static final class Terminal extends ContainerCraftingTerm {
        InternalInventory grid;
        IGridNode node;
        List<GridFill> order;
        int updates;
        int recipeSelections;

        private Terminal() {
            super(null, null);
        }

        @Override
        public IGridNode getGridNode() {
            return node;
        }

        @Override
        public ILinkStatus getLinkStatus() {
            return ILinkStatus.ofConnected();
        }

        @Override
        public void startTemporaryPseudoCrafting(List<GridFill> gridFills, List<GenericStack> outputs) {
            order = gridFills;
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
