package ae2.crafting;

import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.container.ContainerConstants;
import ae2.crafting.execution.CraftingCpuHelper;
import ae2.crafting.inv.ListCraftingInventory;
import ae2.crafting.pattern.AECraftingPattern;
import net.minecraft.init.Items;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.util.NonNullList;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingFluidRemainderBoundaryTest extends CraftingRecipeTestSupport {
    private static final AtomicInteger IDS = new AtomicInteger();

    @ParameterizedTest
    @CsvSource({
        "false, 2000, 0", "true, 2000, 0",
        "false, 2001, 2", "true, 2001, 2",
        "false, 0, 2", "true, 0, 2",
        "false, 999, 2", "true, 999, 2",
        "false, 1000, 1", "true, 1000, 1",
        "false, 1999, 2", "true, 1999, 2"
    })
    void encodedFluidInputsRequireWaterWithOrWithoutItemSubstitution(boolean substituteItems, int waterAmount,
                                                                     int bucketCount) throws Exception {
        var net = new CraftingTestNetwork();
        var pattern = twoBucketPattern(net, substituteItems, true);
        var water = AEFluidKey.of(FluidRegistry.WATER);
        var lava = AEFluidKey.of(FluidRegistry.LAVA);
        var filled = AEItemKey.of(Items.WATER_BUCKET);
        var carrot = AEItemKey.of(Items.CARROT);
        net.store(water, waterAmount);
        net.store(lava, 2000);
        net.store(filled, bucketCount);
        for (int attempt = 0; attempt < 2; attempt++) {
            var plan = net.plan(carrot, 1);
            materials(plan.usedItems(), water, Math.min(2000, waterAmount));
            if (waterAmount < 2000) {
                assertTrue(plan.simulation());
                materials(plan.missingItems(), water, 2000 - waterAmount);
            } else {
                complete(net, plan, carrot, 1);
            }

            var inventory = new ListCraftingInventory(key -> {
            });
            inventory.list.addAll(net.stock);
            var outputs = new KeyCounter();
            var remainders = new KeyCounter();
            var inputs = CraftingCpuHelper.extractPatternInputs(pattern, inventory, CraftingTestNetwork.world(),
                outputs, remainders, 1);
            materials(remainders);
            if (waterAmount < 2000) {
                assertNull(inputs);
                materials(outputs);
                materials(inventory.list, water, waterAmount, lava, 2000, filled, bucketCount);
            } else {
                assertNotNull(inputs);
                materials(inputs[0], water, 1000);
                materials(inputs[1], water, 1000);
                materials(outputs, carrot, 1);
                materials(inventory.list, water, waterAmount - 2000, lava, 2000, filled, bucketCount);
                assertAssembly(pattern, inputs, remainders);
            }
            CraftingTreeAudit.roundTrip(CraftingTreeCyclesTest.tree(plan));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void disablingFluidEncodingConsumesFilledBucketsAndReturnsEmptyBuckets(boolean substituteItems) throws Exception {
        var net = new CraftingTestNetwork();
        var pattern = twoBucketPattern(net, substituteItems, false);
        var water = AEFluidKey.of(FluidRegistry.WATER);
        var filled = AEItemKey.of(Items.WATER_BUCKET);
        var empty = AEItemKey.of(Items.BUCKET);
        var carrot = AEItemKey.of(Items.CARROT);
        net.store(water, 2000);
        net.store(filled, 2);

        var plan = net.plan(carrot, 1);
        complete(net, plan, carrot, 1);
        materials(plan.usedItems(), filled, 2);
        var inventory = new ListCraftingInventory(key -> {
        });
        inventory.list.addAll(net.stock);
        var outputs = new KeyCounter();
        var remainders = new KeyCounter();
        var inputs = CraftingCpuHelper.extractPatternInputs(pattern, inventory, CraftingTestNetwork.world(),
            outputs, remainders, 1);
        assertNotNull(inputs);
        materials(inputs[0], filled, 1);
        materials(inputs[1], filled, 1);
        materials(outputs, carrot, 1);
        materials(remainders, empty, 2);
        materials(inventory.list, water, 2000);
        assertAssembly(pattern, inputs, remainders);
        CraftingTreeAudit.roundTrip(CraftingTreeCyclesTest.tree(plan));
    }

    private static AECraftingPattern twoBucketPattern(CraftingTestNetwork net, boolean substituteItems,
                                                     boolean encodeFluids) {
        var output = new ItemStack(Items.CARROT);
        var recipe = new ShapedRecipes("", 2, 1, NonNullList.from(Ingredient.EMPTY,
            Ingredient.fromItems(Items.WATER_BUCKET), Ingredient.fromItems(Items.WATER_BUCKET)), output);
        recipe.setRegistryName("ae2_remainder_test", "two_buckets_" + IDS.getAndIncrement());
        ForgeRegistries.RECIPES.register(recipe);
        var slots = new ItemStack[9];
        Arrays.fill(slots, ItemStack.EMPTY);
        slots[0] = new ItemStack(Items.WATER_BUCKET);
        slots[1] = new ItemStack(Items.WATER_BUCKET);
        var encoded = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(encoded, recipe, slots, output, substituteItems, encodeFluids);
        return net.addPattern(new AECraftingPattern(AEItemKey.of(encoded), CraftingTestNetwork.world()), 0);
    }

    private static void assertAssembly(AECraftingPattern pattern, KeyCounter[] inputs, KeyCounter expectedRemainders) {
        var grid = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, 3, 3);
        pattern.fillCraftingGrid(inputs, grid::setInventorySlotContents);
        assertEquals(new GenericStack(AEItemKey.of(Items.CARROT), 1),
            GenericStack.fromItemStack(pattern.assemble(grid, CraftingTestNetwork.world())));
        var actualRemainders = new KeyCounter();
        for (var stack : pattern.getRemainingItems(grid)) {
            if (!stack.isEmpty()) actualRemainders.add(AEItemKey.of(stack), stack.getCount());
        }
        assertEquals(amounts(expectedRemainders), amounts(actualRemainders));
    }
}
