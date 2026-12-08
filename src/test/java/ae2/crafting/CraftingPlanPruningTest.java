package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.core.AEConfig;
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
            used, KeyCounter.checked(), KeyCounter.checked(), 0, counts, null, List.of(), null,
            new CraftingAttemptMetrics(), calculation);
        plan.recordDispatchOrder(order);
        return plan;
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
}
