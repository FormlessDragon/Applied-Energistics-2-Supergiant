package ae2.items;

import ae2.api.config.Actionable;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKeyType;
import ae2.block.networking.EnergyCellBlock;
import ae2.block.networking.EnergyCellBlockItem;
import ae2.container.GuiIds;
import ae2.core.AEConfig;
import ae2.core.definitions.AEItems;
import ae2.items.storage.BasicStorageCell;
import ae2.items.storage.StorageTier;
import ae2.items.tools.powered.PortableCellItem;
import ae2.items.tools.powered.powersink.AEBasePoweredItem;
import ae2.me.cells.BasicCellInventory;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.IFMLSidedHandler;
import net.minecraftforge.fml.relauncher.Side;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmptyItemTagTest {
    private static Object previousSide;

    @BeforeAll
    static void setup() throws Exception {
        var field = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        field.setAccessible(true);
        previousSide = field.get(FMLCommonHandler.instance());
        if (previousSide == null) {
            field.set(FMLCommonHandler.instance(), Proxy.newProxyInstance(
                IFMLSidedHandler.class.getClassLoader(), new Class<?>[]{IFMLSidedHandler.class},
                (_, method, _) -> {
                    if (method.getName().equals("getSide")) return Side.SERVER;
                    throw new AssertionError(method);
                }));
        }
        Bootstrap.register();
        AEConfig.init();
    }

    @AfterAll
    static void cleanup() throws Exception {
        var field = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        field.setAccessible(true);
        field.set(FMLCommonHandler.instance(), previousSide);
    }

    @Test
    void readingEnergyCellsDoesNotChangeRecipeIngredientsOrKeys() {
        for (double capacity : new double[]{200_000, 1_600_000}) {
            var item = new EnergyCellBlockItem(new EnergyCellBlock(capacity, 800, 1));
            var stack = new ItemStack(item);
            var key = requireNonNull(AEItemKey.of(stack));
            assertEquals(0, item.getAECurrentPower(stack));
            assertEquals(capacity, item.getAEMaxPower(stack));
            item.getAEMaxPower(key.getReadOnlyStack());
            assertNull(stack.getTagCompound());
            assertFalse(key.hasTagCompound());
            assertTrue(key.getReadOnlyStack().getTagCompound().isEmpty());
            assertEquals(key, AEItemKey.of(stack));
            item.injectAEPower(stack, 100, Actionable.SIMULATE);
            assertNull(stack.getTagCompound());
            item.injectAEPower(stack, 100, Actionable.MODULATE);
            item.extractAEPower(stack, 100, Actionable.MODULATE);
            assertNull(stack.getTagCompound());
            assertEquals(key, AEItemKey.of(stack));
        }
    }

    @Test
    void drainingEnergyPreservesNamesAndCustomCapacity() {
        var item = new EnergyCellBlockItem(new EnergyCellBlock(200_000, 800, 1));
        var stack = new ItemStack(item);
        stack.setStackDisplayName("Named cell");
        var data = new NBTTagCompound();
        data.setDouble("internalMaxPower", 400_000);
        requireNonNull(stack.getTagCompound()).setTag("BlockEntityTag", data);
        item.injectAEPower(stack, 100, Actionable.MODULATE);
        item.extractAEPower(stack, 100, Actionable.MODULATE);
        assertEquals("Named cell", stack.getDisplayName());
        assertEquals(400_000, item.getAEMaxPower(stack));
        assertEquals(0, item.getAECurrentPower(stack));
    }

    @Test
    void allStorageTiersAndPortableCellsCanBeReadWithoutCreatingTags() {
        for (var tier : StorageTier.VALUES) {
            for (var type : new AEKeyType[]{AEKeyType.items(), AEKeyType.fluids()}) {
                var ordinary = new BasicStorageCell(tier, 63, type);
                var portable = new PortableCellItem(type, GuiIds.GuiKey.PORTABLE_ITEM_CELL, tier, 20_000, 0);
                for (var item : new Item[]{ordinary, portable}) {
                    var stack = new ItemStack(item);
                    var key = requireNonNull(AEItemKey.of(stack));
                    var inventory = requireNonNull(BasicCellInventory.createInventory(stack, null));
                    assertNotNull(inventory);
                    inventory.getStatus();
                    inventory.getAvailableStacks();
                    inventory.persist();
                    var keyInventory = requireNonNull(BasicCellInventory.createInventory(key.getReadOnlyStack(), null));
                    keyInventory.getStatus();
                    assertFalse(key.hasTagCompound());
                    assertTrue(key.getReadOnlyStack().getTagCompound().isEmpty());
                    if (item instanceof PortableCellItem portableItem) {
                        portableItem.getAECurrentPower(stack);
                        portableItem.getAEMaxPower(stack);
                        portableItem.getChargeRate(stack);
                        portableItem.getUpgrades(stack);
                    }
                    assertNull(stack.getTagCompound(), tier.namePrefix() + " " + type);
                    assertEquals(key, AEItemKey.of(stack));
                }
            }
        }
    }

    @Test
    void unrelatedExtractionProbesLeaveCellContentsAndCapacityHintsIntact() {
        var cell = requireNonNull(BasicCellInventory.createInventory(AEItems.ITEM_CELL_1K.stack(), null));
        var apple = requireNonNull(AEItemKey.of(Items.APPLE));
        var water = requireNonNull(AEFluidKey.of(new FluidStack(FluidRegistry.WATER, 1)));
        assertEquals(0, cell.getEstimatedStackCount());
        assertEquals(4, cell.insert(apple, 4, Actionable.MODULATE, IActionSource.empty()));
        for (var mode : Actionable.values()) {
            assertEquals(0, cell.extract(water, 4, mode, IActionSource.empty()));
        }
        assertEquals(1, cell.getEstimatedStackCount());
        assertEquals(4, cell.getAvailableStacks().get(apple));
    }

    @Test
    void emptyingStorageRemovesOnlyInventoryData() {
        var stack = new ItemStack(new BasicStorageCell(StorageTier.SIZE_1K, 63, AEKeyType.items()));
        var inventory = requireNonNull(BasicCellInventory.createInventory(stack, null));
        var apple = requireNonNull(AEItemKey.of(Items.APPLE));
        assertEquals(8, inventory.insert(apple, 8, Actionable.MODULATE, IActionSource.empty()));
        inventory.persist();
        assertNotNull(stack.getTagCompound());
        assertEquals(8, inventory.extract(apple, 8, Actionable.MODULATE, IActionSource.empty()));
        inventory.persist();
        assertNull(stack.getTagCompound());
        stack.setStackDisplayName("Named storage");
        inventory.insert(apple, 1, Actionable.MODULATE, IActionSource.empty());
        inventory.extract(apple, 1, Actionable.MODULATE, IActionSource.empty());
        inventory.persist();
        assertEquals("Named storage", stack.getDisplayName());
        assertEquals(1, stack.getTagCompound().getSize());
    }

    @Test
    void poweredItemsReturnToTaglessDefaultAfterDischarging() {
        var item = new TestPoweredItem();
        var stack = new ItemStack(item);
        item.injectAEPower(stack, 0, Actionable.MODULATE);
        assertNull(stack.getTagCompound());
        item.injectAEPower(stack, 100, Actionable.MODULATE);
        item.extractAEPower(stack, 100, Actionable.MODULATE);
        assertNull(stack.getTagCompound());
        item.resetCapacity(stack);
        assertNull(stack.getTagCompound());
    }

    @Test
    void legacyEmptyTagsMatchTaglessKeysWhileRealTagsStayDistinct() {
        var plain = new ItemStack(Items.APPLE);
        var legacy = plain.copy();
        legacy.setTagCompound(new NBTTagCompound());
        var key = requireNonNull(AEItemKey.of(plain));
        var legacyKey = requireNonNull(AEItemKey.of(legacy));
        assertEquals(key, legacyKey);
        assertEquals(key.hashCode(), legacyKey.hashCode());
        assertTrue(key.matches(legacy));
        assertTrue(legacyKey.matches(plain));
        assertNotNull(legacy.getTagCompound());
        legacy.setStackDisplayName("Named apple");
        assertNotEquals(key, AEItemKey.of(legacy));
        assertFalse(key.matches(legacy));
    }

    private static final class TestPoweredItem extends AEBasePoweredItem {
        TestPoweredItem() {
            super(100);
        }

        void resetCapacity(ItemStack stack) {
            setAEMaxPower(stack, 100);
        }
    }
}
