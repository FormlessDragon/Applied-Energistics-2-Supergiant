package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.core.AEConfig;
import ae2.crafting.graph.DemandPropagation;
import ae2.crafting.graph.GraphBuilder;
import static org.junit.jupiter.api.Assertions.assertTrue;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;

import static ae2.crafting.CraftingTestNetwork.key;
import static ae2.crafting.CraftingTestNetwork.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CraftingPlanPruningTest extends CraftingPlanningTestSupport {
    private int previousPauseInterval;

    @BeforeEach
    void uninterruptedCertificateChecks() {
        previousPauseInterval = AEConfig.CRAFTING.craftingCalculationPausingInterval;
        AEConfig.CRAFTING.craftingCalculationPausingInterval = Integer.MAX_VALUE;
    }

    @AfterEach
    void restorePauseInterval() {
        AEConfig.CRAFTING.craftingCalculationPausingInterval = previousPauseInterval;
    }

    private CraftingPlan plan(CraftingCalculation calculation, KeyCounter used,
                              Object2LongLinkedOpenHashMap<IPatternDetails> counts,
                              List<CraftingDispatchOrder.Batch> order) {
        var plan = new CraftingPlan(new GenericStack(key("result"), 1), 0, false, false,
            used, KeyCounter.checked(), KeyCounter.checked(), 0, counts, List.of(), null,
            new CraftingAttemptMetrics(), calculation);
        plan.recordDispatchOrder(order);
        return plan;
    }

    @Test
    void interruptedOrderProofKeepsPeaksPrivateAndRejectsDependentUnorderedSteps() throws Exception {
        var net = new CraftingTestNetwork();
        var make = net.pattern("make", of("raw", 1), of("part", 1));
        var finish = net.pattern("finish", of("part", 1), of("result", 1));
        var calculation = net.calculation(key("result"), 1);
        var counts = new Object2LongLinkedOpenHashMap<IPatternDetails>();
        make.staticExecution = finish.staticExecution = true;
        counts.put(make, 3);
        counts.put(finish, 3);
        var steps = List.of(new CraftingDispatchOrder.Step(make, 1), new CraftingDispatchOrder.Step(finish, 1));
        for (boolean ordered : List.of(true, false)) {
            var used = KeyCounter.checked();
            used.add(key("raw"), 3);
            var draft = plan(calculation, used, counts, List.of(new CraftingDispatchOrder.Batch(steps, 3, ordered)));
            var proof = new CraftingCpuReplay.Required(draft, calculation);
            int work = 0;
            while (!proof.advance()) {
                assertNull(proof.result);
                assertTrue(++work < 500);
            }
            assertTrue(work > steps.size());
            if (ordered) {
                materials(proof.result, "raw", 3);
                draft.recordRequiredItems(proof.result);
                var publication = draft.new Publication(null);
                CraftingPlan sealed;
                work = 0;
                while ((sealed = publication.advance()) == null) assertTrue(++work < 500);
                assertTrue(work > steps.size());
                proof.result.clear();
                materials(sealed.requiredItems(), "raw", 3);
                assertThrows(IllegalStateException.class, publication::advance);
            } else assertNull(proof.result);
        }
    }

    @Test
    @Timeout(5)
    void removesHugeSurplusWithoutExpandingRepeatedCrafts() throws Exception {
        var net = new CraftingTestNetwork();
        var make = net.pattern("make", of("raw", 1), of("part", 1));
        var finish = net.pattern("finish", of("part", 1), of("result", 1));
        net.store("raw", Long.MAX_VALUE);
        var used = KeyCounter.checked();
        used.add(key("raw"), Long.MAX_VALUE);
        var counts = new Object2LongLinkedOpenHashMap<IPatternDetails>();
        counts.put(make, Long.MAX_VALUE);
        counts.put(finish, 1);
        var calculation = net.calculation(key("result"), 1);
        var original = plan(calculation, used, counts, List.of(
            new CraftingDispatchOrder.Batch(List.of(new CraftingDispatchOrder.Step(make, 1)), Long.MAX_VALUE, true),
            new CraftingDispatchOrder.Batch(List.of(new CraftingDispatchOrder.Step(finish, 1)), 1, true)));
        var improved = CraftingPlanPruner.optimize(original, calculation);
        assertEquals(1, improved.patternTimes().getLong(make));
        materials(improved.usedItems(), "raw", 1);
        assertNull(CraftingTestNetwork.replay(improved));
        assertEquals(Long.MAX_VALUE, original.patternTimes().getLong(make), "pruning must not mutate a published plan");
    }

    @Test
    void splitsTheLastRepetitionsAndKeepsOtherTasksAtTheirOriginalCounts() throws Exception {
        var net = new CraftingTestNetwork();
        var make = net.pattern("make", of("raw", 1), of("part", 1));
        var other = net.pattern("other", of("spare", 1), of("slag", 1));
        var finish = net.pattern("finish", of("part", 8, "slag", 4), of("result", 1));
        net.store("raw", 12);
        net.store("spare", 4);
        var used = KeyCounter.checked();
        used.add(key("raw"), 12);
        used.add(key("spare"), 4);
        var counts = new Object2LongLinkedOpenHashMap<IPatternDetails>();
        counts.put(make, 12);
        counts.put(other, 4);
        counts.put(finish, 1);
        var calculation = net.calculation(key("result"), 1);
        var original = plan(calculation, used, counts, List.of(
            new CraftingDispatchOrder.Batch(List.of(new CraftingDispatchOrder.Step(make, 3),
                new CraftingDispatchOrder.Step(other, 1)), 4, true),
            new CraftingDispatchOrder.Batch(List.of(new CraftingDispatchOrder.Step(finish, 1)), 1, true)));
        var improved = CraftingPlanPruner.optimize(original, calculation);
        assertEquals(8, improved.patternTimes().getLong(make));
        assertEquals(4, improved.patternTimes().getLong(other));
        materials(improved.usedItems(), "raw", 8, "spare", 4);
        assertNull(CraftingTestNetwork.replay(improved));
    }

    @Test
    void aFinalSurplusDoesNotMakeItsBootstrapProducerDispensable() throws Exception {
        var net = new CraftingTestNetwork();
        var seed = net.pattern("seed", of("raw", 1), of("a", 1));
        var finish = net.pattern("finish", of("a", 1), of("b", 1, "result", 1));
        var recycle = net.pattern("recycle", of("b", 1), of("a", 1));
        net.store("raw", 1);
        var used = KeyCounter.checked();
        used.add(key("raw"), 1);
        var counts = new Object2LongLinkedOpenHashMap<IPatternDetails>();
        counts.put(seed, 1);
        counts.put(finish, 1);
        counts.put(recycle, 1);
        var calculation = net.calculation(key("result"), 1);
        var original = plan(calculation, used, counts, List.of(new CraftingDispatchOrder.Batch(List.of(
            new CraftingDispatchOrder.Step(seed, 1), new CraftingDispatchOrder.Step(finish, 1),
            new CraftingDispatchOrder.Step(recycle, 1)), 1, true)));
        var improved = CraftingPlanPruner.optimize(original, calculation);
        assertEquals(1, improved.patternTimes().getLong(seed));
        materials(improved.usedItems(), "raw", 1);
        assertNull(CraftingTestNetwork.replay(improved));
    }

    @Test
    void repairCopiesStockAndValidatesBeforeReturningTheCandidate() throws Exception {
        var net = new CraftingTestNetwork();
        var make = net.pattern("make", of("raw", 3, "ore", 1), of("result", 1));
        net.store("raw", 2);
        net.store("ore", 1);
        var job = net.calculation(key("result"), 1);
        var counts = new Object2LongLinkedOpenHashMap<IPatternDetails>();
        counts.put(make, 1);
        var used = KeyCounter.checked();
        used.add(key("raw"), 3);
        used.add(key("ore"), 1);
        var original = plan(job, used, counts, List.of());
        var repair = job.new Repair(original);
        for (int i = 0; i < 10; i++) assertNull(repair.advance());
        CraftingPlan result;
        int limit = 1000;
        while ((result = repair.advance()) == null) org.junit.jupiter.api.Assertions.assertTrue(--limit > 0);
        materials(original.usedItems(), "raw", 3, "ore", 1);
        materials(original.missingItems());
        materials(result.usedItems(), "raw", 2, "ore", 1);
        materials(result.missingItems(), "raw", 1);
    }

    @Test
    void discardedAlternativeRestoresThePreferredGraph() throws Exception {
        var net = new CraftingTestNetwork();
        net.pattern("first", 10, of("raw", 1), of("result", 1));
        net.pattern("second", 5, of("ore", 1), of("result", 1));
        var job = net.calculation(key("result"), 1);
        var program = new GraphCraftingPlanner(job);
        while (job.graph == null) assertNull(program.advance());
        var parent = job.graph;
        for (int i = 0; i < 2000; i++) {
            assertNull(program.advance());
            assertEquals(false, job.tryingAlternatives);
            assertEquals(0, job.restrictedPatterns.size());
            if (job.graph != null && job.graph != parent) {
                assertNull(program.advance());
                program.discard();
                org.junit.jupiter.api.Assertions.assertSame(parent, job.graph);
                assertEquals(2, job.getCraftingFor(key("result")).size());
                return;
            }
        }
        org.junit.jupiter.api.Assertions.fail("Expected a suspended alternative");
    }

    @Test
    void ringAndBranchedComponentRetainIntermediateRounds() throws Exception {
        for (boolean branched : new boolean[]{false, true}) {
            var net = new CraftingTestNetwork();
            net.pattern("grow", branched ? of("b", 1, "c", 1) : of("b", 1), of("a", 4));
            net.pattern("b", of("a", 1), of("b", 1));
            if (branched) net.pattern("c", of("a", 1), of("c", 1));
            var job = net.calculation(key("a"), 100);
            var graph = new GraphBuilder(job).buildGraph(key("a"), 100);
            var component = graph.getTopology().getComponentId(graph.getRootNode());
            var cursor = new DemandPropagation(job).start(graph, null);
            for (int step = 0; step < 12; step++) {
                assertTrue(cursor.advance());
                assertNull(graph.getSccPlan(component));
            }
            int remaining = 1000;
            while (cursor.advance()) assertTrue(--remaining > 0);
            var plan = graph.getSccPlan(component);
            assertTrue(plan.ring());
            assertEquals(branched ? 50 : 33, plan.craftTimes(graph.getRootNode()));
        }
    }
}
