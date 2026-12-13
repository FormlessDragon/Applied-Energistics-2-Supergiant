package ae2.integration.modules.hei;

import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.container.me.common.GridInventoryEntry;
import ae2.container.me.common.IClientRepo;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CraftingRecipeAvailabilityTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        Bootstrap.register();
    }

    @Test
    void separateServerSerialsSharingOneClientKeyAreCountedOnceEach() {
        var apple = AEItemKey.of(Items.APPLE);
        var inputs = ObjectArrayList.of(new GenericStack(apple, 3), new GenericStack(apple, 4));
        var repo = (IClientRepo) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{IClientRepo.class},
            (_, method, args) -> switch (method.getName()) {
                case "hasUniqueKeys" -> false;
                case "getAllEntries" -> Set.of(new GridInventoryEntry(1, apple, 2, 0, true),
                    new GridInventoryEntry(2, apple, 3, 0, false));
                default -> throw new AssertionError(method);
            });
        var stock = CraftingRecipeTransferHandler.networkAvailability(repo, inputs);
        assertEquals(List.of(new GenericStack(apple, 2)), CraftingRecipeTransferHandler.missingInputs(inputs, stock));
    }

    @Test
    void repeatedInputsShareOneLookupAndDeductLocalAndNetworkSuppliesOnce() {
        var apple = AEItemKey.of(Items.APPLE);
        var iron = AEItemKey.of(Items.IRON_INGOT);
        var inputs = ObjectArrayList.of(new GenericStack(apple, 3), new GenericStack(iron, 2),
            new GenericStack(apple, 4), new GenericStack(iron, 1));
        int[] lookups = {0};
        var repo = (IClientRepo) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{IClientRepo.class},
            (_, method, args) -> {
                if (method.getName().equals("hasUniqueKeys")) return true;
                assertEquals("getByKey", method.getName());
                lookups[0]++;
                return apple.equals(args[0]) ? new GridInventoryEntry(1, apple, 4, 100, true) : null;
            });

        var stock = CraftingRecipeTransferHandler.networkAvailability(repo, inputs);
        assertEquals(2, lookups[0]);
        stock.addTo(apple, 1);
        assertEquals(List.of(new GenericStack(iron, 3), new GenericStack(apple, 2)),
            CraftingRecipeTransferHandler.missingInputs(inputs, stock));

        var disconnected = CraftingRecipeTransferHandler.networkAvailability(null, inputs);
        assertEquals(List.of(new GenericStack(apple, 7), new GenericStack(iron, 3)),
            CraftingRecipeTransferHandler.missingInputs(inputs, disconnected));
    }
}
