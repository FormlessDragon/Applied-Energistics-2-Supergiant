package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.crafting.planning.FrozenPatternCounts;
import ae2.api.stacks.AmountOverflowException;
import ae2.api.stacks.GenericStack;
import ae2.core.AEConfig;
import ae2.crafting.graph.CraftingGraph;
import ae2.crafting.graph.CraftingGraphNode;
import ae2.crafting.graph.CraftingGraphDisplaySnapshot;
import ae2.crafting.graph.DemandPropagation;
import ae2.crafting.graph.GraphBuilder;
import ae2.crafting.graph.GraphExecutor;
import ae2.crafting.inv.ChildCraftingSimulationState;
import ae2.crafting.inv.CraftingSimulationState;
import ae2.crafting.inv.NetworkCraftingSimulationState;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static ae2.crafting.CraftingTestNetwork.key;
import static ae2.crafting.CraftingTestNetwork.of;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingCompiledGraphTest extends CraftingPlanningTestSupport {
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

    @Test
    void coveredBranchSkipsUnusedBalancesAndCommitsOnlyNetChanges() throws Exception {
        var net = new CraftingTestNetwork();
        net.pattern("root", of("part", 2), of("result", 1));
        net.pattern("part", of("ore", 3), of("part", 1));
        net.store("part", 2);
        var job = net.calculation(key("result"), 1);
        var graph = new GraphBuilder(job).buildGraph(key("result"), 1);
        var touched = new java.util.HashSet<ae2.api.stacks.AEKey>();
        var inventory = new ChildCraftingSimulationState(new NetworkCraftingSimulationState(net.stock)) {
            @Override protected long indexedParent(ae2.api.stacks.AEKey key) {
                touched.add(key);
                return super.indexedParent(key);
            }
        };
        var attempt = graph.compiled().newAttempt(job, inventory, 1);
        attempt.propagate();
        attempt.apply(graph, inventory);
        var execution = attempt.takeExecution();
        assertEquals(inventory.getCrafts(), execution.counts());
        assertThrows(UnsupportedOperationException.class, () -> execution.counts().clear());
        assertNull(attempt.takeExecution());
        assertEquals(java.util.Set.of(key("result"), key("part")), touched);
        assertEquals(2, inventory.getRequiredExtractAmount(key("part")));
        assertEquals(0, inventory.getAvailableAmount(key("part")));
        assertEquals(1, inventory.getAvailableAmount(key("result")));
    }

    @Test
    void bootstrapOnlyPublishesAfterNestedSearchCompletes() throws Exception {
        var net = new CraftingTestNetwork();
        var grow = net.pattern("grow", of("seed", 1), of("seed", 2));
        net.pattern("bootstrap", of("raw", 1), of("seed", 1));
        net.store("raw", 1);
        var job = net.calculation(key("seed"), 1);
        var inventory = new ChildCraftingSimulationState(new NetworkCraftingSimulationState(net.stock));
        var production = job.startBootstrap(key("seed"), 1, grow, inventory);
        int work = 0;
        Boolean produced;
        while ((produced = production.advance()) == null) {
            assertEquals(1, inventory.getAvailableAmount(key("raw")));
            assertEquals(0, inventory.getAvailableAmount(key("seed")));
            assertTrue(inventory.getCrafts().isEmpty());
            assertTrue(++work < 500);
        }
        assertTrue(work > 5);
        assertTrue(produced);
        assertEquals(0, inventory.getAvailableAmount(key("raw")));
        assertEquals(1, inventory.getAvailableAmount(key("seed")));
        assertEquals(1, inventory.getCrafts().size());
    }

    @Test
    void topologyAndDisplayResumeAcrossEdgesAndDiscardInvalidatedWork() throws Exception {
        var net = new CraftingTestNetwork();
        net.pattern("make", of("raw", 1), of("part", 1));
        net.pattern("finish", of("part", 2, "extra", 1), of("result", 1));
        var job = net.calculation(key("result"), 1);
        var graph = new GraphBuilder(job).buildGraph(key("result"), 1);
        for (int i = 0; i < 4; i++) assertFalse(graph.advanceCompilation());
        graph.invalidateTopology();
        int steps = 0;
        while (!graph.advanceCompilation()) assertTrue(++steps < 500);
        assertTrue(steps > graph.getEdgeCount());
        assertTrue(graph.advanceCompilation());
        var compiled = graph.compiled();
        assertNotNull(compiled);
        var display = CraftingGraphDisplaySnapshot.builder(graph);
        display.setRequestedAmount(1);
        var freeze = display.new Freeze();
        CraftingGraphDisplaySnapshot snapshot;
        steps = 0;
        while ((snapshot = freeze.advance()) == null) assertTrue(++steps < 500);
        assertTrue(steps > graph.getEdgeCount());
        assertEquals(display.build(), snapshot);
        graph.invalidateTopology();
        assertFalse(graph.advanceCompilation());
        assertNotSame(compiled, graph.compiled());
    }

    @Test
    void cycleMembersSurviveSuspensionDuringTopologyCompilation() throws Exception {
        var net = new CraftingTestNetwork();
        net.pattern("grow", of("b", 1), of("a", 2));
        net.pattern("return", of("a", 1), of("b", 1));
        var job = net.calculation(key("a"), 1);
        var graph = new GraphBuilder(job).buildGraph(key("a"), 1);
        int steps = 0;
        while (!graph.advanceCompilation()) assertTrue(++steps < 500);
        assertTrue(steps > 2);
        assertNull(graph.compiled());
        var components = graph.getTopology().getComponents();
        assertEquals(1, components.size());
        assertTrue(components.getFirst().cyclic());
        assertEquals(2, components.getFirst().nodes().size());
    }

    @Test
    void inputEdgesAndBalancesAdvanceIndividually() throws Exception {
        var net = new CraftingTestNetwork();
        net.pattern("root", of("a", 1, "b", 2, "c", 3), of("result", 1));
        var job = net.calculation(key("result"), 1);
        var graph = new GraphBuilder(job).buildGraph(key("result"), 1);
        var inventory = new ChildCraftingSimulationState(new NetworkCraftingSimulationState(net.stock));
        var cursor = graph.compiled().newAttempt(job, inventory, 1);
        while (!cursor.prepared()) cursor.advance();
        assertThrows(IllegalStateException.class, cursor::display);
        cursor.beginApply(graph, inventory);
        cursor.advance();
        assertTrue(job.missing.isEmpty());
        for (int count = 1; count <= 3; count++) {
            cursor.advance();
            assertEquals(count, job.missing.size());
            assertTrue(inventory.getCrafts().isEmpty());
        }
        cursor.advance();
        assertEquals(1, inventory.getCrafts().size());
        while (!cursor.completed()) cursor.advance();
        assertEquals(1, cursor.display().build().requestedAmount());
        assertThrows(IllegalStateException.class, cursor::advance);
    }

    @Test
    void emptyGraphHasNoCompiledExecutionProgram() {
        var graph = new CraftingGraph();
        assertNull(graph.compiled());
        assertNull(graph.compiled());
    }

    @Test
    void indexedDagMatchesTheInventoryExecutorForStockShortagesDuplicatesAndDeferredDisplay() throws Exception {
        var random = new Random(7735);
        for (int trial = 0; trial < 120; trial++) {
            var net = new CraftingTestNetwork();
            int size = 8 + random.nextInt(32);
            for (int i = 0; i < size; i++) {
                var inputs = new ObjectArrayList<Object>();
                for (int slot = 0, count = 1 + random.nextInt(4); slot < count; slot++) {
                    inputs.add(i == 0 || random.nextInt(4) == 0 ? "raw" : "part-" + random.nextInt(i));
                    inputs.add(1 + random.nextInt(3));
                }
                net.pattern("recipe-" + i, inputs.toArray(), of("part-" + i, 1 + random.nextInt(4)));
                net.store("part-" + i, random.nextInt(12));
            }
            net.store("raw", random.nextInt(80));
            var output = key("part-" + (size - 1));
            long amount = 1 + random.nextInt(15);
            var classicCalculation = net.calculation(output, amount);
            var indexedCalculation = net.calculation(output, amount);
            var classicGraph = new GraphBuilder(classicCalculation).buildGraph(output, amount);
            var graph = new GraphBuilder(indexedCalculation).buildGraph(output, amount);
            var compiled = graph.compiled();
            assertNotNull(compiled);
            var classicParent = new NetworkCraftingSimulationState(net.stock);
            var indexedParent = new NetworkCraftingSimulationState(net.stock);
            new DemandPropagation(classicCalculation).propagate(classicGraph, new ChildCraftingSimulationState(classicParent));
            var attempt = compiled.newAttempt(indexedCalculation, new ChildCraftingSimulationState(indexedParent), amount);
            attempt.propagate();
            var classicInventory = new ChildCraftingSimulationState(classicParent);
            var indexedInventory = new ChildCraftingSimulationState(indexedParent);
            var oldDisplay = new GraphExecutor(classicCalculation, classicGraph).applyGraph(classicInventory);
            var newDisplay = attempt.apply(graph, indexedInventory);
            var classic = CraftingSimulationState.buildCraftingPlan(classicInventory, classicCalculation, amount);
            var indexed = CraftingSimulationState.buildCraftingPlan(indexedInventory, indexedCalculation, amount);
            var binding = attempt.new CountCursor(indexed.patternTimes());
            int bound = 1;
            while (!binding.advance()) bound++;
            assertEquals(indexed.patternTimes().size(), bound);
            indexed.recordIndexedOutputAmounts(binding.binding());
            var verification = indexed.new OutputVerification();
            for (int i = 1; i < bound; i++) assertNull(verification.advance());
            assertEquals(Boolean.TRUE, verification.advance());
            assertTrue(indexed.hasVerifiedOutputAmounts());
            CraftingCalculation.validateAmounts(indexed);
            assertEquals(classic.patternTimes(), indexed.patternTimes(), "trial=" + trial);
            assertEquals(amounts(classic.usedItems()), amounts(indexed.usedItems()), "trial=" + trial);
            assertEquals(amounts(classic.missingItems()), amounts(indexed.missingItems()), "trial=" + trial);
            assertEquals(CraftingTestNetwork.names(classicInventory.getInventoryDelta()), CraftingTestNetwork.names(indexedInventory.getInventoryDelta()));
            assertEquals(classicInventory.getBytes(), indexedInventory.getBytes());
            var planned = (CraftingPlan) net.plan(output, amount);
            assertEquals(classic.patternTimes(), planned.patternTimes(), "full planner trial=" + trial);
            assertEquals(amounts(classic.usedItems()), amounts(planned.usedItems()), "full planner trial=" + trial);
            assertEquals(amounts(classic.missingItems()), amounts(planned.missingItems()), "full planner trial=" + trial);
            assertTrue(planned.hasVerifiedOutputAmounts());
            assertNull(CraftingTestNetwork.replay(planned));
            var expectedDisplay = oldDisplay.build();
            assertEquals(expectedDisplay, newDisplay.build(), "trial=" + trial);
            var next = compiled.newAttempt(indexedCalculation, new ChildCraftingSimulationState(indexedParent), amount + 5);
            next.propagate();
            assertEquals(expectedDisplay, newDisplay.build(), "reuse must not mutate an earlier attempt");
            assertThrows(IllegalStateException.class, attempt::propagate);
        }
    }

    @Test
    void structuralProgramIsInvalidatedWhenTheGraphChanges() throws Exception {
        var net = new CraftingTestNetwork();
        net.pattern("first", of("raw", 1), of("result", 1));
        var graph = new GraphBuilder(net.calculation(key("result"), 1)).buildGraph(key("result"), 1);
        var compiled = graph.compiled();
        assertNotNull(compiled);
        assertSame(compiled, graph.compiled());
        graph.invalidateTopology();
        assertNotSame(compiled, graph.compiled());
    }

    @Test
    void outputProofRejectsChangedCountsShapesAndRepairedPlansAndStillChecksSupplyOverflow() throws Exception {
        var net = new CraftingTestNetwork();
        var pattern = net.pattern("root", of("raw", 1), of("result", 2));
        var calculation = net.calculation(key("result"), 2);
        var graph = new GraphBuilder(calculation).buildGraph(key("result"), 2);
        var inventory = new ChildCraftingSimulationState(new NetworkCraftingSimulationState(net.stock));
        var attempt = graph.compiled().newAttempt(calculation, inventory, 2);
        assertFalse(attempt.verifiesOutputAmounts(inventory.getCrafts()));
        attempt.propagate();
        var display = attempt.apply(graph, inventory);
        var plan = CraftingSimulationState.buildCraftingPlan(inventory, calculation, 2, display);
        var binding = attempt.new CountCursor(plan.patternTimes());
        assertTrue(binding.advance());
        plan.recordIndexedOutputAmounts(binding.binding());
        assertTrue(plan.hasVerifiedOutputAmounts());
        assertDoesNotThrow(() -> CraftingCalculation.validateAmounts(plan));

        var differentPattern = net.pattern("replacement", of("raw", 1), of("result", 2));
        var changedCounts = new Object2LongOpenHashMap<IPatternDetails>();
        changedCounts.defaultReturnValue(1);
        changedCounts.put(differentPattern, 1);
        assertFalse(attempt.verifiesOutputAmounts(changedCounts), "equal quantities must not hide a different recipe instance");

        assertThrows(UnsupportedOperationException.class, () -> plan.patternTimes().put(pattern, Long.MAX_VALUE));
        var overflowCounts = new Object2LongOpenHashMap<>(plan.patternTimes());
        overflowCounts.put(pattern, Long.MAX_VALUE);
        assertFalse(attempt.verifiesOutputAmounts(overflowCounts));
        assertThrows(AmountOverflowException.class, () -> finish(plan.new Revision(null, null, null, overflowCounts, calculation)));
        pattern.getOutputs().add(new GenericStack(key("byproduct"), 1));
        assertFalse(plan.hasVerifiedOutputAmounts());
        pattern.getOutputs().removeLast();
        pattern.getOutputs().set(0, new GenericStack(key("result"), 3));
        assertFalse(plan.hasVerifiedOutputAmounts());
        var publication = plan.new Publication(null);
        assertThrows(IllegalStateException.class, () -> {
            while (publication.advance() == null) { }
        });
        pattern.getOutputs().set(0, new GenericStack(key("result"), 2));
        assertTrue(plan.hasVerifiedOutputAmounts());

        var repaired = finish(plan.new Revision(null, null, null, plan.patternTimes(), calculation));
        assertFalse(repaired.hasVerifiedOutputAmounts(), "a new plan must not inherit the earlier validation marker");
        var excessive = plan.usedItems();
        excessive.set(key("raw"), Long.MAX_VALUE);
        var overflow = finish(plan.new Revision(excessive, null, null, plan.patternTimes(), calculation));
        assertThrows(AmountOverflowException.class, () -> CraftingCalculation.validateAmounts(overflow));
    }

    private CraftingPlan finish(CraftingPlan.Revision revision) {
        CraftingPlan result;
        do result = revision.advance(); while (result == null);
        return result;
    }

    @Test
    void frozenCountsTransferOnceAndRevisionRetainsItsPosition() {
        var net = new CraftingTestNetwork();
        var pattern = net.pattern("root", of("raw", 1), of("result", 2));
        var job = net.calculation(key("result"), 2);
        var inventory = new ChildCraftingSimulationState(new NetworkCraftingSimulationState(net.stock));
        inventory.addCrafting(pattern, 1);
        var freeze = new CraftingPlan.Freeze(inventory, job, null);
        assertNull(freeze.advance(inventory, job, 2, null));
        CraftingPlan plan;
        do plan = freeze.advance(inventory, job, 2, null); while (plan == null);
        inventory.addCrafting(pattern, 5);
        assertEquals(1, plan.patternTimes().getLong(pattern));
        var writer = new FrozenPatternCounts.Builder(1);
        writer.put(pattern, 3);
        var frozen = writer.freeze();
        assertSame(frozen, FrozenPatternCounts.copyOf(frozen));
        assertThrows(IllegalStateException.class, () -> writer.add(pattern, 1));
        assertThrows(IllegalStateException.class, writer::freeze);
        assertThrows(UnsupportedOperationException.class, () -> frozen.object2LongEntrySet().iterator().next().setValue(10L));
        var used = ae2.api.stacks.KeyCounter.checked();
        for (int i = 0; i < 256; i++) used.add(key("raw-" + i), 1);
        var revision = plan.new Revision(used, null, null, frozen, job);
        for (int i = 0; i < 256; i++) assertNull(revision.advance());
        var result = finish(revision);
        used.clear();
        assertEquals(256, result.usedItems().size());
        assertSame(frozen, result.patternTimes());
        assertEquals(4, result.intermediateFinalOutputAmount());
        assertTrue(result.bytes() > plan.bytes());
    }

    @Test
    void aRejectedCountIncrementLeavesTheSimulationUnchanged() {
        var net = new CraftingTestNetwork();
        var pattern = net.pattern("root", of("raw", 1), of("result", 1));
        var inventory = new ChildCraftingSimulationState(new NetworkCraftingSimulationState(net.stock));
        inventory.addCrafting(pattern, Long.MAX_VALUE);
        assertThrows(AmountOverflowException.class, () -> inventory.addCrafting(pattern, 1));
        assertEquals(Long.MAX_VALUE, inventory.getCrafts().getLong(pattern));
    }

    @Test
    void graphStatisticsRemainExactAfterReuseAndNewNodes() throws Exception {
        var net = new CraftingTestNetwork();
        net.pattern("first", of("raw", 1), of("a", 1));
        net.pattern("root", of("a", 2), of("result", 1));
        var graph = new GraphBuilder(net.calculation(key("result"), 1)).buildGraph(key("result"), 1);
        assertEquals(2, graph.getPatternNodeCount());
        assertFalse(graph.hasMultiplePaths());
        graph.resetForReuse();
        assertEquals(2, graph.getPatternNodeCount());
        var other = net.pattern("other", of("raw", 2), of("result", 1));
        var node = new CraftingGraphNode(key("extra"), other,
            List.of(other, graph.getRootNode().getPattern()), other.getOutputs(), 1, true, false);
        graph.putNode(node);
        graph.putNode(node);
        assertEquals(3, graph.getPatternNodeCount());
        assertTrue(graph.hasMultiplePaths());
    }

    @Test
    void immutableMetadataIsSharedButChangedInstancesAndOpaquePatternsAreNotTrusted() {
        var net = new CraftingTestNetwork();
        var p = net.pattern("static", of("raw", 2), of("result", 1));
        var cache = new CraftingPatternStructure.Cache();
        assertNull(cache.get(p));
        p.staticExecution = true;
        var structure = cache.get(p);
        assertNotNull(structure);
        assertSame(structure, cache.get(p));
        p.getOutputs().set(0, new GenericStack(key("result"), 3));
        var changed = cache.get(p);
        assertNotSame(structure, changed);
        assertFalse(changed.nonGrowing);
        assertEquals(2, changed.inputs.get(key("raw")));
        assertEquals(3, changed.produced.get(key("result")));
        p.staticExecution = false;
        assertNull(cache.get(p));
    }
}
