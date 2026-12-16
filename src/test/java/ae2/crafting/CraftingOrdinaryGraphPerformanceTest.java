package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.core.AEConfig;
import ae2.crafting.graph.CraftingGraphEdge;
import ae2.crafting.graph.GraphBuilder;
import ae2.crafting.graph.MaterialClosure.Input;
import ae2.util.CollectionLoops;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.world.World;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static ae2.crafting.CraftingTestNetwork.key;
import static ae2.crafting.CraftingTestNetwork.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class CraftingOrdinaryGraphPerformanceTest extends CraftingPlanningTestSupport {
    private int pausingInterval;

    private static IPatternDetails.IInput countedInput(AEKey key, long amount, long multiplier, int[] reads) {
        var options = new GenericStack[]{new GenericStack(key, amount)};
        return new IPatternDetails.IInput() {
            public GenericStack[] possibleInputs() {
                reads[0]++;
                return options;
            }

            public long getMultiplier() {
                return multiplier;
            }

            public boolean isValid(AEKey candidate, World level) {
                return key.equals(candidate);
            }

            public AEKey getRemainingKey(AEKey template) {
                return null;
            }
        };
    }

    private static CraftingPlan run(CraftingCalculation calculation) {
        var future = CompletableFuture.supplyAsync(() -> {
            try {
                return (CraftingPlan) calculation.run();
            } catch (InterruptedException e) {
                throw new CompletionException(e);
            }
        });
        while (!future.isDone()) calculation.simulateFor(Integer.MAX_VALUE);
        return future.join();
    }

    @BeforeEach
    void uninterrupted() {
        pausingInterval = AEConfig.CRAFTING.craftingCalculationPausingInterval;
        AEConfig.CRAFTING.craftingCalculationPausingInterval = Integer.MAX_VALUE;
    }

    @AfterEach
    void restoreInterval() {
        AEConfig.CRAFTING.craftingCalculationPausingInterval = pausingInterval;
    }

    @Test
    void wideRepeatedInputsAreAggregatedLinearlyWithExactReturnAndExtractionUnits() throws Exception {
        var net = new CraftingTestNetwork();
        int unique = 256;
        var inputs = new IPatternDetails.IInput[unique * 2];
        int[] reads = {0};
        for (int i = 0; i < unique; i++) {
            inputs[2 * i] = countedInput(key("raw-" + i), 6, 1, reads);
            inputs[2 * i + 1] = countedInput(key("raw-" + i), 10, 2, reads);
        }
        var pattern = net.pattern("wide", inputs, of("result", 1, "raw-0", 3));
        var graph = new GraphBuilder(net.calculation(key("result"), 3)).buildGraph(key("result"), 3);
        var edges = CollectionLoops.copy(graph.getRootNode().getInputs());
        assertEquals(unique, edges.size());
        Object[] elements = edges.elements();
        for (int i = 0, size = edges.size(); i < size; i++) {
            var edge = (CraftingGraphEdge) elements[i];
            assertEquals(26, edge.amountPerCraft());
            assertEquals(edge.inputKey().equals(key("raw-0")) ? 72 : 78, edge.requiredForCrafts(3));
        }
        assertEquals(inputs.length * 2, reads[0], "validate and aggregate each exact slot once");
        assertSame(pattern, graph.getRootNode().getPattern());
        var closure = graph.getClosureNodes().get(key("result"));
        assertEquals(1, closure.candidates().size());
        assertSame(closure.inputs(), closure.candidates().getFirst().inputs());
        for (int i = 0, size = closure.inputs().size(); i < size; i++) {
            assertEquals(key("raw-" + i), closure.inputs().get(i).key());
            assertEquals(26, closure.inputs().get(i).amount());
        }
    }

    @Test
    void unitSlotsBeforeAndAfterLargerSlotsBothAllowSingleItemExtraction() throws Exception {
        var net = new CraftingTestNetwork();
        int[] reads = {0};
        var inputs = new IPatternDetails.IInput[]{
            countedInput(key("first"), 1, 1, reads), countedInput(key("second"), 6, 1, reads),
            countedInput(key("first"), 6, 1, reads), countedInput(key("second"), 1, 1, reads)
        };
        net.pattern("mixed", inputs, of("result", 1, "first", 2, "second", 2));
        var graph = new GraphBuilder(net.calculation(key("result"), 3)).buildGraph(key("result"), 3);
        var edges = graph.getRootNode().getInputs();
        assertEquals(2, edges.size());
        for (int i = 0, size = edges.size(); i < size; i++) {
            assertEquals(17, edges.get(i).requiredForCrafts(3));
            assertEquals(4, edges.get(i).reusedForCrafts(3));
        }
    }

    @Test
    void exactSingleSlotPreservesExtractionRoundingAndAggregatedSecondaryReturns() throws Exception {
        var net = new CraftingTestNetwork();
        int[] reads = {0};
        net.pattern("single", new IPatternDetails.IInput[]{countedInput(key("raw"), 6, 2, reads)},
            of("result", 1, "raw", 2, "raw", 1, "unused", 9));
        var graph = new GraphBuilder(net.calculation(key("result"), 3)).buildGraph(key("result"), 3);
        var edge = graph.getRootNode().getInputs().getFirst();
        assertEquals(12, edge.amountPerCraft());
        assertEquals(30, edge.requiredForCrafts(3));
        assertEquals(6, edge.reusedForCrafts(3));
        assertEquals(2, reads[0]);
        assertEquals(List.of(new Input(key("raw"), 12)),
            graph.getClosureNodes().get(key("result")).inputs());
    }

    @Test
    void exactEmptyInputsAndRequestedKeyCycleRetainTheirClosure() throws Exception {
        var net = new CraftingTestNetwork();
        net.pattern("free", of(), of("free-result", 2));
        var graph = new GraphBuilder(net.calculation(key("free-result"), 3)).buildGraph(key("free-result"), 3);
        assertTrue(graph.getRootNode().getInputs().isEmpty());
        var closure = graph.getClosureNodes().get(key("free-result"));
        assertTrue(closure.inputs().isEmpty());
        assertEquals(2, closure.candidates().getFirst().outputPerCraft());

        net.pattern("loop", of("result", 2), of("result", 3));
        graph = new GraphBuilder(net.calculation(key("result"), 3)).buildGraph(key("result"), 3);
        var edge = graph.getRootNode().getInputs().getFirst();
        assertSame(graph.getRootNode(), edge.producer());
        assertEquals(6, edge.requiredForCrafts(3));
        assertEquals(0, edge.reusedForCrafts(3));
        assertEquals(2, graph.getClosureNodes().get(key("result")).inputs().getFirst().amount());
    }

    @Test
    void exactRepeatedSlotAggregationStillRejectsOverflow() {
        var net = new CraftingTestNetwork();
        net.pattern("overflow", of("raw", Long.MAX_VALUE, "raw", 1), of("result", 1));
        assertThrows(ArithmeticException.class,
            () -> new GraphBuilder(net.calculation(key("result"), 1)).buildGraph(key("result"), 1));
    }

    @Test
    void nativeAcyclicProofIncludesMissingStockAndSummaryIncludesFinalRepair() {
        var net = new CraftingTestNetwork();
        net.pattern("first", of("raw", 2), of("a", 1));
        net.pattern("finish", of("a", 3), of("result", 1));
        var timing = new Timing();
        var plan = run(net.calculation(key("result"), 1, timing));
        materials(plan.missingItems(), "raw", 6);
        assertNull(CraftingTestNetwork.replay(plan));
        assertEquals(1, timing.counts.getLong("materialDeficitProofReused"));
        assertFalse(timing.stages.contains("verify-material-deficits"));
        assertTrue(timing.repairedBeforeFinish);
        assertTrue(timing.total >= timing.nanos.getLong("compute-plan") + timing.nanos.getLong("repair-plan"));
        assertTrue(timing.stages.contains("worker-paused"));
    }

    @Test
    void secondaryOutputsStillRequireMaterialVerification() {
        var net = new CraftingTestNetwork();
        net.pattern("source", of("raw", 1), of("a", 1, "b", 1));
        net.pattern("finish", of("a", 2, "b", 3), of("result", 1));
        net.store("raw", 5);
        var timing = new Timing();
        var plan = run(net.calculation(key("result"), 1, timing));
        complete(net, plan, "result", 1);
        assertTrue(timing.stages.contains("verify-material-deficits"));
        assertEquals(0, timing.counts.getLong("materialDeficitProofReused"));
        assertNull(CraftingTestNetwork.replay(plan));
    }

    @Test
    void stockConversionRequiresASeedAndReachesEveryBitOfTheDependencyMask() throws Exception {
        var net = new CraftingTestNetwork();
        net.recursiveReserve(0);
        for (int i = 0; i < 63; i++)
            net.pattern("step-" + i, of("key-" + (i + 1), 1), of("key-" + i, 1));
        net.pattern("loop", of("key-62", 1), of("key-63", 1));
        for (int seed = 0; seed <= 1; seed++) {
            net.setStock("key-63", seed);
            var timing = new Timing();
            var calculation = net.calculation(key("key-0"), 1, timing);
            var missing = KeyCounter.checked();
            missing.add(key("key-0"), 1);
            var original = new CraftingPlan(new GenericStack(key("key-0"), 1), 0, true, true,
                KeyCounter.checked(), KeyCounter.checked(), missing, 0, new Object2LongOpenHashMap<>(),
                null, List.of(), null, new CraftingAttemptMetrics(), calculation);
            var plan = CraftingStockConversion.tryPlan(original, calculation);
            assertEquals(1 - seed, timing.counts.getLong("unreachableStockConversion"));
            if (seed == 0) {
                assertNull(plan);
            } else {
                assertNotNull(plan);
                complete(net, plan, "key-0", 1);
                assertEquals(63, plan.patternTimes().size());
                assertNull(CraftingTestNetwork.replay(plan));
            }
        }
    }

    @Test
    void oversizedCandidateCannotHideAnExecutableAlternativeOrProvePartialOptimality() throws Exception {
        var net = new CraftingTestNetwork();
        net.recursiveReserve(0);
        var inputs = new IPatternDetails.IInput[512];
        int[] reads = {0};
        for (int i = 0; i < inputs.length; i++) inputs[i] = countedInput(key("absent-" + i), 1, 1, reads);
        var large = net.pattern("too-wide", inputs, of("result", 1));
        net.priority(large, 10);
        var small = net.pattern("available", of("raw", 1), of("result", 1));
        net.store("raw", 1);
        var calculation = net.calculation(key("result"), 1);
        var missing = KeyCounter.checked();
        missing.add(key("result"), 1);
        var original = new CraftingPlan(new GenericStack(key("result"), 1), 0, true, true,
            KeyCounter.checked(), KeyCounter.checked(), missing, 0, new Object2LongOpenHashMap<>(),
            null, List.of(), null, new CraftingAttemptMetrics(), calculation);
        reads[0] = 0;
        var result = CraftingStockConversion.tryPlan(original, calculation);
        assertNotNull(result);
        complete(net, result, "result", 1);
        assertEquals(1, result.patternTimes().getLong(small));
        assertEquals(0, result.patternTimes().getLong(large));
        assertTrue(reads[0] < inputs.length, "reject the large candidate before reading every slot");
        assertNull(CraftingTestNetwork.replay(result));
        materials(original.missingItems(), "result", 1);
        var partial = new CraftingPlan(new GenericStack(key("result"), 2), 0, true, true,
            KeyCounter.checked(), KeyCounter.checked(), missing, 0, new Object2LongOpenHashMap<>(),
            null, List.of(), null, new CraftingAttemptMetrics(), calculation);
        assertNull(CraftingStockConversion.tryPartialPlan(partial, calculation),
            "an omitted oversized recipe makes partial-search exhaustion inconclusive");
    }

    private static final class Timing implements CraftingPerformanceListener {
        final ObjectArrayList<String> stages = new ObjectArrayList<>();
        final Object2LongOpenHashMap<String> nanos = new Object2LongOpenHashMap<>();
        final Object2LongOpenHashMap<String> counts = new Object2LongOpenHashMap<>();
        long total;
        boolean repairedBeforeFinish;

        public boolean isEnabled() {
            return true;
        }

        public void stage(String name, long duration) {
            stages.add(name);
            nanos.addTo(name, duration);
        }

        public void count(String name, long amount) {
            counts.addTo(name, amount);
        }

        public void finish(long duration, CraftingCalculation calculation) {
            total = duration;
            repairedBeforeFinish = stages.contains("repair-plan");
        }
    }
}
