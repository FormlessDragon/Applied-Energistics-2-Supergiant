package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.core.AEConfig;
import ae2.crafting.pattern.AEProcessingPattern;

import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
