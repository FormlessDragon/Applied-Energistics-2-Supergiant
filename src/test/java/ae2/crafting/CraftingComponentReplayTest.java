package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AmountOverflowException;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.core.AEConfig;
import ae2.crafting.execution.CraftingCpuTestDriver;
import ae2.util.CollectionLoops;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static ae2.crafting.CraftingTestNetwork.key;
import static ae2.crafting.CraftingTestNetwork.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingComponentReplayTest extends CraftingPlanningTestSupport {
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
    void materialLedgerWidensOnlyWhenNeededAndPreservesCancellation() {
        var net = new CraftingTestNetwork();
        var counts = new Object2LongOpenHashMap<IPatternDetails>();
        var recycle = net.pattern("recycle", of("raw", Long.MAX_VALUE), of("raw", Long.MAX_VALUE - 1, "result", 1));
        counts.put(recycle, 2);
        var plan = new CraftingPlan(new GenericStack(key("result"), 2), 0, false, false, KeyCounter.checked(),
            KeyCounter.checked(), KeyCounter.checked(), 0, counts, null, List.of(), null, new CraftingAttemptMetrics(), null);
        materials(CraftingCpuReplay.materialDeficits(plan), "raw", 2);
        var allowance = KeyCounter.checked();
        allowance.add(key("raw"), 2);
        materials(CraftingCpuReplay.materialDeficits(plan, allowance));

        counts.clear();
        counts.put(net.pattern("consume", of("raw", Long.MAX_VALUE), of("result", 1)), 2);
        assertThrows(AmountOverflowException.class, () -> CraftingCpuReplay.materialDeficits(plan));
        plan.usedItems().add(key("raw"), Long.MAX_VALUE);
        materials(CraftingCpuReplay.materialDeficits(plan), "raw", Long.MAX_VALUE);
        materials(CraftingCpuReplay.materialDeficits(plan, allowance), "raw", Long.MAX_VALUE - 2);
    }

    @Test
    void resourceWakeupsCrossBitmapWordsAndPreserveLongCirculatingSeeds() throws Exception {
        for (int length : new int[]{63, 64, 65, 129}) {
            var net = new CraftingTestNetwork();
            var counts = new Object2LongOpenHashMap<IPatternDetails>();
            long crafts = 101;
            for (int i = length - 1; i >= 0; i--) {
                var p = net.pattern("relay-" + i, of("seed-" + i, 1),
                    i == length - 1 ? of("seed-0", 1, "result", 1) : of("seed-" + (i + 1), 1));
                p.staticExecution = true;
                counts.put(p, crafts);
            }
            var used = KeyCounter.checked();
            used.add(key("seed-0"), 1);
            var calculation = net.calculation(key("result"), crafts);
            var plan = new CraftingPlan(new GenericStack(key("result"), crafts), 0, false, false,
                used, KeyCounter.checked(), KeyCounter.checked(), 0, counts, null, List.of(), null,
                new CraftingAttemptMetrics(), calculation);
            assertTrue(CraftingCpuReplay.runs(plan, calculation));
            assertNull(CraftingTestNetwork.replay(plan));
            assertNotNull(CraftingOrderReplay.requiredStock(plan, plan.dispatchOrder(), calculation));
        }
    }

    @Test
    void secondaryOutputCyclesAndSharedCatalystsExecuteWithDelayedReturnsAndReloads() throws Exception {
        var random = new Random(631);
        for (int trial = 0; trial < 80; trial++) {
            var net = new CraftingTestNetwork();
            var patterns = new ObjectArrayList<CraftingTestNetwork.TestPattern>();
            var counts = new Object2LongOpenHashMap<IPatternDetails>();
            var used = KeyCounter.checked();
            var finishInputs = new ObjectArrayList<Object>();
            int crafts = 1 + random.nextInt(20);
            boolean sharedTool = trial % 2 == 0;
            for (int component = 0; component < 2; component++) {
                String a = "a" + component, b = "b" + component, fuel = "fuel" + component;
                String dust = "dust" + component, part = "part" + component;
                int seed = 1 + random.nextInt(4);
                var source = net.pattern("source" + component, of("raw" + component, 1), of(fuel, 1));
                var inputs = new ObjectArrayList<Object>(List.of(a, seed));
                var outputs = new ObjectArrayList<Object>(List.of(dust, 1, b, 2));
                if (sharedTool) {
                    inputs.add("tool");
                    inputs.add(1);
                    outputs.add("tool");
                    outputs.add(1);
                }
                var exchange = net.pattern("exchange" + component, inputs.toArray(), outputs.toArray());
                var recover = net.pattern("recover" + component, of(b, 2, fuel, 1), of(a, seed + 1));
                var consume = net.pattern("consume" + component, of(a, 1), of(part, 1));
                patterns.add(source);
                patterns.add(exchange);
                patterns.add(recover);
                patterns.add(consume);
                used.add(key(a), seed);
                used.add(key("raw" + component), crafts);
                finishInputs.add(dust);
                finishInputs.add(1);
                finishInputs.add(part);
                finishInputs.add(1);
            }
            if (sharedTool) used.add(key("tool"), 1);
            var finish = net.pattern("finish", finishInputs.toArray(), of("result", 1));
            patterns.add(finish);
            Object[] elements = patterns.elements();
            for (int i = 0, size = patterns.size(); i < size; i++) {
                var pattern = (CraftingTestNetwork.TestPattern) elements[i];
                pattern.staticExecution = true;
                counts.put(pattern, crafts);
            }
            var calculation = net.calculation(key("result"), crafts);
            var plan = new CraftingPlan(new GenericStack(key("result"), crafts), 0, false, false,
                used, KeyCounter.checked(), KeyCounter.checked(), 0, counts, null, List.of(), null,
                new CraftingAttemptMetrics(), calculation);
            assertTrue(CraftingCpuReplay.runs(plan, calculation), "trial=" + trial);
            assertNotNull(CraftingOrderReplay.requiredStock(plan, plan.dispatchOrder(), calculation));
            assertNull(CraftingTestNetwork.replay(plan));
            if (trial < 8) {
                var cache = new CraftingExecutionCache();
                var originalOrder = plan.dispatchOrder();
                cache.remember(plan, calculation);
                assertTrue(cache.apply(plan, calculation));
                assertNotSame(originalOrder, plan.dispatchOrder());
                assertNotNull(CraftingOrderReplay.requiredStock(plan, plan.dispatchOrder(), calculation));
                var cpu = new CraftingCpuTestDriver(plan, CraftingTestNetwork.world());
                used.forEach(cpu::stock);
                var pending = new ObjectArrayList<Delivery>();
                var provider = new ICraftingProvider() {
                    public List<IPatternDetails> getAvailablePatterns() {
                        return new ObjectArrayList<>(patterns);
                    }

                    public boolean isBusy() {
                        return false;
                    }

                    public boolean pushPattern(IPatternDetails pattern, KeyCounter[] inputs, int multiplier) {
                        CollectionLoops.forEach(pattern.getOutputs(), output -> pending.add(new Delivery(output.what(), output.amount() * multiplier)));
                        return true;
                    }
                };
                long produced = 0;
                for (int tick = 0; tick < 5000 && (cpu.remaining() > 0 || !pending.isEmpty()); tick++) {
                    cpu.run(provider, 3);
                    if (tick % 7 == 3) cpu.saveAndRestore();
                    Object[] deliveries = pending.elements();
                    for (int i = 0, size = pending.size(); i < size; i++) {
                        var delivery = (Delivery) deliveries[i];
                        if (delivery.key.equals(key("result"))) produced += delivery.amount;
                        cpu.deliver(delivery.key, delivery.amount);
                    }
                    pending.clear();
                }
                assertEquals(0, cpu.remaining());
                assertEquals(crafts, produced);
            }
        }
    }

    private record Delivery(AEKey key, long amount) {
    }
}
