package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.debug.TileCraftingTreeTest;
import net.minecraft.init.Blocks;
import net.minecraft.item.ItemStack;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Uses the in-game END generator, whose 2,999 intermediates all share one NBT variant group.
 */
@Tag("crafting-benchmark")
class CraftingDebugTreeBenchmarkTest extends CraftingPlanningTestSupport {
    private enum Profile { OFF, BASIC, DETAILED }
    private static final Profile PROFILE = Profile.valueOf(System.getProperty("ae2.end.profile", "OFF"));

    private enum Layout { SINGLE, DISTRIBUTED }

    private static final Layout LAYOUT = Layout.valueOf(System.getProperty("ae2.end.layout", "DISTRIBUTED"));

    private static CraftingTestNetwork network(List<IPatternDetails> patterns) {
        var net = new CraftingTestNetwork();
        switch (LAYOUT) {
            case SINGLE -> net.addPatternGroup(patterns);
            case DISTRIBUTED -> patterns.forEach(pattern -> net.addPattern(pattern, 0));
        }
        return net;
    }

    private static void verify(CraftingPlan plan, List<IPatternDetails> patterns, long[] expected,
                               AEItemKey cobble, long raw) {
        assertEquals(patterns.size(), plan.patternTimes().size());
        for (int i = 0; i < patterns.size(); i++)
            assertEquals(expected[i], plan.patternTimes().getLong(patterns.get(i)));
        materials(plan.usedItems(), cobble, raw);
        materials(plan.missingItems());
        assertFalse(plan.simulation());
        assertEquals(0, plan.attemptMetrics().displayMaterializationNanos());
        assertEquals(0, plan.attemptMetrics().localReplans());
    }

    static List<Long> seeds() {
        var seed = System.getProperty("ae2.end.seed");
        return seed == null ? List.of(0x6A09E667F3BCC909L, 1L) : List.of(Long.parseLong(seed));
    }

    @jdk.jfr.Name("ae2.END")
    @jdk.jfr.StackTrace(false)
    static class Sample extends jdk.jfr.Event {
        public String profile = PROFILE.name();
        public String layout = LAYOUT.name();
        public long seed;
        public int network;
        public String phase;
        @jdk.jfr.Timespan
        public long elapsed;
    }

    private static jdk.jfr.Recording recording;

    @org.junit.jupiter.api.BeforeAll
    static void startRecording() throws Exception {
        if (PROFILE == Profile.OFF) return;
        if (System.getProperty("ae2.end.jfr") == null) throw new IllegalArgumentException("Missing end.jfr");
        recording = new jdk.jfr.Recording();
        recording.enable("jdk.GarbageCollection");
        recording.enable("jdk.GCHeapSummary");
        recording.enable(Sample.class);
        recording.enable(ae2.crafting.planning.RequestTrace.class);
        recording.enable(ae2.crafting.planning.SnapshotTrace.class);
        recording.enable(ae2.crafting.planning.WorkerTrace.class);
        recording.enable(ae2.crafting.planning.WorkerTrace.BuildStage.class);
        if (PROFILE == Profile.DETAILED) recording.enable(ae2.crafting.planning.SnapshotTrace.IndexWrites.class);
        recording.start();
    }

    @org.junit.jupiter.api.AfterAll
    static void finishRecording() throws Exception {
        if (recording == null) return;
        try (var flight = recording) {
            flight.stop();
            flight.dump(java.nio.file.Path.of(System.getProperty("ae2.end.jfr")));
        }
    }

    @ParameterizedTest(name = "END quantity changes seed={0}")
    @MethodSource("seeds")
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    void endQuantityChanges(long seed) throws Exception {
        memo(10_000);
        var generator = TileCraftingTreeTest.class.getDeclaredMethod("generatePatterns", long.class, List.class);
        generator.setAccessible(true);
        var patterns = new ArrayList<IPatternDetails>();
        generator.invoke(null, seed, patterns);
        var output = patterns.getLast().getPrimaryOutput().what();
        var cobble = AEItemKey.of(new ItemStack(Blocks.COBBLESTONE));
        int preheat = Integer.getInteger("ae2.end.preheat", 0);
        int networks = Integer.getInteger("ae2.end.networks", 3);
        int[] quantities = {1, 2, 12, 1};
        for (int round = -preheat; round < networks; round++) {
            var net = network(patterns);
            net.store(cobble, 12_000L * 12);
            net.tickPeriodNanos = TimeUnit.MILLISECONDS.toNanos(50);
            for (int i = 0; i < quantities.length; i++) {
                int amount = quantities[i];
                var sample = new Sample();
                sample.seed = seed;
                sample.network = round;
                sample.phase = i == 0 ? "cold" : i == quantities.length - 1 ? "return" : "change-" + amount;
                sample.begin();
                long start = System.nanoTime();
                var plan = net.plan(output, amount);
                sample.elapsed = System.nanoTime() - start;
                sample.commit();
                assertFalse(plan.simulation());
                materials(plan.usedItems(), cobble, 12_000L * amount);
                assertEquals(patterns.size(), plan.patternTimes().size());
                System.out.println("AMOUNT," + round + "," + sample.phase + "," + sample.elapsed);
            }
        }
    }

