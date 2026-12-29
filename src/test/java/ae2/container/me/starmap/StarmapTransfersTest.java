package ae2.container.me.starmap;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.stacks.AEItemKey;
import ae2.api.starmap.StarmapEncoders;
import ae2.helpers.patternprovider.PatternContainer;
import ae2.me.service.ActivePatternProviderDirectory;
import ae2.util.HeightTestWorld;
import ae2.util.inv.AppEngInternalInventory;
import ae2.util.inv.CombinedInternalInventory;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.world.WorldServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StarmapTransfersTest {
    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static IGridNode node(PatternContainer owner) {
        return proxy(IGridNode.class, (_, method, _) -> switch (method.getName()) {
            case "getOwner" -> owner;
            case "isOnline" -> true;
            default -> throw new AssertionError(method);
        });
    }

    @Test
    void selectedUploadOnlyProbesItsOwnInventoryOnce() throws Exception {
        var services = new ActivePatternProviderDirectory[1];
        var grid = proxy(IGrid.class, (_, method, _) -> {
            if (method.getName().equals("getService")) return services[0];
            throw new AssertionError(method);
        });
        var directory = services[0] = new ActivePatternProviderDirectory(grid);
        directory.addNode(node(proxy(PatternContainer.class, (_, method, _) -> {
            throw new AssertionError("Unrelated provider visited: " + method);
        })), null);
        var inventory = new AppEngInternalInventory(2);
        inventory.setItemDirect(0, new ItemStack(Items.STICK));
        int[] views = {0};
        var target = proxy(PatternContainer.class, (_, method, _) -> switch (method.getName()) {
            case "getGrid" -> grid;
            case "isVisibleInTerminal" -> true;
            case "isReadOnly", "containsPattern", "isAssemblerPatternContainer" -> false;
            case "getTerminalPatternInventory" -> {
                views[0]++;
                yield new CombinedInternalInventory(inventory);
            }
            default -> throw new AssertionError(method);
        });
        directory.addNode(node(target), null);
        var key = AEItemKey.of(Items.PAPER);
        var details = proxy(IPatternDetails.class, (_, method, _) -> {
            if (method.getName().equals("getDefinition")) return key;
            throw new AssertionError(method);
        });
        var lookup = new StarmapTargets(grid, HeightTestWorld.allocate(WorldServer.class), details,
            StarmapEncoders.get(StarmapEncoders.PROCESSING));
        var candidates = lookup.candidates(target).iterator();
        assertSame(target, candidates.next());
        assertFalse(candidates.hasNext());
        var prepared = lookup.prepare(target);
        assertTrue(prepared.commit());
        assertTrue(key.matches(inventory.getStackInSlot(1)));
        assertEquals(1, views[0]);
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
