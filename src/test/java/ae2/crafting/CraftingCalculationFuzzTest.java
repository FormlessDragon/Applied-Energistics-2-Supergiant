package ae2.crafting;

import ae2.core.AEConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import static ae2.crafting.CraftingTestNetwork.names;
import static ae2.crafting.CraftingTestNetwork.replay;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Random small networks with cycles, byproducts, alternative patterns, input variants and catalysts: every plan the
 * calculation must produce a plan that runs on a crafting CPU once its missing inputs are supplied.
 */
class CraftingCalculationFuzzTest {
    private static final int RUNS = 1500;

    private static void check(String label) {
        var problems = new ArrayList<String>();
        int plans = 0;
        int failures = 0;
        for (int seed = 0; seed < RUNS; seed++) {
            var fuzz = network(seed);
            var net = fuzz.net();
            String target = fuzz.target();
            long amount = fuzz.amount();
            try {
                var plan = net.plan(target, amount);
                plans++;
                if (!plan.finalOutput().what().equals(CraftingTestNetwork.key(target))
                    || plan.finalOutput().amount() != amount) {
                    problems.add("seed " + seed + ": changed the requested output: " + plan.finalOutput());
                }
                for (var entry : plan.usedItems()) {
                    if (entry.getLongValue() < 0 || entry.getLongValue() > net.stock.get(entry.getKey())) {
                        problems.add("seed " + seed + ": used unavailable stock: " + entry);
                    }
                }
                var verdict = replay(plan);
                if (verdict != null) {
                    problems.add("seed " + seed + ": " + verdict + ", crafts " + plan.patternTimes() + ", used "
                        + names(plan.usedItems()) + ", missing " + names(plan.missingItems()));
                }
            } catch (CraftingCalculationFailure refused) {
                failures++;
                problems.add("seed " + seed + " refused: " + refused.getMessageKey());
            } catch (RuntimeException e) {
                problems.add("seed " + seed + " threw " + e);
            }
        }
        System.out.printf("fuzz (%s): %d plans, %d reported failures, %d problems%n", label, plans, failures,
            problems.size());
        for (var problem : problems) {
            System.out.println("fuzz problem (" + label + ") " + problem);
        }
        assertTrue(problems.isEmpty(), () -> String.join("\n", problems));
    }

    static Fuzz network(int seed) {
        var random = new Random(seed);
        var net = new CraftingTestNetwork();
        String prefix = "f" + seed + "_";
        int items = 4 + random.nextInt(8);
        for (int i = 2; i < items; i++) {
            int patterns = random.nextInt(10) < 7 ? 1 : 2;
            for (int p = 0; p < patterns; p++) {
                List<Object> in = new ArrayList<>();
                var names = new HashSet<String>();
                int inputs = 1 + random.nextInt(3);
                for (int c = 0; c < inputs; c++) {
                    // Mostly lower items, sometimes a higher one for cycles
                    int from = random.nextInt(10) < 8 ? random.nextInt(i) : random.nextInt(items);
                    String name = prefix + from;
                    if (!names.add(name)) continue;
                    if (random.nextInt(8) == 0) name = name + "|" + prefix + random.nextInt(items);
                    in.add(name);
                    in.add(1 + random.nextInt(3));
                }
                if (random.nextInt(10) == 0) {
                    in.add(prefix + "cat");
                    in.add(1);
                }
                List<Object> out = new ArrayList<>();
                out.add(prefix + i);
                out.add(1 + random.nextInt(3));
                if (random.nextInt(4) == 0) {
                    int byproduct = random.nextInt(items);
                    if (byproduct != i) {
                        out.add(prefix + byproduct);
                        out.add(1);
                    }
                }
                if (in.contains(prefix + "cat")) {
                    out.add(prefix + "cat");
                    out.add(1);
                }
                net.pattern(prefix + "p" + i + "_" + p, in.toArray(), out.toArray());
            }
        }
        for (int i = 0; i < items; i++) {
            if (random.nextInt(3) > 0) net.store(prefix + i, random.nextInt(40));
        }
        if (random.nextBoolean()) net.store(prefix + "cat", 1);
        return new Fuzz(net, prefix + (items - 1), 1 + random.nextInt(30));
    }

    @Test
    void everyPlanRuns() {
        check("memo cache on");
    }

    // These networks have a route that does not require any of the requested output as a missing input.
    @ParameterizedTest
    @ValueSource(ints = {54, 83, 207, 325, 425, 502, 542, 543, 781, 1101, 1146, 1164, 1179, 1191, 1202, 1231, 1370, 2808})
    void aFailedProducerDoesNotDiscardAnExecutableRoute(int seed) {
        var sample = network(seed);
        for (int attempt = 0; attempt < 2; attempt++) {
            var plan = sample.net().plan(sample.target(), sample.amount());
            assertEquals(CraftingTestNetwork.key(sample.target()), plan.finalOutput().what());
            assertEquals(sample.amount(), plan.finalOutput().amount());
            assertEquals(0, CraftingTestNetwork.missing(plan, sample.target()), sample.net()::describe);
            assertNull(replay(plan), sample.net()::describe);
            if (seed == 1179) {
                // Making more of item 7 returns one item 1 but costs 1.5 of it upstream.
                assertEquals(43, CraftingTestNetwork.missing(plan, "f1179_1"));
                assertEquals(93, CraftingTestNetwork.missing(plan, "f1179_0"));
            }
        }
    }

    @Test
    void divergentComponentCannotSettleBySaturatingTheConsumedAmount() {
        var sample = network(2490);
        var plan = sample.net().plan(sample.target(), sample.amount());
        assertTrue(CraftingTestNetwork.missing(plan, sample.target()) < sample.amount());
        assertNull(replay(plan), sample.net()::describe);
    }

    @Test
    void everyPlanRunsWithoutMemoCache() {
        int previous = AEConfig.CRAFTING.memoizationCacheSize;
        AEConfig.CRAFTING.memoizationCacheSize = 0;
        try {
            check("memo cache off");
        } finally {
            AEConfig.CRAFTING.memoizationCacheSize = previous;
        }
    }

    record Fuzz(CraftingTestNetwork net, String target, long amount) {
    }
}
