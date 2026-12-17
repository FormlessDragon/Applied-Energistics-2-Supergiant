package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.core.AEConfig;
import ae2.crafting.graph.GraphBuilder;
import it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static ae2.crafting.CraftingTestNetwork.crafts;
import static ae2.crafting.CraftingTestNetwork.key;
import static ae2.crafting.CraftingTestNetwork.of;
import static ae2.crafting.CraftingTestNetwork.replay;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingAlternativeRouteTest extends CraftingPlanningTestSupport {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void internalErrorsInAlternativePlanningKeepTheirCause(boolean argumentError) {
        var net = new CraftingTestNetwork();
        net.pattern("first", 0, of("shared", 1), of("part", 1));
        net.pattern("alternate", 0, of("spare", 1), of("part", 1));
        net.pattern("fixed", of("shared", 1), of("fixed", 1));
        net.pattern("root", of("part", 1, "fixed", 1, "unrelated", 1), of("result", 1));
        net.store("shared", 1);
        net.store("spare", 1);
        net.grid().getCraftingService().canEmitFor(key("result"));
        var stages = new ObjectOpenHashSet<String>();
        var listener = new CraftingPerformanceListener() {
            public boolean isEnabled() { return true; }
            public void stage(String name, long nanos) { stages.add(name); }
        };
        var original = argumentError ? new IllegalArgumentException("internal alternative failure")
            : new IllegalStateException("internal alternative failure");
        var calculation = new CraftingCalculation(CraftingTestNetwork.world(), net.grid(), () -> null,
            new GenericStack(key("result"), 1), CalculationStrategy.REPORT_MISSING_ITEMS, listener, null) {
            @Override
            <T> T timed(String name, InterruptibleSupplier<T> supplier) throws InterruptedException {
                if (name.equals("buildAlternativeGraph"))
                    return super.timed(name, () -> { throw original; });
                return super.timed(name, supplier);
            }
        };
        var future = CompletableFuture.supplyAsync(() -> {
            try {
                return calculation.run();
            } catch (InterruptedException e) {
                throw new CompletionException(e);
            }
        });
        while (!future.isDone()) calculation.simulateFor(Integer.MAX_VALUE);
        Throwable failure = assertThrows(CompletionException.class, future::join);
        while (failure != original && failure.getCause() != null) failure = failure.getCause();
        assertSame(original, failure);
        assertTrue(stages.contains("buildAlternativeGraph"));
    }

    @Test
    void conversionCostIsIndependentOfTheEntryIntoTheCycle() throws Exception {
        var net = new CraftingTestNetwork();
        net.pattern("fill", 0, of("empty", 1, "fluid", 1000), of("cell", 1));
        var source = net.pattern("external", 0, of("powder", 16, "empty", 16), of("cell", 4));
        net.pattern("drain", of("cell", 1), of("fluid", 1000));
        net.pattern("root", of("fluid", 1000, "cell", 2), of("result", 1));
        var scarcity = new Object2DoubleOpenHashMap<AEKey>();
        scarcity.put(key("fluid"), 1);
        scarcity.put(key("cell"), 1);
        int previous = AEConfig.CRAFTING.craftingCalculationPausingInterval;
        AEConfig.CRAFTING.craftingCalculationPausingInterval = Integer.MAX_VALUE;
        try {
            for (var start : new String[]{"cell", "fluid", "result"}) {
                var builder = new GraphBuilder(net.calculation(key(start), 1));
                var graph = builder.buildGraph(key(start), 1);
                assertTrue(graph.hasRecursion());
                assertSame(source, builder.choosePatterns(graph, scarcity, null).get(key("cell")), start);
            }
        } finally {
            AEConfig.CRAFTING.craftingCalculationPausingInterval = previous;
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10000})
    void equivalentProducersCanReleaseSharedStockDespiteAnIndependentShortage(int cache) {
        memo(cache);
        var net = new CraftingTestNetwork();
        var first = net.pattern("first", 0, of("shared", 1), of("part", 1));
        var alternative = net.pattern("other", 0, of("spare", 1), of("part", 1));
        net.pattern("fixed", of("shared", 1), of("fixed", 1));
        net.pattern("root", of("part", 1, "fixed", 1, "unrelated", 1), of("result", 1));
        net.store("shared", 1);
        net.store("spare", 1);

        var plan = net.plan("result", 1);
        materials(plan.missingItems(), "unrelated", 1);
        materials(plan.usedItems(), "shared", 1, "spare", 1);
        assertEquals(1, crafts(plan, alternative));
        assertNull(replay(plan));

        net.setStock("shared", 2);
        var stocked = net.plan("result", 1);
        materials(stocked.missingItems(), "unrelated", 1);
        materials(stocked.usedItems(), "shared", 2);
        assertEquals(1, crafts(stocked, first));
        assertNull(replay(stocked));

        net.setStock("shared", 1);
        net.priority(first, 10);
        var prioritized = net.plan("result", 1);
        materials(prioritized.missingItems(), "shared", 1, "unrelated", 1);
        assertEquals(1, crafts(prioritized, first));
        assertNull(replay(prioritized));
    }

    @Test
    void aLargeGraphCanBypassADeadEndWithoutLosingOtherRequirements() {
        var net = new CraftingTestNetwork();
        var cycle = net.pattern("fill", 0, of("fluid", 1000, "empty", 1), of("cell", 1));
        var maker = net.pattern("external", 0, of("powder", 16, "empty", 16), of("cell", 4));
        var drain = net.pattern("drain", of("cell", 1), of("fluid", 1000));
        int width = 700;
        var inputs = new Object[width * 2 + 6];
        for (int i = 0; i < width; i++) {
            String part = "part-" + i;
            net.pattern(part, of("bulk", 1), of(part, 1));
            inputs[2 * i] = part;
            inputs[2 * i + 1] = 1;
        }
        System.arraycopy(of("fluid", 2000, "cell", 6, "unrelated", 1), 0, inputs, width * 2, 6);
        net.pattern("root", inputs, of("result", 1));
        net.store("bulk", width);
        net.store("powder", 32);
        net.store("empty", 32);

        var plan = net.plan("result", 1);
        materials(plan.missingItems(), "unrelated", 1);
        materials(plan.usedItems(), "powder", 32, "empty", 32, "bulk", width);
        assertEquals(0, crafts(plan, cycle));
        assertEquals(2, crafts(plan, maker));
        assertEquals(2, crafts(plan, drain));
        assertNull(replay(plan));
    }

    @Test
    void twoCompetingBranchesMustNotBothSpendTheLastSubstitute() {
        var net = new CraftingTestNetwork();
        for (var part : new String[]{"left", "right"}) {
            net.pattern("make-" + part, 0, of("raw-" + part, 1), of(part, 1));
            net.pattern("use-spare-" + part, 0, of("spare", 1), of(part, 1));
            net.store("raw-" + part, 1);
        }
        net.pattern("make-third", 0, of("raw-third", 1), of("third", 1));
        net.pattern("make-third-alternate", 0, of("alternate", 1), of("third", 1));
        net.pattern("fixed", of("raw-left", 1, "raw-right", 1, "raw-third", 1), of("fixed", 1));
        net.pattern("root", of("left", 1, "right", 1, "third", 1, "fixed", 1, "unrelated", 1), of("result", 1));
        net.store("spare", 1);
        net.store("raw-third", 1);
        net.store("alternate", 1);
        var plan = net.plan("result", 1);
        materials(plan.usedItems(), "raw-left", 1, "raw-right", 1, "spare", 1, "raw-third", 1, "alternate", 1);
        assertEquals(0, plan.missingItems().get(key("raw-third")));
        assertEquals(0, plan.missingItems().get(key("spare")));
        assertEquals(1, plan.missingItems().get(key("unrelated")));
        assertEquals(1, plan.missingItems().get(key("raw-left")) + plan.missingItems().get(key("raw-right")));
        assertNull(replay(plan));
    }

    @ParameterizedTest
    @CsvSource({"0,0", "10000,0", "0,48", "10000,48"})
    void linkedSwitchesCanReleaseStockEvenWhenNeitherSwitchHelpsAlone(int cache, int independent) {
        memo(cache);
        var net = new CraftingTestNetwork();
        net.pattern("left", 0, of("shared", 2), of("left", 1));
        var release = net.pattern("release", 0, of("spare", 3), of("left", 1));
        net.pattern("middle", 0, of("spare", 2), of("middle", 1));
        net.pattern("middle-alt", 0, of("shared", 2), of("middle", 1));
        net.pattern("reserved", 0, of("scarce", 3), of("reserved", 1));
        net.pattern("reserved-alt", 0, of("shared", 3), of("reserved", 1));
        net.pattern("fixed", of("shared", 2), of("fixed", 1));
        net.pattern("right", 0, of("scarce", 2), of("right", 1));
        net.pattern("right-alt", 0, of("shared", 3), of("right", 1));
        var inputs = new Object[12 + independent * 2];
        System.arraycopy(of("left", 1, "middle", 1, "reserved", 1, "fixed", 1, "right", 1, "unrelated", 1),
            0, inputs, 0, 12);
        for (int i = 0; i < independent; i++) {
            String part = "independent-" + i;
            net.pattern(part, 0, of("bulk", 1), of(part, 1));
            net.pattern(part + "-alt", 0, of("other", 1), of(part, 1));
            inputs[12 + 2 * i] = part;
            inputs[13 + 2 * i] = 1;
        }
        net.pattern("root", inputs, of("result", 1));
        net.store("bulk", independent);
        net.store("scarce", 3);
        net.store("spare", 5);
        net.store("shared", 5);

        var plan = net.plan("result", 1);
        materials(plan.missingItems(), "unrelated", 1);
        assertEquals(1, crafts(plan, release));
        assertEquals(5, plan.usedItems().get(key("shared")));
        assertEquals(5, plan.usedItems().get(key("spare")));
        assertNull(replay(plan));
    }

    @Test
    void linearStockAssignmentsDoNotSpendTheFailedSearchBudgetOrUseTheCallStack() throws Exception {
        int width = 5000;
        var net = new CraftingTestNetwork();
        var inputs = new Object[width * 2];
        var times = new Object2LongLinkedOpenHashMap<IPatternDetails>();
        var used = KeyCounter.checked();
        var missing = KeyCounter.checked();
        IPatternDetails last = null;
        for (int i = 0; i < width; i++) {
            String part = "part-" + i, raw = "raw-" + i, spare = "spare-" + i;
            var primary = net.pattern(part, 0, of(raw, 1), of(part, 1));
            last = net.pattern(part + "-alt", 0, of(spare, 1), of(part, 1));
            times.put(primary, 1);
            inputs[2 * i] = part;
            inputs[2 * i + 1] = 1;
            if (i == width - 1) {
                net.store(spare, 1);
                missing.add(key(raw), 1);
            } else {
                net.store(raw, 1);
                used.add(key(raw), 1);
            }
        }
        times.put(net.pattern("root", inputs, of("result", 1)), 1);
        var calculation = net.calculation(key("result"), 1);
        int previous = AEConfig.CRAFTING.craftingCalculationPausingInterval;
        AEConfig.CRAFTING.craftingCalculationPausingInterval = Integer.MAX_VALUE;
        try {
            var graph = new GraphBuilder(calculation).buildGraph(key("result"), 1);
            var nodes = graph.getAllNodes();
            for (int i = 0, size = nodes.size(); i < size; i++) nodes.get(i).setDemandAmount(1);
            var original = new CraftingPlan(new GenericStack(key("result"), 1), 0, true, true,
                used, KeyCounter.checked(), missing, 0, times, null, List.of(), null,
                new CraftingAttemptMetrics(), calculation);
            var choices = CraftingStockAssignment.propose(calculation, graph, original);
            assertEquals(1, choices.size());
            assertSame(last, choices.get(key("part-" + (width - 1))));
            materials(original.missingItems(), "raw-" + (width - 1), 1);
        } finally {
            AEConfig.CRAFTING.craftingCalculationPausingInterval = previous;
        }
    }

    @Test
    void aClosedConversionWithoutASeedCannotCreateStock() {
        var net = new CraftingTestNetwork();
        net.pattern("fill", 0, of("fluid", 1000), of("cell", 1));
        net.pattern("drain", 0, of("cell", 1), of("fluid", 1000));
        net.pattern("root", of("cell", 1, "fluid", 1000), of("result", 1));
        var plan = net.plan("result", 1);
        assertTrue(plan.simulation());
        assertTrue(plan.missingItems().get(key("cell")) > 0 || plan.missingItems().get(key("fluid")) > 0);
        materials(plan.usedItems());
        assertNull(replay(plan));
    }

    @Test
    void aSmallerTotalCannotMoveTheShortageToAnotherMaterial() {
        var net = new CraftingTestNetwork();
        net.pattern("preferred", 0, of("first", 1000), of("result", 1));
        net.pattern("alternate", 0, of("second", 1), of("result", 1));
        var plan = net.plan("result", 1);
        materials(plan.missingItems(), "first", 1000);
        assertNull(replay(plan));
    }
}
