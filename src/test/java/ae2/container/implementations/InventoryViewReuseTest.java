package ae2.container.implementations;

import ae2.api.implementations.guiobjects.DelegateItemUpgradeInventory;
import ae2.api.upgrades.IUpgradeInventory;
import ae2.api.upgrades.IUpgradeableItem;
import ae2.api.upgrades.UpgradeInventories;
import ae2.client.gui.AEBaseGui;
import ae2.container.SlotSemantics;
import ae2.container.slot.AppEngSlot;
import ae2.core.definitions.AEItems;
import ae2.core.gui.locator.InventoryItemLocator;
import ae2.helpers.ICellWorkbenchHost;
import ae2.helpers.externalstorage.GenericStackInv;
import ae2.helpers.patternprovider.PatternProviderLogic;
import ae2.helpers.patternprovider.PatternProviderLogicHost;
import ae2.items.contents.PatternModifierGuiHost;
import ae2.tile.misc.TileIngredientBuffer;
import ae2.tile.storage.TileMEChest;
import ae2.util.HeightTestWorld;
import ae2.util.inv.AppEngInternalInventory;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.entity.player.PlayerCapabilities;
import net.minecraft.init.Items;
import net.minecraft.inventory.Slot;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.WorldServer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InventoryViewReuseTest {
    @Test
    void shiftDoubleClickGroupsTheEntirePageButNotOtherMenus() throws Exception {
        try (var ignored = HeightTestWorld.bootstrap()) {
            var player = HeightTestWorld.allocate(EntityPlayerMP.class);
            player.world = HeightTestWorld.allocate(WorldServer.class);
            player.inventory = new InventoryPlayer(player);
            player.capabilities = new PlayerCapabilities();
            var buffer = new TileIngredientBuffer();
            buffer.setWorld(player.world);
            var bufferSlots = new ContainerIngredientBuffer(player.inventory, buffer).getSlots(SlotSemantics.STORAGE);
            assertGrouped(bufferSlots, 36);

            player.inventory.setInventorySlotContents(0, AEItems.PATTERN_MODIFIER.stack());
            var host = new PatternModifierGuiHost(AEItems.PATTERN_MODIFIER.item(), player, new InventoryItemLocator(0, null));
            var modifier = new ContainerPatternModifier(player.inventory, host);
            var patterns = modifier.getSlots(SlotSemantics.ENCODED_PATTERN);
            assertGrouped(patterns, 27);
            assertFalse(AEBaseGui.isSameInventory(bufferSlots.getFirst(), patterns.getFirst()));
        }
    }

    private static void assertGrouped(List<Slot> slots, int size) {
        assertEquals(size, slots.size());
        for (var slot : slots) {
            assertTrue(AEBaseGui.isSameInventory(slots.getFirst(), slot));
        }
    }

    @Test
    void modifierKeepsTheViewButFollowsPageAndCapacityChanges() throws Exception {
        try (var ignored = HeightTestWorld.bootstrap()) {
            class Logic extends PatternProviderLogic {
                int capacity;
                int reads;
                AppEngInternalInventory patterns;

                Logic() { super(null, null); }
                @Override public int getActivePatternSlots() { reads++; return capacity; }
                @Override public AppEngInternalInventory getPatternInv() { return patterns; }
            }
            var logic = HeightTestWorld.allocate(Logic.class);
            logic.capacity = 36;
            logic.patterns = new AppEngInternalInventory(36);
            logic.patterns.setItemDirect(0, new ItemStack(Items.APPLE));
            logic.patterns.setItemDirect(27, new ItemStack(Items.DIAMOND));
            var provider = (PatternProviderLogicHost) Proxy.newProxyInstance(PatternProviderLogicHost.class.getClassLoader(),
                new Class<?>[]{PatternProviderLogicHost.class}, (_, method, _) -> {
                    if (method.getName().equals("getLogic")) return logic;
                    throw new AssertionError(method);
                });
            var player = HeightTestWorld.allocate(EntityPlayerMP.class);
            player.world = HeightTestWorld.allocate(WorldServer.class);
            player.inventory = new InventoryPlayer(player);
            player.capabilities = new PlayerCapabilities();
            player.inventory.setInventorySlotContents(0, AEItems.PATTERN_MODIFIER.stack());
            var host = new PatternModifierGuiHost(AEItems.PATTERN_MODIFIER.item(), player, new InventoryItemLocator(0, null)) {
                @Override public PatternProviderLogicHost getPatternProvider() { return provider; }
            };
            var menu = new ContainerPatternModifier(player.inventory, host);
            var view = ((AppEngSlot) menu.getSlots(SlotSemantics.ENCODED_PATTERN).getFirst()).getInventory();
            assertSame(Items.APPLE, view.getStackInSlot(0).getItem());
            assertEquals(1, logic.reads);
            menu.setProviderPage(999);
            assertEquals(2, logic.reads);
            assertEquals(1, menu.getProviderPage());
            assertEquals(9, menu.getActivePatternSlots());
            assertSame(Items.DIAMOND, view.getStackInSlot(0).getItem());
            logic.capacity = 18;
            menu.updateVisibleSlots();
            assertEquals(0, menu.getProviderPage());
            assertEquals(18, menu.getActivePatternSlots());
            assertSame(Items.APPLE, view.getStackInSlot(0).getItem());
            menu.togglePatternInventory();
            assertTrue(view.getStackInSlot(0).isEmpty());
        }
    }

    @Test
    void customUpgradeViewsCanChangeWithoutWritingStackNbt() throws Exception {
        try (var ignored = HeightTestWorld.bootstrap()) {
            class Tool extends Item implements IUpgradeableItem {
                int reads;
                @Override public IUpgradeInventory getUpgrades(ItemStack stack) {
                    return UpgradeInventories.forMachine(this, ++reads, () -> {});
                }
            }
            var stack = new ItemStack(new Tool());
            var upgrades = new DelegateItemUpgradeInventory(() -> stack);
            assertEquals(1, upgrades.size());
            assertEquals(2, upgrades.size());
        }
    }

    @Test
    void chestKeepsOneStorageViewPerInstance() throws Exception {
        try (var ignored = HeightTestWorld.bootstrap()) {
            var chest = new TileMEChest();
            assertNotNull(chest.getInventory());
            assertSame(chest.getInventory(), chest.getInventory());
            assertNotSame(chest.getInventory(), new TileMEChest().getInventory());
        }
    }

    @Test
    void workbenchChecksAndUsesTheSameConfigAndFollowsSwaps() throws Exception {
        try (var ignored = HeightTestWorld.bootstrap()) {
            var configs = new GenericStackInv[]{new GenericStackInv(() -> {}, 64), new GenericStackInv(() -> {}, 1)};
            int[] reads = {0};
            var host = (ICellWorkbenchHost) Proxy.newProxyInstance(ICellWorkbenchHost.class.getClassLoader(),
                new Class<?>[]{ICellWorkbenchHost.class}, (_, method, _) -> {
                    if (!method.getName().equals("getConfig")) {
                        throw new AssertionError(method);
                    }
                    return configs[reads[0]++ % 2];
                });
            var page = new CellWorkbenchPageInventory(host, 63);
            page.setPage(1);
            page.setItemDirect(0, new ItemStack(Items.DIAMOND));
            assertEquals(1, reads[0]);
            assertTrue(page.getStackInSlot(0).isEmpty());
            assertSame(Items.DIAMOND, page.getStackInSlot(0).getItem());
            assertEquals(3, reads[0]);
            page.setPage(0);
            for (int i = 0; i < 63; i++) {
                assertTrue(page.getStackInSlot(i).isEmpty());
            }
            assertEquals(66, reads[0]);
        }
    }

    @Test
    void readsDecodeOnceAndRefreshAfterWritesNestedEditsAndStackReplacement() throws Exception {
        try (var ignored = HeightTestWorld.bootstrap()) {
            class Tool extends Item implements IUpgradeableItem {
                int reads;

                @Override
                public IUpgradeInventory getUpgrades(ItemStack stack) {
                    reads++;
                    return UpgradeInventories.forItem(stack, 8);
                }
            }
            var tool = new Tool();
            var current = new ItemStack[]{new ItemStack(tool)};
            var upgrades = new DelegateItemUpgradeInventory(() -> current[0]);
            for (int i = 0; i < 8; i++) {
                assertTrue(new AppEngSlot(upgrades, i).getStack().isEmpty());
            }
            assertEquals(1, tool.reads);
            current[0].setTagCompound(new NBTTagCompound());
            current[0].getTagCompound().setDouble("power", 123);
            upgrades.setItemDirect(0, new ItemStack(Items.DIAMOND));
            assertEquals(1, tool.reads);
            assertSame(Items.DIAMOND, upgrades.getStackInSlot(0).getItem());
            upgrades.getStackInSlot(0).shrink(1);
            assertFalse(upgrades.getStackInSlot(0).isEmpty());
            assertEquals(2, tool.reads);
            current[0].getTagCompound().getTagList("upgrades", 10).getCompoundTagAt(0).setInteger("Slot", 1);
            assertTrue(upgrades.getStackInSlot(0).isEmpty());
            assertSame(Items.DIAMOND, upgrades.getStackInSlot(1).getItem());
            assertEquals(3, tool.reads);
            var old = current[0];
            current[0] = old.copy();
            assertSame(Items.DIAMOND, upgrades.extractItem(1, 1, true).getItem());
            assertEquals(4, tool.reads);
            assertSame(Items.DIAMOND, upgrades.extractItem(1, 1, false).getItem());
            assertTrue(upgrades.getStackInSlot(1).isEmpty());
            assertTrue(old.getTagCompound().hasKey("upgrades"));
            current[0] = ItemStack.EMPTY;
            assertEquals(0, upgrades.size());
        }
    }
}
