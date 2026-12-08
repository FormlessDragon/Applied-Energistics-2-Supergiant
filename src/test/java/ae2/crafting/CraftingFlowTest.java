package ae2.crafting;

import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.AmountOverflowException;
import ae2.api.stacks.KeyCounter;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static ae2.crafting.CraftingTestNetwork.key;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CraftingFlowTest extends CraftingPlanningTestSupport {
    @Test
    void sparseCompositionAndReusableBuilderMatchEveryExpandedPrefix() {
        var random = new Random(417);
        for (int trial = 0; trial < 200; trial++) {
            var index = new CraftingFlow.Index();
            var combined = CraftingFlow.EMPTY;
            var builder = new CraftingFlow.Builder(index);
            long[] balance = new long[5], required = new long[5], maximum = new long[5];
            for (int step = 0; step < 30; step++) {
                var delta = new AEKey2LongMap.CheckedOpenHashMap();
                var peak = KeyCounter.checked();
                int material = random.nextInt(5), consumed = random.nextInt(5), produced = random.nextInt(5);
                var key = key("flow-" + material);
                delta.addTo(key, produced - consumed);
                peak.add(key, consumed);
                var unit = CraftingFlow.of(index, delta, peak);
                int repeats = 1 + random.nextInt(4);
                combined = CraftingFlow.append(index, combined, unit, repeats);
                builder.append(unit, repeats);
                for (int r = 0; r < repeats; r++) {
                    required[material] = Math.max(required[material], consumed - balance[material]);
                    balance[material] += produced - consumed;
                    maximum[material] = Math.max(maximum[material], balance[material]);
                }
                var frozen = builder.freeze();
                assertArrayEquals(combined.keys, frozen.keys);
                assertArrayEquals(combined.delta, frozen.delta);
                assertArrayEquals(combined.peak, frozen.peak);
                assertArrayEquals(combined.rise, frozen.rise);
            }
            Object[] keys = index.keys.elements();
            for (int i = 0; i < combined.keys.length; i++) {
                int material = Integer.parseInt(keys[combined.keys[i]].toString().substring("flow-".length()));
                assertEquals(balance[material], combined.delta[i]);
                assertEquals(required[material], combined.peak[i]);
                assertEquals(maximum[material], combined.rise[i]);
            }
            var snapshot = builder.freeze();
            builder.clear();
            assertEquals(0, builder.freeze().keys.length);
            assertArrayEquals(combined.delta, snapshot.delta, "scratch reuse must not mutate frozen summaries");
        }
    }

    @Test
    void hugeCatalystRepetitionsRemainFiniteAndOverflowIsReported() {
        var index = new CraftingFlow.Index();
        var delta = new AEKey2LongMap.CheckedOpenHashMap();
        var peak = KeyCounter.checked();
        delta.put(key("catalyst"), 0);
        peak.add(key("catalyst"), 1);
        var catalyst = CraftingFlow.of(index, delta, peak);
        var result = CraftingFlow.append(index, CraftingFlow.EMPTY, catalyst, Long.MAX_VALUE);
        assertEquals(1, result.peak[0]);
        assertEquals(0, result.delta[0]);
        delta.put(key("catalyst"), -1);
        peak.set(key("catalyst"), 2);
        var loss = CraftingFlow.of(index, delta, peak);
        assertThrows(AmountOverflowException.class,
            () -> CraftingFlow.append(index, CraftingFlow.EMPTY, loss, Long.MAX_VALUE));
    }
}
