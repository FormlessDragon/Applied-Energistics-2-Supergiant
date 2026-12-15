package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.crafting.IPatternDetails.IInput;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.core.AEConfig;
import ae2.crafting.graph.DemandPropagation;
import ae2.crafting.graph.GraphBuilder;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import net.minecraft.world.World;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;

import static ae2.crafting.CraftingRemainderFixtures.charge;
import static ae2.crafting.CraftingTestNetwork.key;
import static ae2.crafting.CraftingTestNetwork.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    void scheduleEditResumesInsideRepeatedBatchAndPreservesInterleavedSteps() {
        var net = new CraftingTestNetwork();
        var p = net.pattern("p", of("raw", 1), of("part", 1));
        var q = net.pattern("q", of("ore", 1), of("other", 1));
        var first = new CraftingDispatchOrder.Step(p, 2);
        var other = new CraftingDispatchOrder.Step(q, 1);
        var last = new CraftingDispatchOrder.Step(p, 3);
        var batch = new CraftingDispatchOrder.Batch(List.of(first, other, last), 4, true);
        var edit = new CraftingPlanPruner.ScheduleEdit(List.of(batch), p, 9);
        int operations = 0;
        while (!edit.advance()) {
            assertTrue(++operations < 32);
            assertEquals(List.of(first, other, last), batch.steps());
        }
        assertTrue(operations >= 2 * batch.steps().size());
        assertEquals(List.of(
            new CraftingDispatchOrder.Batch(batch.steps(), 2, true),
            new CraftingDispatchOrder.Batch(List.of(new CraftingDispatchOrder.Step(p, 1), other), 1, true),
            new CraftingDispatchOrder.Batch(List.of(other), 1, true)), edit.reversed.reversed());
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

    @Test
    @Timeout(5)
    void localSnapshotVisitsOnlyOneDeclaredCandidatePerInstruction() throws Exception {
        var net = new CraftingTestNetwork();
        var variants = new GenericStack[256];
        for (int i = 0; i < variants.length; i++) variants[i] = new GenericStack(charge(i), 1);
        var input = new IInput() {
            int visits;
            public Match match() { return Match.EXPLICIT; }
            public GenericStack[] possibleInputs() { return variants; }
            public long getMultiplier() { return 1; }
            public boolean isValid(AEKey key, World world) { return true; }
            public AEKey getRemainingKey(AEKey key) { visits++; return null; }
        };
        var pattern = net.pattern("wide", new IInput[]{input}, of("result", 1));
        var job = net.calculation(key("result"), 1);
        var stock = KeyCounter.checked();
        stock.add(charge(0), 1);
        var inventory = new InputMatchingTest.Inventory(stock);
        var preview = job.startUnit(key("result"), List.of(pattern), 1, inventory);
        int initial = input.visits;
        for (int remaining = 10000; remaining > 0; remaining--) {
            int before = input.visits;
            var plan = preview.advance();
            assertTrue(input.visits - before <= 1);
            if (plan == null) continue;
            assertEquals(variants.length, input.visits - initial);
            assertEquals(1, plan.craftTimes());
            assertEquals(0, inventory.groups);
            assertEquals(1, inventory.getAvailableAmount(charge(0)));
            return;
        }
        org.junit.jupiter.api.Assertions.fail("Local preview did not finish");
    }
}
