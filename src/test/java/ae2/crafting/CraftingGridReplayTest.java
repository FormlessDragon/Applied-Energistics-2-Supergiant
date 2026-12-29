package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.core.AEConfig;
import ae2.core.localization.PlayerMessages;
import ae2.crafting.pattern.AEProcessingPattern;

import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static ae2.crafting.CraftingRemainderFixtures.Fixture;
import static ae2.crafting.CraftingRemainderFixtures.Slot;
import static ae2.crafting.CraftingRemainderFixtures.at;
import static ae2.crafting.CraftingRemainderFixtures.damage;
import static ae2.crafting.CraftingRemainderFixtures.exact;
import static ae2.crafting.CraftingRemainderFixtures.item;
import static ae2.crafting.CraftingRemainderFixtures.tool;
import static ae2.crafting.CraftingRemainderFixtures.variant;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingGridReplayTest extends CraftingRecipeTestSupport {
    private int interval;

    @BeforeEach
    void uninterrupted() {
        interval = AEConfig.CRAFTING.craftingCalculationPausingInterval;
        AEConfig.CRAFTING.craftingCalculationPausingInterval = Integer.MAX_VALUE;
    }

    @AfterEach
    void restore() {
        AEConfig.CRAFTING.craftingCalculationPausingInterval = interval;
    }

    private static AEProcessingPattern processing(AEItemKey input, long count, AEItemKey output) {
        var encoded = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(encoded, List.of(new GenericStack(input, count)), List.of(new GenericStack(output, 1)));
        return new AEProcessingPattern(AEItemKey.of(encoded));
    }

    private static void processing(Fixture f, Item input, Item output, Item returned) {
        var encoded = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(encoded, List.of(new GenericStack(item(input), 1)),
            List.of(new GenericStack(item(output), 1), new GenericStack(item(returned), 1)));
        f.net.addPattern(new AEProcessingPattern(AEItemKey.of(encoded)), 1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void repairingACycleDoesNotResurrectARejectedTool(boolean substitute) throws InterruptedException {
        var f = new Fixture();
        var tool = item(Items.IRON_PICKAXE);
        var target = item(Items.COMPASS);
        var rule = f.rule("repair_tool", tool, substitute, new Slot[]{exact(item(Items.DIAMOND))},
            CraftingRemainderFixtures::remaining);
        f.rule("repair_parent", target, false, new Slot[]{exact(tool), exact(item(Items.CLOCK)), exact(item(Items.BRICK))},
            CraftingRemainderFixtures::remaining);
        processing(f, Items.CARROT, Items.BRICK, Items.COAL);
        processing(f, Items.COAL, Items.CLOCK, Items.CARROT);
        f.stock(item(Items.COAL), 1);
        f.stock(item(Items.DIAMOND), 2);
        var clean = f.net.plan(target, 2);
        assertFalse(clean.simulation());
        assertEquals(2, clean.patternTimes().getLong(rule.pattern));

        var template = rule.recipe.getRecipeOutput();
        template.setTagInfo("chiseldata", new NBTTagCompound());
        try {
            var partial = (CraftingPlan) f.net.plan(target, 2);
            materials(partial.missingItems(), tool, 2);
            assertFalse(partial.patternTimes().containsKey(rule.pattern));
            assertEquals(PlayerMessages.CraftingGridOutputMismatch, partial.unavailableReason(tool).getDiagnosticReason());
            assertTrue(CraftingCpuReplay.runs(partial, f.net.calculation(target, 2)));
            assertEquals(0, partial.usedItems().get(item(Items.DIAMOND)));
        } finally {
            template.setTagCompound(null);
        }
        assertFalse(f.net.plan(target, 2).simulation());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRejectedDefaultDoesNotExcludeAValidReplacementOrOtherProducer(boolean byproduct) throws InterruptedException {
        var f = new Fixture();
        var target = item(Items.COMPASS);
        var tool = item(Items.IRON_PICKAXE);
        if (byproduct) {
            processing(f, Items.COAL, Items.CLOCK, Items.CARROT);
            f.stock(item(Items.COAL), 1);
        }
        f.rule("repair_consumer", target, false, new Slot[]{exact(tool), byproduct ? exact(item(Items.CLOCK)) : null},
            CraftingRemainderFixtures::remaining);
        var partial = (CraftingPlan) f.net.plan(target, 1);
        materials(partial.missingItems(), tool, 1);
        var invalid = f.rule("repair_invalid", tool, false, new Slot[]{exact(item(Items.STICK))},
            CraftingRemainderFixtures::remaining);
        invalid.recipe.getRecipeOutput().setStackDisplayName("different");
        var replacement = f.jointRule("repair_substitute", tool,
            new Slot[]{variant(item(Items.APPLE), k -> true, Items.APPLE, Items.CARROT)},
            grid -> grid.getStackInSlot(0).getItem() == Items.CARROT, CraftingRemainderFixtures::remaining);
        if (!byproduct) f.stock(item(Items.CARROT), 1);
        f.stock(item(Items.STICK), 1);
        var calculation = f.net.calculation(target, 1);
        assertNull(calculation.assemblerSimulation(replacement.pattern).defaultRemainders());
        var repaired = CraftingPlanCompactor.repair(partial, calculation);
        assertFalse(repaired.simulation());
        assertFalse(repaired.patternTimes().containsKey(invalid.pattern));
        assertEquals(1, repaired.patternTimes().getLong(replacement.pattern));
        materials(repaired.usedItems(), item(byproduct ? Items.COAL : Items.CARROT), 1);
        assertTrue(CraftingCpuReplay.runs(repaired, calculation));
    }

    @Test
    void replayOfAnAlreadyInvalidTaskIdentifiesTheRejectedGrid() {
        var f = new Fixture();
        var rule = f.rule("replay_invalid", item(Items.CARROT), false, new Slot[]{exact(item(Items.APPLE))},
            CraftingRemainderFixtures::remaining);
        f.stock(item(Items.APPLE), 2);
        var plan = f.net.plan(rule.output.what(), 2);
        rule.recipe.getRecipeOutput().setStackDisplayName("observed_nbt");
        var calculation = f.net.calculation(rule.output.what(), 2);
        var failure = assertThrows(CraftingCalculationFailure.class, () -> CraftingCpuReplay.lacking(plan, calculation));
        assertEquals(PlayerMessages.CraftingRecipeStalledWithReason, failure.getMessageKey());
        var branch = (CraftBranchFailure) failure.getCause();
        assertEquals(PlayerMessages.CraftingGridOutputMismatch, branch.getDiagnosticReason());
        assertEquals(2, branch.getMissingAmount());
        assertTrue(branch.getMessage().contains("stage=cpu-replay-with-missing"));
        assertTrue(branch.getMessage().contains("recipeId=ae2_remainder_test:replay_invalid"));
        assertTrue(branch.getMessage().contains("expectedOutput="));
        assertTrue(branch.getMessage().contains("actualOutput="));
        assertTrue(branch.getMessage().contains("observed_nbt"));
    }

    private static final class Passes implements CraftingPerformanceListener {
        long visits, skipped;

        public boolean isEnabled() {
            return true;
        }

        public void count(String name, long amount) {
            if (name.equals("replayPasses")) visits += amount;
            if (name.equals("replaySkippedPasses")) skipped += amount;
        }
    }

    private static CraftingPlan plan(AEItemKey output, long amount, KeyCounter stock,
                                     Object2LongOpenHashMap<IPatternDetails> tasks) {
        return new CraftingPlan(new GenericStack(output, amount), 0, false, false, stock,
            KeyCounter.checked(), KeyCounter.checked(), 0, tasks, null, List.of(), null, new CraftingAttemptMetrics(), null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void twentyToOneProducerFeedsThreeSharedSlotsAcrossStockBoundaries(boolean substitutes) throws Exception {
        var f = new Fixture();
        var raw = item(Items.IRON_INGOT);
        var dust = item(Items.BRICK);
        var part = item(Items.COMPASS);
        var base = item(Items.APPLE);
        var other = item(Items.GOLDEN_APPLE);
        var container = item(Items.BOWL);
        var result = item(Items.CLOCK);
        var ingredient = substitutes ? variant(base, key -> key.equals(base) || key.equals(other),
            Items.APPLE, Items.GOLDEN_APPLE) : exact(base);
        var component = exact(part);
        var grid = f.rule("replay_shared_parts", result, substitutes,
            new Slot[]{component, component, component, ingredient}, g -> at(g, 3, container));
        long count = 1_000_003;
        long replacements = substitutes ? 345_679 : 0;
        var tasks = new Object2LongOpenHashMap<IPatternDetails>();
        tasks.put(processing(raw, 1, dust), 60 * count);
        tasks.put(processing(dust, 20, part), 3 * count);
        tasks.put(grid.pattern, count);
        var stock = KeyCounter.checked();
        stock.add(raw, 60 * count + 17);
        stock.add(base, count - replacements);
        if (substitutes) stock.add(other, replacements);
        var plan = plan(result, count, stock, tasks);
        var passes = new Passes();
        var job = f.net.calculation(result, count, passes);
        var required = CraftingCpuReplay.requiredStock(plan, job);
        assertNotNull(required);
        materials(required, raw, 60 * count, base, count - replacements, other, replacements);
        materials(plan.remainderAllocations().get(grid.pattern), container, count);
        if (substitutes) {
            materials(plan.inputAllocations().get(grid.pattern), part, 3 * count, base, count - replacements,
                other, replacements);
        }
        assertTrue(plan.dispatchOrder().isEmpty());
        assertTrue(passes.visits < 1024 && passes.skipped >= 60 * count - 1024,
            () -> "visits=" + passes.visits + ", skipped=" + passes.skipped);

        // A single missing unit in the last complete grid must not disappear in a compressed period.
        stock.set(raw, 60 * count - 1);
        assertNull(CraftingCpuReplay.requiredStock(plan(result, count, stock, tasks), f.net.calculation(result, count)));
    }

    @Test
    void lastGridReleasesItsSeedToAnotherTaskWithoutOverflowingTheOutput() throws Exception {
        var f = new Fixture();
        var raw = item(Items.IRON_INGOT);
        var seed = item(Items.STICK);
        var target = item(Items.GOLD_INGOT);
        var grid = f.rule("replay_shared_seed", target, false, new Slot[]{exact(seed), exact(raw)},
            g -> at(g, 0, seed));
        long count = Long.MAX_VALUE - 1;
        var tasks = new Object2LongOpenHashMap<IPatternDetails>();
        tasks.put(grid.pattern, count);
        tasks.put(processing(seed, 1, target), 1);
        tasks.put(processing(raw, 1, item(Items.BOOK)), 0);
        var stock = KeyCounter.checked();
        stock.add(raw, count);
        stock.add(seed, 1);
        var plan = plan(target, Long.MAX_VALUE, stock, tasks);
        var passes = new Passes();
        var required = CraftingCpuReplay.requiredStock(plan, f.net.calculation(target, Long.MAX_VALUE, passes));
        assertNotNull(required);
        materials(required, raw, count, seed, 1);
        materials(plan.remainderAllocations().get(grid.pattern), seed, count);
        assertTrue(passes.visits < 16 && passes.skipped >= count - 16);
    }

    @Test
    void alternatingReturnedToolsKeepBothRealAllocationsAndOnlyOneSeed() throws Exception {
        var f = new Fixture();
        var raw = item(Items.STICK);
        var part = item(Items.BOOK);
        var target = item(Items.CARROT);
        var grid = f.rule("replay_alternating_tool", target, true, new Slot[]{exact(part), tool()},
            g -> at(g, 1, damage(1 - g.getStackInSlot(1).getItemDamage())));
        long count = 2_000_001;
        var tasks = new Object2LongOpenHashMap<IPatternDetails>();
        tasks.put(processing(raw, 1, part), count);
        tasks.put(grid.pattern, count);
        var stock = KeyCounter.checked();
        stock.add(raw, count);
        stock.add(damage(0), 1);
        var plan = plan(target, count, stock, tasks);
        var passes = new Passes();
        var required = CraftingCpuReplay.requiredStock(plan, f.net.calculation(target, count, passes));
        assertNotNull(required);
        materials(required, raw, count, damage(0), 1);
        materials(plan.inputAllocations().get(grid.pattern), part, count, damage(0), count / 2 + 1, damage(1), count / 2);
        materials(plan.remainderAllocations().get(grid.pattern), damage(1), count / 2 + 1, damage(0), count / 2);
        assertTrue(passes.visits < 64 && passes.skipped >= count - 64);
    }
}
