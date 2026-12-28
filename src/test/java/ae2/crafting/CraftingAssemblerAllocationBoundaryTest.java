package ae2.crafting;

import ae2.api.config.Actionable;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.container.ContainerConstants;
import ae2.crafting.execution.CraftingCpuHelper;
import ae2.crafting.inv.ICraftingInventory;
import ae2.crafting.inv.NetworkCraftingSimulationState;
import ae2.crafting.pattern.AECraftingPattern;
import net.minecraft.init.Items;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.util.NonNullList;
import net.minecraft.world.World;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static ae2.crafting.CraftingRemainderFixtures.Fixture;
import static ae2.crafting.CraftingRemainderFixtures.Slot;
import static ae2.crafting.CraftingRemainderFixtures.at;
import static ae2.crafting.CraftingRemainderFixtures.damage;
import static ae2.crafting.CraftingRemainderFixtures.exact;
import static ae2.crafting.CraftingRemainderFixtures.item;
import static ae2.crafting.CraftingRemainderFixtures.remaining;
import static ae2.crafting.CraftingRemainderFixtures.tool;
import static ae2.crafting.CraftingRemainderFixtures.variant;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Allocation contracts, search completeness, and extraction rollback, independently of planner heuristics.
 */
class CraftingAssemblerAllocationBoundaryTest extends CraftingRecipeTestSupport {
    private static AEItemKey dye(int meta) {
        return AEItemKey.of(new ItemStack(Items.DYE, 1, meta));
    }

    private static Slot[] dyes() {
        var slots = new Slot[9];
        Arrays.fill(slots, variant(dye(0), key -> key.is(Items.DYE), Items.DYE));
        return slots;
    }

