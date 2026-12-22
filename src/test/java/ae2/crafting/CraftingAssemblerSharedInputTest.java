package ae2.crafting;

import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.me.service.CraftingService;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.item.crafting.ShapelessRecipes;
import net.minecraft.util.NonNullList;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;

import static ae2.crafting.CraftingRemainderFixtures.Fixture;
import static ae2.crafting.CraftingRemainderFixtures.Slot;
import static ae2.crafting.CraftingRemainderFixtures.at;
import static ae2.crafting.CraftingRemainderFixtures.charge;
import static ae2.crafting.CraftingRemainderFixtures.exact;
import static ae2.crafting.CraftingRemainderFixtures.item;
import static ae2.crafting.CraftingRemainderFixtures.variant;
import static ae2.crafting.CraftingTestNetwork.crafts;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingAssemblerSharedInputTest extends CraftingRecipeTestSupport {
    @Test
    @Timeout(30)
    void unrelatedMetadataDoesNotHandOffOncePerStoredVariant() throws Exception {
        var f = new Fixture();
        var target = item(Items.CLOCK);
        var red = new ItemStack(Items.DYE, 1, 1);
        var recipe = new ShapelessRecipes("", target.toStack(), NonNullList.from(Ingredient.EMPTY, Ingredient.fromStacks(red)));
        recipe.setRegistryName("ae2_planning_test", "unrelated_dye_variants");
        ForgeRegistries.RECIPES.register(recipe);
        var encoded = new ItemStack(Items.PAPER);
        var slots = new ItemStack[9];
        slots[0] = red;
        AECraftingPattern.encode(encoded, recipe, slots, target.toStack(), true, false);
        f.net.addPattern(new AECraftingPattern(AEItemKey.of(encoded), CraftingTestNetwork.world()), 0);
        for (int i = 0; i < 512; i++) {
            var other = new ItemStack(Items.DYE, 1, 2);
            other.setStackDisplayName("unrelated" + i);
            f.stock(AEItemKey.of(other), 1);
        }
        f.stock(AEItemKey.of(red), 5);
        var plan = planWithBoundedHandoffs(f, target, 5);
        materials(plan.usedItems(), AEItemKey.of(red), 5);
        assertEquals(0, plan.attemptMetrics().localPatternPlans());
    }

    @Test
    @Timeout(30)
    void coldVariantsAreValidatedInBatchesOnTheTickThread() throws Exception {
        var f = new Fixture();
        var target = item(Items.CARROT);
        var paper = variant(item(Items.PAPER), key -> key.is(Items.PAPER), Items.PAPER);
        var rule = f.rule("many_variants", target, true, new Slot[]{paper}, CraftingRemainderFixtures::remaining);
        for (int i = 1; i <= 512; i++) f.stock(charge(i), 1);
        var plan = planWithBoundedHandoffs(f, target, 1);
        assertEquals(1, crafts(plan, rule.pattern));
        assertEquals(1, plan.usedItems().size());
        f.assertExecutable(plan);
    }

    @Test
    @Timeout(30)
    void waitingForThreeComponentsDoesNotScheduleARecipeCallbackEveryPass() throws Exception {
        var f = new Fixture();
        var raw = item(Items.STICK);
        var component = item(Items.BOOK);
        var target = item(Items.CARROT);
        var replacement = item(Items.GOLDEN_APPLE);
        var choice = variant(item(Items.APPLE), key -> key.is(Items.APPLE) || key.is(Items.GOLDEN_APPLE),
            Items.APPLE, Items.GOLDEN_APPLE);
        var part = exact(component);
        f.rule("make_component", component, false, new Slot[]{exact(raw)}, CraftingRemainderFixtures::remaining);
        f.rule("assemble_three", target, true, new Slot[]{choice, part, part, part}, CraftingRemainderFixtures::remaining);
        f.stock(raw, 768);
        f.stock(replacement, 256);
        var plan = planWithBoundedHandoffs(f, target, 256);
        materials(plan.usedItems(), raw, 768, replacement, 256);
    }

    private static CraftingPlan planWithBoundedHandoffs(Fixture f, AEItemKey target, int amount) throws Exception {
        var listener = new CraftingPerformanceListener() {
            long handoffs;

            public boolean isEnabled() {
                return true;
            }

            public void count(String name, long amount) {
                if (name.equals("mainThreadHandoffs")) handoffs += amount;
            }
        };
        var job = f.net.calculation(target, amount, listener);
        var task = new FutureTask<>(job::run);
        Thread.ofPlatform().daemon().start(task);
        while (!task.isDone()) job.simulateFor(Integer.MAX_VALUE);
        var plan = (CraftingPlan) task.get();
        complete(f.net, plan, target, amount);
        assertTrue(listener.handoffs > 0 && listener.handoffs < 64, "tick-thread handoffs: " + listener.handoffs);
        return plan;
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
        assertEquals(0, ((CraftingPlan) plan).attemptMetrics().localPatternPlans(),
            "Enabling fluid substitution on a grid with no fluid slots must not force local planning");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 3, 500})
    void repeatedIngredientDeclarationsDoNotMultiplyDemandAlongAChain(int stock) {
        var f = new Fixture();
        var chain = new AEItemKey[]{item(Items.CLOCK), item(Items.COMPASS), item(Items.BOOK), item(Items.BRICK),
            item(Items.FIRE_CHARGE), item(Items.SLIME_BALL), item(Items.EMERALD), item(Items.IRON_INGOT)};
        for (int i = 0; i < chain.length - 1; i++) {
            f.rule("chain_" + i, chain[i], true, new Slot[]{exact(chain[i + 1])}, CraftingRemainderFixtures::remaining);
        }
        var raw = chain[chain.length - 1];
        f.stock(raw, stock);
        for (int attempt = 0; attempt < 2; attempt++) {
            var plan = (CraftingPlan) f.net.plan(chain[0], 5);
            materials(plan.usedItems(), raw, Math.min(stock, 5));
            materials(plan.missingItems(), raw, Math.max(0, 5 - stock));
            for (int i = 0, size = f.rules.size(); i < size; i++) assertEquals(5, crafts(plan, f.rules.get(i).pattern));
            assertEquals(0, plan.attemptMetrics().localPatternPlans());
        }
    }

    @Test
    void alternativeReturnedByASiblingDoesNotRequireTheUnrelatedShortageToDisappear() throws Exception {
        var f = new Fixture();
        var raw = item(Items.IRON_INGOT);
        var part = item(Items.COMPASS);
        var other = item(Items.REDSTONE);
        var substitute = item(Items.BRICK);
        var target = item(Items.CLOCK);
        var input = variant(item(Items.BOOK), key -> key.is(Items.BOOK) || key.is(Items.BRICK), Items.BOOK, Items.BRICK);
        f.rule("returns_variant", part, false, new Slot[]{exact(raw)}, grid -> at(grid, 0, substitute));
        var consumer = f.rule("returned_variant", target, true, new Slot[]{input, exact(part), exact(other)},
            CraftingRemainderFixtures::remaining);
        f.stock(raw, 3);
        var returned = (CraftingPlan) f.net.plan(target, 3);
        materials(returned.missingItems(), other, 3);
        materials(returned.usedItems(), raw, 3);
        materials(returned.inputAllocations().get(consumer.pattern), substitute, 3, part, 3, other, 3);
        f.assertTree(returned);

        var net = new CraftingTestNetwork();
        var encoded = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(encoded, List.of(new GenericStack(raw, 1)),
            List.of(new GenericStack(part, 1), new GenericStack(substitute, 1)));
        net.addPattern(new AEProcessingPattern(AEItemKey.of(encoded)), 0);
        net.addPattern(consumer.pattern, 0);
        net.store(raw, 3);
        var byproduct = (CraftingPlan) net.plan(target, 3);
        materials(byproduct.missingItems(), other, 3);
        materials(byproduct.usedItems(), raw, 3);
        materials(byproduct.inputAllocations().get(consumer.pattern), substitute, 3, part, 3, other, 3);
    }

    @Test
    void absentAlternativesStayInTheSnapshotButNotInTheMaterialDemand() throws Exception {
        var f = new Fixture();
        var target = item(Items.CARROT);
        var first = item(Items.APPLE);
        var second = item(Items.GOLDEN_APPLE);
        var oneOf = variant(first, key -> key.equals(first) || key.equals(second), Items.APPLE, Items.GOLDEN_APPLE);
        f.rule("apple_variants", target, true, new Slot[]{oneOf, oneOf}, CraftingRemainderFixtures::remaining);
        for (int i = 0; i < 520; i++) f.net.store("filler_" + i, 1);
        f.stock(first, 1);
        var initial = (CraftingPlan) f.net.plan(target, 1);
        materials(initial.missingItems(), first, 1);
        assertEquals(0, initial.attemptMetrics().localPatternPlans());

        f.stock(second, 1);
        var service = (CraftingService) f.net.grid().getCraftingService();
        var closure = service.peekSimulationClosure(target);
        assertTrue(closure.keys().contains(second));
        var check = closure.check(1, f.net.stock);
        assertTrue(check.subset().contains(second));
        assertFalse(check.guaranteedMissing());
        var mixed = f.net.plan(target, 1);
        complete(f.net, mixed, target, 1);
        materials(mixed.usedItems(), first, 1, second, 1);
        f.assertTree(mixed);

        f.stock(second, 0);
        var depleted = (CraftingPlan) f.net.plan(target, 1);
        materials(depleted.missingItems(), first, 1);
        assertEquals(0, depleted.attemptMetrics().localPatternPlans());
    }

    @Test
    void cachedSingleCandidateGridStillFindsNewStockAndCraftableVariants() throws Exception {
        var f = new Fixture();
        var target = item(Items.CARROT);
        var encoded = item(Items.PAPER);
        var alternative = charge(7);
        var slot = variant(encoded, key -> key.getItem() == Items.PAPER, Items.PAPER);
        f.rule("paper_variant", target, true, new Slot[]{slot, slot}, CraftingRemainderFixtures::remaining);
        // Force subsequent requests to snapshot only materials in the cached graph.
        for (int i = 0; i < 520; i++) f.net.store("unrelated_" + i, 1);
        f.stock(encoded, 1);
        var initial = (CraftingPlan) f.net.plan(target, 1);
        materials(initial.missingItems(), encoded, 1);
        assertEquals(0, initial.attemptMetrics().localPatternPlans());
        f.stock(alternative, 1);
        var mixed = f.net.plan(target, 1);
        complete(f.net, mixed, target, 1);
        materials(mixed.usedItems(), encoded, 1, alternative, 1);
        f.assertTree(mixed);

        f.stock(alternative, 0);
        var raw = item(Items.STICK);
        var provider = f.rule("paper_producer", alternative, false, new Slot[]{exact(raw)}, CraftingRemainderFixtures::remaining);
        f.stock(raw, 1);
        var crafted = f.net.plan(target, 1);
        complete(f.net, crafted, target, 1);
        materials(crafted.usedItems(), encoded, 1, raw, 1);
        assertEquals(1, crafts(crafted, provider.pattern));
        f.assertTree(crafted);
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
