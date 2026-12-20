package ae2.integration.modules.hei;

import ae2.api.stacks.AEItemKey;
import ae2.api.storage.ILinkStatus;
import ae2.client.gui.me.common.Repo;
import ae2.container.me.common.GridInventoryEntry;
import ae2.container.me.patternencode.ContainerPEATerm;
import ae2.container.me.patternencode.ContainerPatternEncodingTerm;
import ae2.core.definitions.AEItems;
import ae2.util.HeightTestWorld;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntList;
import mezz.jei.api.gui.IGuiIngredient;
import mezz.jei.api.gui.IGuiItemStackGroup;
import mezz.jei.api.gui.IRecipeLayout;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;

import static ae2.integration.modules.hei.PatternEncodingRecipeTransferHandler.findTransferSlots;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PatternEncodingRecipeTransferTest {
    private static AutoCloseable bootstrap;

    @BeforeAll
    static void start() throws Exception {
        bootstrap = HeightTestWorld.bootstrap();
    }

    @AfterAll
    static void stop() throws Exception {
        bootstrap.close();
    }

    @Test
    void engineeringProcessorStaysBlueWithOrWithoutStockUntilItsPatternIsRemoved() throws Exception {
        var terminal = HeightTestWorld.allocate(ContainerPatternEncodingTerm.class);
        var repo = Repo.forLookup();
        terminal.setClientRepo(repo);
        terminal.setLinkStatus(ILinkStatus.ofConnected());
        var processor = AEItems.ENGINEERING_PROCESSOR.stack();
        var layout = layout(Map.of(0, ingredient(false, processor), 4, ingredient(true, processor),
            6, ingredient(true, ItemStack.EMPTY)));
        repo.handleUpdate(true, List.of(new GridInventoryEntry(1, AEItemKey.of(processor), 0, 0, true)));
        for (long stock : new long[]{0, 1, 64, 0}) {
            repo.handleUpdate(false, List.of(new GridInventoryEntry(1, null, stock, 0, true)));
            var slots = findTransferSlots(terminal, layout);
            assertEquals(IntList.of(4), slots.craftableGuiSlots());
            assertTrue(slots.missingGuiSlots().isEmpty());
        }

        repo.handleUpdate(false, List.of(new GridInventoryEntry(1, null, 1, 0, false)));
        var storedOnly = findTransferSlots(terminal, layout);
        assertTrue(storedOnly.craftableGuiSlots().isEmpty());
        assertTrue(storedOnly.missingGuiSlots().isEmpty());
        repo.handleUpdate(false, List.of(new GridInventoryEntry(1, null, 0, 0, false)));
        assertEquals(IntList.of(4), findTransferSlots(terminal, layout).missingGuiSlots());
    }

    @Test
    void craftableAlternativeLeavesTheOnlyStoredItemForTheFirstFixedSlot() throws Exception {
        var terminal = HeightTestWorld.allocate(ContainerPEATerm.class);
        var repo = Repo.forLookup();
        terminal.setClientRepo(repo);
        terminal.setLinkStatus(ILinkStatus.ofConnected());
        var iron = new ItemStack(Items.IRON_INGOT);
        var gold = new ItemStack(Items.GOLD_INGOT);
        repo.handleUpdate(true, List.of(new GridInventoryEntry(1, AEItemKey.of(iron), 1, 0, false),
            new GridInventoryEntry(2, AEItemKey.of(gold), 1, 0, true)));
        var inputs = new Int2ObjectLinkedOpenHashMap<IGuiIngredient<ItemStack>>();
        inputs.put(9, ingredient(true, iron));
        inputs.put(2, ingredient(true, iron, gold));
        inputs.put(5, ingredient(true, iron));
        for (var map : List.of(inputs, Map.copyOf(inputs))) {
            var slots = findTransferSlots(terminal, layout(map));
            assertEquals(IntList.of(2), slots.craftableGuiSlots());
            assertEquals(IntList.of(9), slots.missingGuiSlots());
        }
        terminal.setLinkStatus(ILinkStatus.ofDisconnected());
        var offline = findTransferSlots(terminal, layout(inputs));
        assertTrue(offline.craftableGuiSlots().isEmpty());
        assertTrue(offline.missingGuiSlots().isEmpty());
    }

    @SuppressWarnings("unchecked")
    private static IGuiIngredient<ItemStack> ingredient(boolean input, ItemStack... stacks) {
        return (IGuiIngredient<ItemStack>) Proxy.newProxyInstance(IGuiIngredient.class.getClassLoader(),
            new Class<?>[]{IGuiIngredient.class}, (_, method, _) -> switch (method.getName()) {
                case "isInput" -> input;
                case "getAllIngredients" -> List.of(stacks);
                default -> throw new AssertionError(method);
            });
    }

    private static IRecipeLayout layout(Map<Integer, IGuiIngredient<ItemStack>> inputs) {
        var group = Proxy.newProxyInstance(IGuiItemStackGroup.class.getClassLoader(),
            new Class<?>[]{IGuiItemStackGroup.class}, (_, method, _) -> {
                assertEquals("getGuiIngredients", method.getName());
                return inputs;
            });
        return (IRecipeLayout) Proxy.newProxyInstance(IRecipeLayout.class.getClassLoader(),
            new Class<?>[]{IRecipeLayout.class}, (_, method, _) -> {
                assertEquals("getItemStacks", method.getName());
                return group;
            });
    }
}
