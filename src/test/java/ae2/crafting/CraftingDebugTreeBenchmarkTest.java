package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.crafting.pattern.AEProcessingPattern;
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
    private enum Profile { OFF, BASIC, DETAILED, PAIRED, SCHEDULING }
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

    /** Each distinct root reaches the same decoded processing tree but has its own request graph. */
    @org.junit.jupiter.api.Test
    void processingRoots() {
        memo(10_000);
        var patterns = new ArrayList<IPatternDetails>();
        var ore = AEItemKey.of(new ItemStack(Blocks.COBBLESTONE));
        var level = new ArrayList<AEItemKey>();
        for (int i = 0; i < 2048; i++) {
            level.add(processing(patterns, List.of(new GenericStack(ore, 2))));
        }
        while (level.size() > 1) {
            var next = new ArrayList<AEItemKey>();
            for (int i = 0; i < level.size(); i += 2) {
                next.add(processing(patterns, List.of(new GenericStack(level.get(i), 1),
                    new GenericStack(level.get(i + 1), 1))));
            }
            level = next;
        }
        int reachable = patterns.size() + 1;
        var roots = new ArrayList<AEItemKey>();
        int preheat = Integer.getInteger("ae2.end.preheat", 4);
        int requests = Integer.getInteger("ae2.end.networks", 12);
        for (int i = -preheat; i < requests; i++) {
            roots.add(processing(patterns, List.of(new GenericStack(level.getFirst(), 1))));
        }
        var net = new CraftingTestNetwork();
        net.addPatternGroup(patterns);
        net.store(ore, 4096);
        for (int i = -preheat; i < requests; i++) {
            var sample = new Sample();
            sample.network = i;
            sample.phase = "processing";
            sample.begin();
            long start = System.nanoTime();
            var plan = net.plan(roots.get(i + preheat), 1);
            sample.elapsed = System.nanoTime() - start;
            sample.commit();
            assertFalse(plan.simulation());
            materials(plan.usedItems(), ore, 4096);
            materials(plan.missingItems());
            assertEquals(reachable, plan.patternTimes().size());
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void processingCycleAndSubstitution(boolean cycle) {
        verifyProcessingNetwork(ae2.crafting.fixtures.ProcessingNetwork.create(cycle));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {128, 512})
    void processingRing(int length) {
        verifyProcessingNetwork(ae2.crafting.fixtures.ProcessingNetwork.ring(length));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {128, 512})
    void processingMixedRing(int length) {
        verifyProcessingNetwork(ae2.crafting.fixtures.ProcessingNetwork.mixedRing(length));
    }

    /** Record each proof on a fresh network so cached plans cannot hide cycle replay costs. */
    @org.junit.jupiter.api.Test
    void processingRingSeries() {
        int warmups = Integer.getInteger("ae2.end.preheat", 4);
        int rounds = Integer.getInteger("ae2.end.networks", 16);
        for (int i = -warmups; i < rounds; i++) {
            var fixture = ae2.crafting.fixtures.ProcessingNetwork.ring(512);
            var sample = new Sample();
            sample.phase = "ring";
            sample.network = i;
            sample.begin();
            verifyProcessingNetwork(fixture);
            sample.commit();
        }
    }

    private void verifyProcessingNetwork(ae2.crafting.fixtures.ProcessingNetwork fixture) {
        var net = network(fixture.patterns());
        net.store(fixture.seed(), 1);
        net.store(fixture.fuel(), fixture.quantity());
        var plan = net.plan(fixture.target(), fixture.quantity());
        assertFalse(plan.simulation());
        materials(plan.missingItems());
        materials(plan.usedItems(), fixture.seed(), 1, fixture.fuel(), fixture.quantity());
        for (var pattern : fixture.patterns()) assertEquals(fixture.quantity(), plan.patternTimes().getLong(pattern));
    }

    /** Two decoded processing branches consume both shared intermediate stock and ordinary raw items. */
    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0, 32, 64})
    void processingSharedStock(int stored) {
        var patterns = new ArrayList<IPatternDetails>();
        var sand = AEItemKey.of(new ItemStack(Blocks.SAND));
        var gravel = AEItemKey.of(new ItemStack(Blocks.GRAVEL));
        var shared = processing(patterns, List.of(new GenericStack(sand, 2), new GenericStack(gravel, 1)));
        var left = processing(patterns, List.of(new GenericStack(shared, 1), new GenericStack(sand, 1)));
        var right = processing(patterns, List.of(new GenericStack(gravel, 1), new GenericStack(shared, 1)));
        var root = processing(patterns, List.of(new GenericStack(left, 1), new GenericStack(right, 1)));
        for (var layout : Layout.values()) {
            var net = new CraftingTestNetwork();
            if (layout == Layout.SINGLE) net.addPatternGroup(patterns);
            else patterns.forEach(pattern -> net.addPattern(pattern, 0));
            net.store(sand, 160);
            net.store(gravel, 96);
            if (stored > 0) net.store(shared, stored);
            var sample = new Sample();
            sample.phase = "shared-" + stored;
            sample.layout = layout.name();
            sample.begin();
            long start = System.nanoTime();
            var plan = net.plan(root, 32);
            sample.elapsed = System.nanoTime() - start;
            sample.commit();
            assertFalse(plan.simulation());
            materials(plan.usedItems(), shared, stored, sand, 160 - 2 * stored, gravel, 96 - stored);
            materials(plan.missingItems());
            assertEquals(64 - stored, plan.patternTimes().getLong(patterns.getFirst()));
            for (int i = 1; i < patterns.size(); i++) assertEquals(32, plan.patternTimes().getLong(patterns.get(i)));
        }
    }

    private static AEItemKey processing(List<IPatternDetails> patterns, List<GenericStack> inputs) {
        var stack = new ItemStack(Blocks.STONE);
        var tag = new net.minecraft.nbt.NBTTagCompound();
        tag.setInteger("processing", patterns.size());
        stack.setTagCompound(tag);
        var output = AEItemKey.of(stack);
        var encoded = new ItemStack(net.minecraft.init.Items.PAPER);
        AEProcessingPattern.encode(encoded, inputs,
            List.of(new GenericStack(output, 1)));
        patterns.add(new AEProcessingPattern(AEItemKey.of(encoded)));
        return output;
    }

    static List<Long> seeds() {
        var seed = System.getProperty("ae2.end.seed");
        return seed == null ? List.of(0x6A09E667F3BCC909L, 1L) : List.of(Long.parseLong(seed));
    }

    @jdk.jfr.Name("ae2.END")
    @jdk.jfr.StackTrace(false)
    static class Sample extends jdk.jfr.Event {
        public String profile = active.name();
        public String layout = LAYOUT.name();
        public long seed;
        public int network;
        public String phase;
        @jdk.jfr.Timespan
        public long elapsed;
    }

    private static jdk.jfr.Recording recording;
    private static Profile active = PROFILE;

    private static final int MEMBERS = PROFILE == Profile.PAIRED ? 2 : 1;

    /** Alternate AB and BA pairs on fresh networks; settings changes occur outside request timing. */
    private static int selectProfile(int run) {
        int round = Math.floorDiv(run, MEMBERS);
        if (PROFILE != Profile.PAIRED) return round;
        int member = Math.floorMod(run, MEMBERS);
        active = (round & 1) == member ? Profile.BASIC : Profile.DETAILED;
        if (active == Profile.DETAILED) recording.enable(ae2.crafting.planning.SnapshotTrace.IndexWrites.class);
        else recording.disable(ae2.crafting.planning.SnapshotTrace.IndexWrites.class);
        return round;
    }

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
        if (PROFILE == Profile.DETAILED) recording.enable(ae2.crafting.planning.WorkerTrace.EdgeReads.class);
        if (PROFILE == Profile.SCHEDULING) {
            recording.enable(ae2.crafting.planning.SchedulingTrace.class);
            for (String name : List.of("jdk.Compilation", "jdk.GCPhasePause", "jdk.ThreadPark", "jdk.JavaMonitorWait"))
                recording.enable(name).withoutStackTrace().withThreshold(java.time.Duration.ofNanos(100_000));
        }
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
        for (int run = -preheat * MEMBERS; run < networks * MEMBERS; run++) {
            int round = selectProfile(run);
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
                System.out.println("AMOUNT," + round + "," + sample.phase + "," + sample.elapsed + "," + active);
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
        int networks = Integer.getInteger("ae2.end.networks", 3);
        var cold = new long[MEMBERS][networks];
        var warm = new long[MEMBERS][samples * networks];
        var graph = new long[MEMBERS][samples * networks];
        var rows = new StringBuilder();
        for (int run = -preheat * MEMBERS; run < networks * MEMBERS; run++) {
            int round = selectProfile(run);
            var net = network(patterns);
            int group = MEMBERS == 2 && active == Profile.DETAILED ? 1 : 0;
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
                if (round >= 0 && i < 0) cold[group][round] = elapsed;
                if (i >= warmups) {
                    int index = round * samples + i - warmups;
                    warm[group][index] = elapsed;
                    graph[group][index] = plan.attemptMetrics().graphCalculationNanos();
                }
                rows.append("ENDROW,").append(active).append(',').append(seed).append(',').append(round).append(',').append(phase)
                    .append(',').append(i).append(',').append(elapsed).append(System.lineSeparator());
                verify(plan, patterns, demand, cobble, raw);
            }
        }
        System.out.print(rows);
        for (int i = 0; i < MEMBERS; i++) {
            var profile = PROFILE == Profile.PAIRED ? (i == 0 ? Profile.BASIC : Profile.DETAILED) : PROFILE;
            summarize(seed, profile, cold[i], warm[i], graph[i]);
        }
    }

    private static void summarize(long seed, Profile profile, long[] cold, long[] warm, long[] graph) {
        Arrays.sort(cold);
        Arrays.sort(warm);
        Arrays.sort(graph);
        System.out.printf(Locale.ROOT,
            "debug-END profile=%s seed=%d: cold median=%.3f ms; warm median=%.3f ms p90=%.3f ms; graph median=%.3f ms%n",
            profile, seed, cold[cold.length / 2] / 1e6, warm[warm.length / 2] / 1e6, warm[warm.length * 9 / 10] / 1e6,
            graph[graph.length / 2] / 1e6);
    }
}
