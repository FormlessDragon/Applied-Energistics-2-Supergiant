package ae2.crafting;

import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.stacks.AEItemKey;
import ae2.crafting.pattern.AECraftingPattern;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.atomic.AtomicBoolean;

import static ae2.crafting.CraftingRemainderFixtures.Fixture;
import static ae2.crafting.CraftingRemainderFixtures.Slot;
import static ae2.crafting.CraftingRemainderFixtures.at;
import static ae2.crafting.CraftingRemainderFixtures.exact;
import static ae2.crafting.CraftingRemainderFixtures.item;
import static ae2.crafting.CraftingTestNetwork.crafts;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingAssemblerSharedInputTest extends CraftingRecipeTestSupport {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fullyStockedGridNeverOpensVariantGroups(boolean substitutions) {
        var f = new Fixture();
        var input = item(Items.APPLE);
        var rule = f.rule("stocked_grid", item(Items.CARROT), substitutions,
            new Slot[]{exact(input)}, CraftingRemainderFixtures::remaining);
        f.stock(input, 4);
        var stock = new InputMatchingTest.Inventory(f.net.stock);
        var simulation = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        var selected = simulation.select(stock, false, 4);
        org.junit.jupiter.api.Assertions.assertNotNull(selected);
        assertEquals(0, stock.groups);
    }

    @ParameterizedTest
    @CsvSource({"1,7", "1,6", "3,21", "3,17", "10000,70000"})
    void nineSlotFluidSubstitutingPatternSharesDustWithItsComponent(int count, int stock) {
        var f = new Fixture();
        var raw = item(Items.STICK);
        var dust = item(Items.PAPER);
        var component = item(Items.APPLE);
        var processor = item(Items.GOLD_INGOT);
        var glass = item(Items.DIAMOND);
        var target = item(Items.CARROT);
        var maker = f.rule("dust", dust, false, new Slot[]{exact(raw)}, CraftingRemainderFixtures::remaining);
        var part = f.rule("part", component, false, new Slot[]{exact(dust)}, CraftingRemainderFixtures::remaining);
        var d = exact(dust);
        var c = exact(component);
        var rule = f.rule("storage_component", target, false,
            new Slot[]{d, exact(processor), d, c, exact(glass), c, d, c, d}, CraftingRemainderFixtures::remaining);
        var inputs = new ItemStack[9];
        for (int slot = 0; slot < inputs.length; slot++) inputs[slot] = rule.slots[slot].encoded().toStack();
        var encoded = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(encoded, rule.recipe, inputs, target.toStack(), false, true);
        f.net.removePattern(rule.pattern);
        var root = f.net.addPattern(new AECraftingPattern(AEItemKey.of(encoded), CraftingTestNetwork.world()), 0);
        f.stock(raw, stock);
        f.stock(processor, count);
        f.stock(glass, count);
        var plan = f.net.plan(target, count);
        materials(plan.usedItems(), raw, stock, processor, count, glass, count);
        materials(plan.missingItems(), raw, 7L * count - stock);
        assertEquals(7L * count, crafts(plan, maker.pattern));
        assertEquals(3L * count, crafts(plan, part.pattern));
        assertEquals(count, crafts(plan, root));
    }

    @Test
    void rejectedIntermediateOnlyLeavesItsUnstockedShareMissing() throws Exception {
        var f = new Fixture();
        var a = item(Items.PAPER);
        var b = item(Items.APPLE);
        var target = item(Items.CARROT);
        var enabled = new AtomicBoolean(true);
        var broken = f.jointRule("rejected_part", a, new Slot[]{exact(item(Items.STICK))},
            grid -> enabled.get(), CraftingRemainderFixtures::remaining);
        var root = f.rule("uses_part", target, false, new Slot[]{exact(a), exact(b)}, CraftingRemainderFixtures::remaining);
        f.stock(a, 1);
        f.stock(b, 3);
        f.stock(item(Items.STICK), 2);
        complete(f.net, f.net.plan(target, 3), target, 3);
        enabled.set(false);
        var plan = f.net.plan(target, 3);
        assertTrue(plan.simulation());
        materials(plan.usedItems(), a, 1, b, 3);
        materials(plan.missingItems(), a, 2);
        assertEquals(3, crafts(plan, root.pattern));
        assertEquals(0, crafts(plan, broken.pattern));
        f.assertExecutable(plan);
        f.assertTree(plan);
    }

    @Test
    void rejectedPreferredPatternDoesNotHideMissingMaterialsForAValidAlternative() throws Exception {
        var f = new Fixture();
        var target = item(Items.CARROT);
        var enabled = new AtomicBoolean(true);
        var preferred = f.jointRule("disabled", target, new Slot[]{exact(item(Items.PAPER))},
            grid -> enabled.get(), CraftingRemainderFixtures::remaining);
        var usable = f.rule("usable", target, false, new Slot[]{exact(item(Items.APPLE))}, CraftingRemainderFixtures::remaining);
        enabled.set(false);
        var plan = f.net.plan(target, 2);
        materials(plan.missingItems(), item(Items.APPLE), 2);
        assertEquals(0, crafts(plan, preferred.pattern));
        assertEquals(2, crafts(plan, usable.pattern));
        f.assertExecutable(plan);
        f.assertTree(plan);
    }

    @ParameterizedTest
    @CsvSource({"1,0,2", "1,1,1", "1,0,1", "2,0,4", "2,1,2", "3,0,6"})
    void siblingMayConsumeTheSameMaterialAsTheFinalGrid(int count, int stored, int rawCount) throws Exception {
        for (int order = 0; order < 2; order++) {
            var f = new Fixture();
            var raw = item(Items.STICK);
            var a = item(order == 0 ? Items.APPLE : Items.PAPER);
            var b = item(order == 0 ? Items.PAPER : Items.APPLE);
            var target = item(Items.CARROT);
            var first = f.rule("shared_first", a, false, new Slot[]{exact(raw)}, CraftingRemainderFixtures::remaining);
            var sibling = f.rule("shared_sibling", b, false, new Slot[]{exact(a)}, CraftingRemainderFixtures::remaining);
            var root = f.rule("shared_final", target, true, new Slot[]{exact(a), exact(b)}, CraftingRemainderFixtures::remaining);
            f.stock(raw, rawCount);
            if (stored > 0) f.stock(a, stored);
            var before = amounts(f.net.stock);
            for (int run = 0; run < 2; run++) {
                var plan = f.net.plan(target, count);
                int needed = count * 2 - stored;
                assertEquals(needed, crafts(plan, first.pattern));
                assertEquals(count, crafts(plan, sibling.pattern));
                assertEquals(count, crafts(plan, root.pattern));
                materials(plan.usedItems(), raw, rawCount, a, stored);
                materials(plan.missingItems(), raw, needed - rawCount);
                assertEquals(needed > rawCount, plan.simulation());
                assertEquals(before, amounts(f.net.stock));
                f.assertExecutable(plan);
                f.assertTree(plan);
            }
            if (count > 1) {
                var less = f.net.plan(target, count + 1, CalculationStrategy.CRAFT_LESS);
                complete(f.net, less, target, (stored + rawCount) / 2);
                f.assertExecutable(less);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void returnedInputCanStillBeSharedWithTheFinalGrid(boolean preStocked) throws Exception {
        var f = new Fixture();
        var raw = item(Items.STICK);
        var tool = item(Items.PAPER);
        var sibling = item(Items.APPLE);
        var target = item(Items.CARROT);
        var maker = f.rule("shared_tool", tool, false, new Slot[]{exact(raw)}, CraftingRemainderFixtures::remaining);
        f.rule("shared_tool_user", sibling, false, new Slot[]{exact(tool)}, grid -> at(grid, 0, tool));
        f.rule("shared_tool_final", target, true, new Slot[]{exact(tool), exact(sibling)}, CraftingRemainderFixtures::remaining);
        f.stock(preStocked ? tool : raw, 1);
        var plan = f.net.plan(target, 1);
        complete(f.net, plan, target, 1);
        assertEquals(preStocked ? 0 : 1, crafts(plan, maker.pattern));
        materials(plan.usedItems(), preStocked ? tool : raw, 1);
        f.assertExecutable(plan);
        f.assertTree(plan);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5})
    void threeDependentInputsCanBeAcquiredInAnyOrder(int permutation) throws Exception {
        var f = new Fixture();
        var keys = new AEItemKey[]{item(Items.APPLE), item(Items.PAPER), item(Items.BREAD)};
        var a = keys[permutation / 2];
        var b = keys[(permutation / 2 + 1 + permutation % 2) % 3];
        var c = keys[(permutation / 2 + 2 - permutation % 2) % 3];
        var raw = item(Items.STICK);
        var target = item(Items.CARROT);
        var first = f.rule("chain_first", a, false, new Slot[]{exact(raw)}, CraftingRemainderFixtures::remaining);
        var middle = f.rule("chain_middle", b, false, new Slot[]{exact(a)}, CraftingRemainderFixtures::remaining);
        f.rule("chain_last", c, false, new Slot[]{exact(b)}, CraftingRemainderFixtures::remaining);
        f.rule("chain_final", target, true, new Slot[]{exact(a), exact(b), exact(c)}, CraftingRemainderFixtures::remaining);
        f.stock(raw, 3);
        assertTrue(f.reachable(f.net.stock, target, 1));
        var plan = f.net.plan(target, 1);
        complete(f.net, plan, target, 1);
        materials(plan.usedItems(), raw, 3);
        assertEquals(3, crafts(plan, first.pattern));
        assertEquals(2, crafts(plan, middle.pattern));
        f.assertExecutable(plan);
        f.assertTree(plan);
    }
}
