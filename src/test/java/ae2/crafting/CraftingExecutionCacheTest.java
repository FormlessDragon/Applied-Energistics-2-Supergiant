package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.core.AEConfig;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static ae2.crafting.CraftingTestNetwork.key;
import static ae2.crafting.CraftingTestNetwork.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingExecutionCacheTest extends CraftingPlanningTestSupport {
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

    private CraftingPlan plan(CraftingCalculation calculation, IPatternDetails pattern, long crafts, long seed, boolean missing) {
        var supplied = KeyCounter.checked();
        supplied.add(key("seed"), seed);
        var counts = new Object2LongOpenHashMap<IPatternDetails>();
        counts.put(pattern, crafts);
        return new CraftingPlan(new GenericStack(key("result"), 2), 0, missing, false,
            missing ? KeyCounter.checked() : supplied, KeyCounter.checked(), missing ? supplied : KeyCounter.checked(),
            0, counts, null, List.of(), null, new CraftingAttemptMetrics(), calculation);
    }

    @Test
    void verifiesSupplyCountsShapesAndIntermediateCapacityBeforeReuse() throws Exception {
        var net = new CraftingTestNetwork();
        var pattern = net.pattern("grow", of("seed", 1), of("seed", 2, "result", 1));
        pattern.staticExecution = true;
        var calculation = net.calculation(key("result"), 2);
        var original = plan(calculation, pattern, 2, 1, false);
        original.recordDispatchOrder(List.of(new CraftingDispatchOrder.Batch(
            List.of(new CraftingDispatchOrder.Step(pattern, 1)), 2, true)));
        var cache = new CraftingExecutionCache();
        cache.remember(original, calculation);
        var next = plan(calculation, pattern, 2, 2, false);
        assertTrue(cache.apply(next, calculation));
        assertEquals(original.dispatchOrder(), next.dispatchOrder());
        assertNotSame(original.dispatchOrder(), next.dispatchOrder());
        var reused = plan(calculation, pattern, 2, 2, false);
        assertTrue(cache.apply(reused, calculation));
        assertSame(next.dispatchOrder(), reused.dispatchOrder(), "reuse the immutable compressed certificate without expansion");
        assertThrows(UnsupportedOperationException.class, () -> reused.dispatchOrder().clear());
        assertThrows(UnsupportedOperationException.class, () -> reused.dispatchOrder().getFirst().steps().set(0, new CraftingDispatchOrder.Step(pattern, 3)));
        assertFalse(cache.apply(plan(calculation, pattern, 2, 0, false), calculation));
        assertFalse(cache.apply(plan(calculation, pattern, 3, 1, false), calculation));
        assertFalse(cache.apply(plan(calculation, pattern, 2, Long.MAX_VALUE - 1, false), calculation),
            "a larger inventory can overflow an intermediate prefix even when the old proof was valid");
        assertTrue(cache.apply(plan(calculation, pattern, 2, 1, true), calculation), "reported missing supply is valid planning input");
        pattern.getOutputs().set(0, new GenericStack(key("seed"), 3));
        assertFalse(cache.apply(plan(calculation, pattern, 2, 1, false), calculation));
    }

    @Test
    void opaquePatternsAreNotCachedAndReferenceEqualityPreventsStaleRecipeInstances() throws Exception {
        var net = new CraftingTestNetwork();
        var pattern = net.pattern("grow", of("seed", 1), of("seed", 2, "result", 1));
        var calculation = net.calculation(key("result"), 2);
        var original = plan(calculation, pattern, 2, 1, false);
        original.recordDispatchOrder(List.of(new CraftingDispatchOrder.Batch(
            List.of(new CraftingDispatchOrder.Step(pattern, 1)), 2, true)));
        var cache = new CraftingExecutionCache();
        cache.remember(original, calculation);
        assertFalse(cache.apply(plan(calculation, pattern, 2, 1, false), calculation));
        pattern.staticExecution = true;
        cache.remember(original, calculation);
        var replacement = net.pattern("grow-copy", of("seed", 1), of("seed", 2, "result", 1));
        replacement.staticExecution = true;
        assertFalse(cache.apply(plan(calculation, replacement, 2, 1, false), calculation));
        assertFalse(cache.apply(plan(calculation, replacement, 0, 1, false), calculation),
            "a missing reference must not match the map's zero default return value");
    }
}