    @ParameterizedTest(name = "TileCraftingTreeTest END seed={0}")
    @MethodSource("seeds")
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    void endColdAndWarmCalculation(long seed) throws Exception {
        memo(10_000);
        var generator = TileCraftingTreeTest.class.getDeclaredMethod("generatePatterns", long.class, List.class);
        generator.setAccessible(true);
        var patterns = new ArrayList<IPatternDetails>(3000);
        generator.invoke(null, seed, patterns);
        assertEquals(3000, patterns.size());
        var byOutput = new IdentityHashMap<AEKey, Integer>();
        for (int i = 0; i < patterns.size(); i++) byOutput.put(patterns.get(i).getPrimaryOutput().what(), i);
        var demand = new long[patterns.size()];
        demand[demand.length - 1] = 1;
        long raw = 0;
        for (int i = patterns.size() - 1; i >= 0; i--) {
            for (var input : patterns.get(i).getInputs()) {
                var stack = input.possibleInputs()[0];
                long count = stack.amount() * input.getMultiplier() * demand[i];
                var producer = byOutput.get(stack.what());
                if (producer == null) raw += count;
                else demand[producer] += count;
            }
        }
        assertEquals(12_000, raw);
        var output = patterns.getLast().getPrimaryOutput().what();
        var cobble = AEItemKey.of(new ItemStack(Blocks.COBBLESTONE));
        int warmups = Integer.getInteger("ae2.debugTreeWarmups", 8);
        int samples = Integer.getInteger("ae2.debugTreeSamples", 20);
        int preheat = Integer.getInteger("ae2.end.preheat", 0);
        var cold = new long[Integer.getInteger("ae2.end.networks", 3)];
        var warm = new long[samples * cold.length];
        var graph = new long[warm.length];
        var rows = new StringBuilder();
        for (int round = -preheat; round < cold.length; round++) {
            var net = network(patterns);
            net.store(cobble, raw);
            for (int i = -1; i < (round < 0 ? 0 : warmups + samples); i++) {
                String phase = round < 0 ? "preheat" : i < 0 ? "cold" : i < warmups ? "warmup" : "warm";
                Sample event = null;
                if (recording != null) {
                    event = new Sample();
                    event.seed = seed;
                    event.network = round;
                    event.phase = phase;
                    event.begin();
                }
                long start = System.nanoTime();
                var plan = (CraftingPlan) net.plan(output, 1);
                long elapsed = System.nanoTime() - start;
                if (event != null) {
                    event.elapsed = elapsed;
                    event.commit();
                }
                if (round >= 0 && i < 0) cold[round] = elapsed;
                if (i >= warmups) {
                    int index = round * samples + i - warmups;
                    warm[index] = elapsed;
                    graph[index] = plan.attemptMetrics().graphCalculationNanos();
                }
                rows.append("ENDROW,").append(seed).append(',').append(round).append(',').append(phase)
                    .append(',').append(i).append(',').append(elapsed).append(System.lineSeparator());
                verify(plan, patterns, demand, cobble, raw);
            }
        }
        System.out.print(rows);
        Arrays.sort(cold);
        Arrays.sort(warm);
        Arrays.sort(graph);
        System.out.printf(Locale.ROOT,
            "debug-END seed=%d: cold median=%.3f ms; warm median=%.3f ms p90=%.3f ms; graph median=%.3f ms%n",
            seed, cold[cold.length / 2] / 1e6, warm[warm.length / 2] / 1e6, warm[warm.length * 9 / 10] / 1e6,
            graph[graph.length / 2] / 1e6);
    }
}