    @ParameterizedTest
    @ValueSource(ints = {8, 4, 0})
    void fillsEveryGapAcrossAvailableVariantsInOneValidation(int preferred) {
        var f = new Fixture();
        var rule = f.rule("stock_first", item(Items.CARROT), true, dyes(), CraftingRemainderFixtures::remaining);
        f.stock(dye(0), preferred);
        for (int i = 1; i <= 9 - preferred; i++) f.stock(dye(i), 1);
        var inventory = new NetworkCraftingSimulationState(f.net.stock);
        var simulation = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        rule.callbacks.set(0);
        var result = selected(simulation, inventory, true);
        assertEquals(preferred, result.consumed().get(dye(0)));
        for (int i = 1; i <= 9 - preferred; i++) assertEquals(1, result.consumed().get(dye(i)));
        assertEquals(2, rule.callbacks.get(), "only match and read remainders once");
        var dispatch = new CraftingAssemblerDispatch(rule.pattern, null);
        var budget = new CraftingAssemblerDispatch.Budget();
        budget.reset();
        var prepared = dispatch.prepare(inventory, CraftingTestNetwork.world(), 1, 1, 0, budget);
        assertNotNull(prepared);
        assertEquals(4, rule.callbacks.get(), "dispatch revalidates only its winning assignment");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 4})
    void rejectedDyeVariantStillAllowsCraftingTheEncodedGrid(int wrongStock) {
        var f = new Fixture();
        var stick = item(Items.STICK);
        var makeDye = f.rule("craft_encoded_dye", dye(0), false, new Slot[]{exact(stick)},
            CraftingRemainderFixtures::remaining);
        var slots = new Slot[4];
        Arrays.fill(slots, exact(dye(0)));
        var target = f.rule("exact_dye_grid", item(Items.CARROT), true, slots,
            CraftingRemainderFixtures::remaining);
        f.stock(stick, 4);
        f.stock(dye(1), wrongStock);

        var plan = f.net.plan(target.output.what(), 1);
        assertAll(
            () -> complete(f.net, plan, target.output.what(), 1),
            () -> materials(plan.usedItems(), stick, 4),
            () -> assertEquals(4, plan.patternTimes().getLong(makeDye.pattern)),
            () -> assertEquals(1, plan.patternTimes().getLong(target.pattern)),
            () -> f.assertExecutable(plan));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    void consumesLegalMixedStockBeforeCraftingDye(int substituteStock) {
        var f = new Fixture();
        var encoded = dye(0);
        var substitute = dye(2);
        var stick = item(Items.STICK);
        var makeDye = f.rule("craft_dye_shortage", encoded, false, new Slot[]{exact(stick)},
            CraftingRemainderFixtures::remaining);
        var slots = new Slot[4];
        Arrays.fill(slots, variant(encoded, key -> key.equals(encoded) || key.equals(substitute), Items.DYE));
        var target = f.rule("mixed_dye_grid", item(Items.CARROT), true, slots,
            CraftingRemainderFixtures::remaining);
        f.stock(encoded, 1);
        f.stock(dye(1), 1);
        f.stock(substitute, substituteStock);
        f.stock(stick, 4);

        int shortage = 3 - substituteStock;
        var plan = f.net.plan(target.output.what(), 1);
        assertAll(
            () -> complete(f.net, plan, target.output.what(), 1),
            () -> materials(plan.usedItems(), encoded, 1, substitute, substituteStock, stick, shortage),
            () -> assertEquals(shortage, plan.patternTimes().getLong(makeDye.pattern)),
            () -> assertEquals(1, plan.patternTimes().getLong(target.pattern)),
            () -> f.assertExecutable(plan));
    }

    @Test
    void keepsFragmentedLegalStockWhenSeveralDifferentVariantsAreRejected() {
        var f = new Fixture();
        var slots = new Slot[6];
        Arrays.fill(slots, variant(dye(0), key -> key.equals(dye(0)) || key.equals(dye(2)) || key.equals(dye(4)),
            Items.DYE));
        var target = f.rule("several_invalid_variants", item(Items.CARROT), true, slots,
            CraftingRemainderFixtures::remaining);
        for (int meta = 0; meta <= 4; meta++) f.stock(dye(meta), 1);
        var inventory = new NetworkCraftingSimulationState(f.net.stock) {
            @Override public Iterable<AEKey> findFuzzyTemplates(AEKey key) {
                return List.of(dye(0), dye(1), dye(2), dye(3), dye(4));
            }
        };
        var simulation = new CraftingAssemblerSimulation(target.pattern, CraftingTestNetwork.world());
        var result = selected(simulation, inventory, true);
        materials(result.consumed(), dye(0), 4, dye(2), 1, dye(4), 1);
    }

    @Test
    void widestFamilyStillReservesAValidationForTheEncodedGrid() {
        var f = new Fixture();
        var preferred = CraftingRemainderFixtures.charge(0);
        var target = f.rule("wide_family_fallback", item(Items.CARROT), true,
            new Slot[]{exact(preferred)}, CraftingRemainderFixtures::remaining);
        for (int i = 1; i <= CraftingAssemblerSimulation.MAX_GRID_CHOICES + 2; i++) {
            f.stock(CraftingRemainderFixtures.charge(i), 1);
        }
        var inventory = new NetworkCraftingSimulationState(f.net.stock);
        var simulation = new CraftingAssemblerSimulation(target.pattern, CraftingTestNetwork.world());
        target.callbacks.set(0);
        materials(selected(simulation, inventory, true).consumed(), preferred, 1);
        assertTrue(target.callbacks.get() <= CraftingAssemblerSimulation.MAX_GRID_CHOICES + 1);
    }

    @Test
    void rejectingOneMaterialRefillsAllItsSlotsFromFragmentedSpares() {
        var f = new Fixture();
        var rule = f.jointRule("refill_rejected_variant", item(Items.CARROT), dyes(), grid -> {
            for (int i = 0; i < 9; i++) if (grid.getStackInSlot(i).getMetadata() == 1) return false;
            return true;
        }, CraftingRemainderFixtures::remaining);
        f.stock(dye(0), 5);
        f.stock(dye(1), 3);
        f.stock(dye(2), 2);
        f.stock(dye(3), 2);
        var inventory = new NetworkCraftingSimulationState(f.net.stock) {
            @Override public Iterable<AEKey> findFuzzyTemplates(AEKey key) {
                return List.of(dye(0), dye(1), dye(2), dye(3));
            }
        };
        var simulation = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        rule.callbacks.set(0);
        materials(selected(simulation, inventory, true).consumed(), dye(0), 5, dye(2), 2, dye(3), 2);
        assertEquals(3, rule.callbacks.get(), "one rejection, one valid match and its remainders");
    }

    @Test
    void singleGapTriesTheNextSubstituteWithoutMovingOtherSlots() {
        var f = new Fixture();
        var rule = f.jointRule("single_gap", item(Items.CARROT), dyes(), grid -> {
            for (int i = 0; i < 8; i++) assertEquals(0, grid.getStackInSlot(i).getMetadata());
            return grid.getStackInSlot(8).getMetadata() == 2;
        }, CraftingRemainderFixtures::remaining);
        f.stock(dye(0), 8);
        f.stock(dye(1), 1);
        f.stock(dye(2), 1);
        var inventory = new NetworkCraftingSimulationState(f.net.stock) {
            @Override public Iterable<AEKey> findFuzzyTemplates(AEKey key) {
                return List.of(dye(0), dye(1), dye(2));
            }
        };
        var simulation = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        rule.callbacks.set(0);
        materials(selected(simulation, inventory, true).consumed(), dye(0), 8, dye(2), 1);
        assertEquals(3, rule.callbacks.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectedMixedGridOrWrongOutputRetriesOneCoherentSet(boolean wrongOutput) {
        var calls = new AtomicInteger();
        var recipe = new ShapedRecipes("", 3, 3, NonNullList.withSize(9, Ingredient.fromItems(Items.DYE)),
            new ItemStack(Items.CARROT)) {
            @Override public boolean matches(InventoryCrafting grid, World world) {
                calls.incrementAndGet();
                return wrongOutput || grid.getStackInSlot(0).getMetadata() == 1;
            }
            @Override public ItemStack getCraftingResult(InventoryCrafting grid) {
                return new ItemStack(grid.getStackInSlot(0).getMetadata() == 1 ? Items.CARROT : Items.APPLE);
            }
        };
        recipe.setRegistryName("ae2_remainder_test", "whole_set_" + wrongOutput);
        ForgeRegistries.RECIPES.register(recipe);
        var encoded = new ItemStack(Items.PAPER);
        var slots = new ItemStack[9];
        Arrays.setAll(slots, i -> dye(0).toStack());
        AECraftingPattern.encode(encoded, recipe, slots, new ItemStack(Items.CARROT), true, false);
        var world = CraftingTestNetwork.world();
        var pattern = new AECraftingPattern(AEItemKey.of(encoded), world);
        var stock = new KeyCounter();
        stock.add(dye(0), 8);
        stock.add(dye(1), 9);
        var inventory = new NetworkCraftingSimulationState(stock);
        calls.set(0);
        var simulation = new CraftingAssemblerSimulation(pattern, world);
        materials(selected(simulation, inventory, true).consumed(), dye(1), 9);
        assertEquals(2, calls.get());
        var budget = new CraftingAssemblerDispatch.Budget();
        budget.reset();
        var prepared = new CraftingAssemblerDispatch(pattern, null).prepare(inventory, world, 1, 1, 0, budget);
        assertNotNull(prepared);
        assertEquals(4, calls.get());
    }

    @Test
    void impossibleNineSlotRecipeDoesNotEnumerateItsCartesianProduct() {
        var f = new Fixture();
        var rule = f.jointRule("rejected_wide", item(Items.CARROT), dyes(), grid -> false,
            CraftingRemainderFixtures::remaining);
        for (int i = 0; i < 10; i++) f.stock(dye(i), 9);
        var simulation = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        rule.callbacks.set(0);
        assertNull(simulation.select(new NetworkCraftingSimulationState(f.net.stock), false));
        assertTrue(rule.callbacks.get() <= 10 + 9 * 7, "only coherent sets and isolated slot repairs");
    }

    @Test
    void exactNineSlotGridUsesOnlyOneValidationEvenWithTenVariantsPerSlot() {
        var f = new Fixture();
        var slots = new Slot[9];
        Arrays.fill(slots, variant(damage(7), key -> key.is(Items.WOODEN_PICKAXE), Items.WOODEN_PICKAXE));
        var rule = f.rule("exact_grid_first", item(Items.CARROT), true, slots, grid -> {
            var returns = remaining(grid);
            for (int i = 0; i < 9; i++) returns.set(i, grid.getStackInSlot(i).copy());
            return returns;
        });
        for (int i = 0; i < 10; i++) f.stock(damage(i), 9);
        var inventory = new NetworkCraftingSimulationState(f.net.stock);
        var simulation = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        rule.callbacks.set(0);
        materials(selected(simulation, inventory, true).consumed(), damage(7), 9);
        materials(selected(simulation, inventory, false).returned(), damage(7), 9);
        assertEquals(2, rule.callbacks.get(), "one recipe match and one remainder callback");
        assertEquals(9, inventory.getAvailableAmount(damage(7)));
        var budget = new CraftingAssemblerDispatch.Budget();
        budget.reset();
        rule.callbacks.set(0);
        var dispatch = new CraftingAssemblerDispatch(rule.pattern, null);
        assertNotNull(dispatch.prepare(inventory, CraftingTestNetwork.world(), 1, 1, 0, budget));
        assertEquals(2, rule.callbacks.get(), "a CPU without a plan trace rechecks only the live winning grid");
    }

    @Test
    void substitutingMaterialDoesNotReplayEveryToolLifetime() {
        var f = new Fixture();
        var slots = new Slot[9];
        Arrays.fill(slots, variant(damage(7), key -> key.is(Items.WOODEN_PICKAXE), Items.WOODEN_PICKAXE));
        slots[8] = variant(item(Items.DYE), key -> key.is(Items.DYE), Items.DYE);
        var rule = f.rule("mixed_grid_first", item(Items.CARROT), true, slots, grid -> {
            var returns = remaining(grid);
            for (int i = 0; i < 8; i++) returns.set(i, grid.getStackInSlot(i).copy());
            return returns;
        });
        var material = AEItemKey.of(new ItemStack(Items.DYE, 1, 5));
        f.stock(material, 1);
        for (int i = 0; i < 10; i++) f.stock(damage(i), 8);
        var simulation = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        rule.callbacks.set(0);
        var choice = selected(simulation, new NetworkCraftingSimulationState(f.net.stock), false);
        materials(choice.consumed(), damage(7), 8, material, 1);
        materials(choice.returned(), damage(7), 8);
        assertEquals(2, rule.callbacks.get());
    }

    @Test
    void invalidEncodedGridStillTriesJointSubstitution() {
        var f = new Fixture();
        var rule = f.jointRule("rejected_encoded", item(Items.CARROT), new Slot[]{tool(), tool()},
            grid -> grid.getStackInSlot(0).getItemDamage() == 5 && grid.getStackInSlot(1).getItemDamage() == 5,
            CraftingRemainderFixtures::remaining);
        f.stock(damage(0), 2);
        f.stock(damage(5), 2);
        var simulation = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        materials(selected(simulation, new NetworkCraftingSimulationState(f.net.stock), true).consumed(), damage(5), 2);
    }

    @Test
    void insufficientSharedStockDoesNotEnumerateGridPermutations() {
        var f = new Fixture();
        var slots = new Slot[9];
        Arrays.fill(slots, tool());
        var rule = f.rule("shared_capacity", item(Items.CARROT), true, slots, CraftingRemainderFixtures::remaining);
        for (int i = 0; i < 8; i++) f.stock(damage(i), 1);
        var simulation = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        rule.callbacks.set(0);
        assertNull(simulation.select(new NetworkCraftingSimulationState(f.net.stock), false));
        assertEquals(0, rule.callbacks.get());
    }

    @Test
    void sharedCapacityCanReassignEarlierFlexibleSlots() {
        var first = new GenericStack(damage(0), 1);
        var second = new GenericStack(damage(1), 1);
        var third = new GenericStack(damage(2), 1);
        var choices = List.of(List.of(first, second), List.of(second, third), List.of(first));
        var stock = new AEKey2LongMap.OpenHashMap();
        stock.put(first.what(), 1);
        stock.put(second.what(), 1);
        var f = new Fixture();
        var rule = f.rule("reassign", item(Items.CARROT), true, new Slot[]{tool(), tool(), tool()},
            CraftingRemainderFixtures::remaining);
        var selection = new CraftingAssemblerSimulation.Selection(choices, stock, false, null, false);
        assertNull(new CraftingGridStock(rule.pattern.getInputs(), selection, 3, 1).next());
        stock.put(third.what(), 1);
        var proposal = new CraftingGridStock(rule.pattern.getInputs(), selection, 3, 1).next();
        assertNotNull(proposal);
        assertEquals(List.of(second, third, first), Arrays.asList(proposal.slots()));
    }

    private static CraftingAssemblerSimulation.Result selected(CraftingAssemblerSimulation simulation,
                                                               ICraftingInventory inventory, boolean allowMissing) {
        var result = simulation.select(inventory, allowMissing);
        assertNotNull(result);
        return result;
    }

    @Test
    void recipeEvaluationIsSharedWithinOneCalculationButNotWithLaterCalculationsOrExecution() {
        var f = new Fixture();
        var returning = new AtomicBoolean(true);
        var rule = f.rule("calculation_reuse", item(Items.CARROT), false, new Slot[]{tool()},
            grid -> returning.get() ? at(grid, 0, damage(0)) : remaining(grid));
        f.stock(damage(0), 1);
        var calculation = f.net.calculation(rule.output.what(), 1);
        materials(calculation.assemblerSimulation(rule.pattern).defaultRemainders(), damage(0), 1);
        rule.callbacks.set(0);
        var first = selected(calculation.assemblerSimulation(rule.pattern),
            new NetworkCraftingSimulationState(f.net.stock), false);
        assertFalse(calculation.assemblerSimulation(rule.pattern).hasFixedResultWithoutRemainders());
        assertEquals(0, rule.callbacks.get(), "selection and replay validation should reuse the encoded evaluation");
        returning.set(false);
        var later = f.net.calculation(rule.output.what(), 1);
        assertTrue(later.assemblerSimulation(rule.pattern).hasFixedResultWithoutRemainders());
        assertTrue(rule.callbacks.get() > 0, "a new calculation must evaluate the recipe again");
        materials(first.returned(), damage(0), 1);
        rule.callbacks.set(0);
        var returned = new KeyCounter();
        assertNotNull(CraftingCpuHelper.extractPatternInputs(rule.pattern,
            new NetworkCraftingSimulationState(f.net.stock), CraftingTestNetwork.world(),
            new KeyCounter(), returned, 1));
        assertTrue(returned.isEmpty());
        assertTrue(rule.callbacks.get() > 0, "actual execution must evaluate current recipe behavior independently");
    }

    @Test
    void scratchReuseResetsDestructiveAdaptersAndKeepsEarlierResultsIndependent() {
        var f = new Fixture();
        var rule = f.rule("destructive_adapter", item(Items.CARROT), true, new Slot[]{tool()},
            grid -> at(grid, 0, AEItemKey.of(grid.getStackInSlot(0))));
        var adapter = (IAssemblerPattern) Proxy.newProxyInstance(IAssemblerPattern.class.getClassLoader(),
            new Class<?>[]{IAssemblerPattern.class}, (proxy, method, args) -> {
                if (method.getName().equals("fillCraftingGrid")) {
                    var table = (KeyCounter[]) args[0];
                    assertEquals(1, CraftingTestNetwork.total(table[0]), "previous adapter consumption leaked into this grid");
                    var key = table[0].iterator().next().getKey();
                    ((IAssemblerPattern.CraftingGridAccessor) args[1]).set(0, ((AEItemKey) key).toStack());
                    table[0].remove(key, 1);
                    return null;
                }
                if (method.getName().equals("assemble")) {
                    assertTrue(((InventoryCrafting) args[0]).getStackInSlot(8).isEmpty(), "an old empty-slot write survived");
                }
                var result = method.invoke(rule.pattern, args);
                if (method.getName().equals("getRemainingItems")) {
                    ((InventoryCrafting) args[0]).setInventorySlotContents(8, item(Items.STICK).toStack());
                }
                return result;
            });
        f.stock(damage(0), 1);
        f.stock(damage(7), 1);
        var inventory = new NetworkCraftingSimulationState(f.net.stock);
        var simulation = new CraftingAssemblerSimulation(adapter, CraftingTestNetwork.world());
        var first = selected(simulation, inventory, false);
        materials(first.consumed(), damage(0), 1);
        inventory.extract(damage(0), 1, Actionable.MODULATE);
        inventory.insert(damage(8), 1, Actionable.MODULATE);
        materials(selected(simulation, inventory, false).returned(), damage(7), 1);
        materials(first.consumed(), damage(0), 1);
        materials(first.returned(), damage(0), 1);
        materials(first.output(), rule.output.what(), 1, damage(0), 1);
    }

    @Test
    void repeatedSelectionTracksStockCountsNewVariantsAndMissingMode() {
        var f = new Fixture();
        var rule = f.jointRule("cached_pair", item(Items.CARROT), new Slot[]{tool(), tool()},
            grid -> grid.getStackInSlot(0).getItemDamage() == grid.getStackInSlot(1).getItemDamage(), grid -> {
                var returned = remaining(grid);
                returned.set(0, grid.getStackInSlot(0).copy());
                returned.set(1, grid.getStackInSlot(1).copy());
                return returned;
            });
        f.stock(damage(0), 2);
        var inventory = new NetworkCraftingSimulationState(f.net.stock);
        var simulation = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        materials(selected(simulation, inventory, false).consumed(), damage(0), 2);
        rule.callbacks.set(0);
        for (int repeat = 0; repeat < 8; repeat++) {
            materials(selected(simulation, inventory, false).consumed(), damage(0), 2);
        }
        assertEquals(0, rule.callbacks.get(), "an unchanged grid choice must not repeat recipe callbacks");
        inventory.extract(damage(0), 1, Actionable.MODULATE);
        assertNull(simulation.select(inventory, false), "the same variants with less stock cannot fill both slots");
        materials(selected(simulation, inventory, true).consumed(), damage(0), 2);
        assertNull(simulation.select(inventory, false), "missing-mode choices cannot supply real stock");
        inventory.insert(damage(7), 2, Actionable.MODULATE);
        materials(selected(simulation, inventory, false).consumed(), damage(7), 2);
    }

    @Test
    void fullyStockedMissingModeSharesItsExhaustiveChoiceWithRealStockMode() {
        var f = new Fixture();
        var rule = f.jointRule("cached_stocked_choices", item(Items.CARROT), new Slot[]{tool(), tool()},
            grid -> true, grid -> {
                var returned = remaining(grid);
                returned.set(0, grid.getStackInSlot(0).copy());
                returned.set(1, grid.getStackInSlot(1).copy());
                return returned;
            });
        // More grids than the per-grid result cache holds, so a second search would repeat callbacks.
        for (int variant = 0; variant < 17; variant++) f.stock(damage(variant), 2);
        var inventory = new NetworkCraftingSimulationState(f.net.stock);
        var simulation = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        materials(selected(simulation, inventory, true).consumed(), damage(0), 2);
        rule.callbacks.set(0);
        materials(selected(simulation, inventory, false).consumed(), damage(0), 2);
        assertEquals(0, rule.callbacks.get(), "the same fully stocked choice must not repeat an exhaustive search");
    }

    @Test
    void missingModeTracksEncodedStockEvenWhenFuzzyEnumerationOmitsIt() {
        var f = new Fixture();
        var rule = f.jointRule("cached_encoded_stock", item(Items.CARROT), new Slot[]{tool(), tool()},
            grid -> true, grid -> {
                var returned = remaining(grid);
                for (int slot = 0; slot < 2; slot++) {
                    if (grid.getStackInSlot(slot).getItemDamage() == 0)
                        returned.set(slot, grid.getStackInSlot(slot).copy());
                }
                return returned;
            });
        f.stock(damage(0), 2);
        f.stock(damage(7), 2);
        var inventory = new NetworkCraftingSimulationState(f.net.stock);
        var partialEnumeration = new ICraftingInventory() {
            public void insert(AEKey key, long amount, Actionable mode) {
                inventory.insert(key, amount, mode);
            }

            public long extract(AEKey key, long amount, Actionable mode) {
                return inventory.extract(key, amount, mode);
            }

            public Iterable<AEKey> findFuzzyTemplates(AEKey key) {
                return List.of(damage(7));
            }
        };
        var simulation = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        materials(selected(simulation, partialEnumeration, true).consumed(), damage(0), 2);
        inventory.extract(damage(0), 2, Actionable.MODULATE);
        materials(selected(simulation, partialEnumeration, true).consumed(), damage(7), 2);
    }

    @ParameterizedTest
    @ValueSource(ints = {8, 64})
    void aValidJointCombinationAtTheEndOfTheCandidateSetIsStillUsable(int alternatives) throws Exception {
        var f = new Fixture();
        var rule = f.jointRule("late_joint_combination", item(Items.CARROT), new Slot[]{tool(), tool()}, grid -> {
            int a = grid.getStackInSlot(0).getItemDamage();
            int b = grid.getStackInSlot(1).getItemDamage();
            // Every variant works alone against the encoded 0,0 grid. With the actual inventory only N,N works.
            return a == 0 || b == 0 || a == alternatives && b == alternatives;
        }, grid -> {
            var out = remaining(grid);
            out.set(0, grid.getStackInSlot(0).copy());
            out.set(1, grid.getStackInSlot(1).copy());
            return out;
        });
        for (int state = 1; state <= alternatives; state++) f.stock(damage(state), 2);
        assertTrue(f.reachable(f.net.stock, rule.output.what(), 1));
        var plan = f.net.plan(rule.output.what(), 1);
        assertAll(
            () -> complete(f.net, plan, rule.output.what(), 1),
            () -> materials(plan.usedItems(), damage(alternatives), 2),
            () -> f.assertExecutable(plan),
            () -> f.assertTree(plan),
            () -> assertNotNull(CraftingCpuHelper.extractPatternInputs(rule.pattern,
                new NetworkCraftingSimulationState(f.net.stock), CraftingTestNetwork.world(),
                new KeyCounter(), new KeyCounter(), 1), "CPU must find the independently verified matching pair"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void thirdPartyCondensedInputsMayUseDifferentVariantsWithinTheirMultiplier(boolean mixed) {
        var f = new Fixture();
        var rule = f.rule("condensed_adapter", item(Items.CARROT), true, new Slot[]{tool(), tool()}, grid -> {
            var out = remaining(grid);
            out.set(0, grid.getStackInSlot(0).copy());
            out.set(1, grid.getStackInSlot(1).copy());
            return out;
        });
        var input = new IPatternDetails.IInput() {
            public GenericStack[] possibleInputs() {
                return new GenericStack[]{new GenericStack(damage(0), 1)};
            }

            public long getMultiplier() {
                return 2;
            }

            public boolean isValid(AEKey key, World world) {
                return key instanceof AEItemKey item && item.getItem() == Items.WOODEN_PICKAXE;
            }

            public AEKey getRemainingKey(AEKey key) {
                return key;
            }
        };
        var adapter = (IAssemblerPattern) Proxy.newProxyInstance(IAssemblerPattern.class.getClassLoader(),
            new Class<?>[]{IAssemblerPattern.class}, (proxy, method, args) -> {
                if (method.getName().equals("getInputs")) return new IPatternDetails.IInput[]{input};
                if (method.getName().equals("fillCraftingGrid")) {
                    var table = (KeyCounter[]) args[0];
                    var grid = (IAssemblerPattern.CraftingGridAccessor) args[1];
                    for (int slot = 0; slot < 2; slot++) {
                        AEKey selected = null;
                        for (var entry : table[0])
                            if (entry.getLongValue() > 0) {
                                selected = entry.getKey();
                                break;
                            }
                        assertNotNull(selected, "adapter needs two physical items");
                        grid.set(slot, ((AEItemKey) selected).toStack());
                        table[0].remove(selected, 1);
                    }
                    return null;
                }
                return method.invoke(rule.pattern, args);
            });
        f.stock(damage(1), mixed ? 1 : 2);
        if (mixed) f.stock(damage(2), 1);
        assertTrue(f.reachable(f.net.stock, rule.output.what(), 1));
        var outputs = new KeyCounter();
        var returns = new KeyCounter();
        var table = CraftingCpuHelper.extractPatternInputs(adapter, new NetworkCraftingSimulationState(f.net.stock),
            CraftingTestNetwork.world(), outputs, returns, 1);
        assertNotNull(table, "IInput multiplier counts templates, not a demand for identical variants");
        var grid = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, 3, 3);
        adapter.fillCraftingGrid(table, grid::setInventorySlotContents);
        assertTrue(rule.recipe.matches(grid, CraftingTestNetwork.world()));
        materials(returns, damage(1), mixed ? 1 : 2, damage(2), mixed ? 1 : 0);

        var budget = new CraftingAssemblerDispatch.Budget();
        budget.reset();
        var inventory = new NetworkCraftingSimulationState(f.net.stock);
        var dispatch = new CraftingAssemblerDispatch(adapter, null);
        var chosen = dispatch.prepare(inventory, CraftingTestNetwork.world(), 8, 8, 0, budget);
        assertNotNull(chosen);
        assertEquals(1, chosen.copies());
        var returned = new KeyCounter();
        var selected = chosen.extract(adapter, inventory, 1, new KeyCounter(), returned);
        assertNotNull(selected);
        materials(selected[0], damage(1), mixed ? 1 : 2, damage(2), mixed ? 1 : 0);
        materials(returned, damage(1), mixed ? 1 : 2, damage(2), mixed ? 1 : 0);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void aPartialExtractionRestoresEarlierSlotsAndDoesNotPublishReturns(int failingSlot) {
        var f = new Fixture();
        var apple = item(Items.APPLE);
        var bowl = item(Items.BOWL);
        var rule = f.rule("partial_extract", item(Items.CARROT), false,
            new Slot[]{exact(apple), exact(damage(0)), exact(bowl)}, grid -> at(grid, 1, damage(0)));
        for (var key : new AEKey[]{apple, damage(0), bowl}) f.stock(key, 2);
        var inventory = new NetworkCraftingSimulationState(f.net.stock);
        var faulty = new ICraftingInventory() {
            int slot;

            public void insert(AEKey key, long amount, Actionable mode) {
                inventory.insert(key, amount, mode);
            }

            public long extract(AEKey key, long amount, Actionable mode) {
                return inventory.extract(key, mode == Actionable.MODULATE && slot++ == failingSlot ? amount - 1 : amount, mode);
            }

            public Iterable<AEKey> findFuzzyTemplates(AEKey key) {
                return inventory.findFuzzyTemplates(key);
            }
        };
        var outputs = new KeyCounter();
        var returns = new KeyCounter();
        outputs.add(item(Items.STICK), 7);
        returns.add(item(Items.STICK), 9);
        assertNull(CraftingCpuHelper.extractPatternInputs(rule.pattern, faulty, CraftingTestNetwork.world(), outputs, returns, 2));
        for (var key : new AEKey[]{apple, damage(0), bowl}) assertEquals(2, inventory.getAvailableAmount(key));
        materials(outputs, item(Items.STICK), 7);
        materials(returns, item(Items.STICK), 9);
    }
}
