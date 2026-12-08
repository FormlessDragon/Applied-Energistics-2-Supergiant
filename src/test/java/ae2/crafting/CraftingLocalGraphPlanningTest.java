package ae2.crafting;

import ae2.util.CollectionLoops;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;

import static ae2.crafting.CraftingTestNetwork.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingLocalGraphPlanningTest extends CraftingPlanningTestSupport {
    @Test
    void returnedInputsUseTheirFinitePeakRatherThanTheirHistoricalGrossConsumption() {
        long count = Long.MAX_VALUE / 2 + 1;
        var net = new CraftingTestNetwork();
        net.pattern("wear", of("raw", 1, "lens", 2), of("result", 1, "lens", 1));
        net.store("raw", count);
        net.store("lens", count + 2);
        var plan = (CraftingPlan) net.plan("result", count);
        complete(net, plan, "result", count);
        materials(plan.usedItems(), "raw", count, "lens", count + 2);
        assertNull(plan.tree());
        assertNull(CraftingTestNetwork.replay(plan));
    }

    @Test
    @Timeout(20)
    void independentReturningComponentsKeepTheirSeedsAndBatchTheirConsumers() {
        var net = new CraftingTestNetwork();
        var finish = new ArrayList<Object>();
        for (int component = 0; component < 16; component++) {
            String a = "a-" + component, b = "b-" + component, part = "part-" + component;
            net.pattern("exchange-" + component, of(a, 4), of(b, 1, "slag", 1));
            net.pattern("grow-" + component, of(b, 1, "fuel", 1), of(a, 5));
            net.pattern("part-" + component, of(a, 1), of(part, 1));
            net.store(a, 4);
            finish.add(part);
            finish.add(10_000);
        }
        net.pattern("finish", finish.toArray(), of("result", 1));
        net.store("fuel", 160_000);
        var plan = (CraftingPlan) net.plan("result", 1);
        complete(net, plan, "result", 1);
        assertNull(plan.tree());
        assertTrue(CollectionLoops.sumLong(plan.patternTimes().keySet(), plan.patternTimes()::getLong) > 400_000);
        long steps = CollectionLoops.sumLong(plan.dispatchOrder(), batch -> batch.steps().size());
        assertTrue(steps < 20_000, "the certificate must describe batches rather than each craft: " + steps);
        assertNull(CraftingTestNetwork.replay(plan));
    }

    @Test
    void finiteAlternativeProducersSplitTheRequestWithoutAWholeTreeAttempt() {
        var net = new CraftingTestNetwork();
        var preferred = net.pattern("preferred", 10, of("raw", 3), of("result", 1, "slag", 1));
        var alternative = net.pattern("alternative", 5, of("other", 1), of("result", 1));
        net.store("raw", 5);
        net.store("other", 1);
        var plan = (CraftingPlan) net.plan("result", 2);
        complete(net, plan, "result", 2);
        materials(plan.usedItems(), "raw", 3, "other", 1);
        assertEquals(1, plan.patternTimes().getLong(preferred));
        assertEquals(1, plan.patternTimes().getLong(alternative));
        assertNull(plan.tree());
        assertNull(CraftingTestNetwork.replay(plan));
    }

    @Test
    @Timeout(10)
    void multiOutputRootDoesNotExpandItsSharedDependenciesAsATree() {
        var net = new CraftingTestNetwork();
        net.pattern("base-left", of("ore", 1), of("left-0", 1));
        net.pattern("base-right", of("ore", 1), of("right-0", 1));
        for (int level = 1; level <= 16; level++) {
            var inputs = of("left-" + (level - 1), 1, "right-" + (level - 1), 1);
            net.pattern("left-" + level, inputs, of("left-" + level, 1));
            net.pattern("right-" + level, inputs, of("right-" + level, 1));
        }
        net.pattern("finish", of("left-16", 1, "right-16", 1), of("result", 1, "byproduct", 1));
        net.store("ore", 131_072);
        var plan = (CraftingPlan) net.plan("result", 1);
        complete(net, plan, "result", 1);
        materials(plan.usedItems(), "ore", 131_072);
        assertNull(plan.tree(), "a fixed multi-output recipe must retain graph planning");
        assertTrue(plan.attemptMetrics().graphCalculationNanos() > 0);
        assertNull(CraftingTestNetwork.replay(plan));
    }

    @Test
    @Timeout(10)
    void reusableToolCoordinatesItsConsumersWithoutExpandingOrdinaryProducers() {
        var net = new CraftingTestNetwork();
        net.container("tool", "tool");
        net.pattern("leaf", of("ore", 1), of("leaf", 1));
        net.pattern("part", of("leaf", 1, "tool", 1), of("part", 1));
        net.pattern("finish", of("part", 64), of("result", 1));
        net.store("ore", 64);
        net.store("tool", 1);
        var plan = (CraftingPlan) net.plan("result", 1);
        complete(net, plan, "result", 1);
        materials(plan.usedItems(), "ore", 64, "tool", 1);
        assertNull(plan.tree(), "compatibility transactions must not replace the request with a legacy tree");
        assertTrue(plan.attemptMetrics().localComponentPlans() > 0);
        assertNull(CraftingTestNetwork.replay(plan));
    }
}
