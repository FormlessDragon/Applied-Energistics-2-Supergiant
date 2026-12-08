package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.KeyCounter;
import ae2.core.AEConfig;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Opt-in real snapshot regression and warmed worker timing; no file or verification work inside the timer.
 */
@EnabledIfEnvironmentVariable(named = "AE2_SNAPSHOT_INPUT", matches = ".+")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class CraftingSnapshotWarmedTest extends CraftingPlanningTestSupport {
    private static final GarbageCollectorMXBean[] COLLECTORS = ManagementFactory.getGarbageCollectorMXBeans()
                                                                                .toArray(GarbageCollectorMXBean[]::new);

    private static AEKey2LongMap amountsOf(KeyCounter counter) {
        var result = new AEKey2LongMap.OpenHashMap(counter.size());
        counter.forEach((key, amount) -> {
            if (amount != 0) result.put(key, amount);
        });
        return result;
    }

    private static void samePlan(CraftingPlan reference, CraftingPlan actual) {
        assertEquals(reference.finalOutput(), actual.finalOutput());
        assertEquals(reference.patternTimes(), actual.patternTimes());
        assertEquals(amountsOf(reference.usedItems()), amountsOf(actual.usedItems()));
        assertEquals(amountsOf(reference.missingItems()), amountsOf(actual.missingItems()));
        assertEquals(amountsOf(reference.emittedItems()), amountsOf(actual.emittedItems()));
        assertNull(actual.tree(), "must not allocate a whole legacy tree");
    }

    private static void appendMaterials(StringBuilder text, String name, KeyCounter counter) {
        text.append(name).append('\n');
        var rows = new ObjectArrayList<String>(counter.size());
        counter.forEach((key, amount) -> {
            if (amount != 0) rows.add(key + ":" + amount + "\n");
        });
        rows.sort(String::compareTo);
        Object[] elements = rows.elements();
        for (int i = 0, size = rows.size(); i < size; i++) text.append((String) elements[i]);
    }

    private static String planSignature(CraftingPlan plan, ObjectArrayList<IPatternDetails> patterns) throws Exception {
        var text = new StringBuilder();
        Object[] elements = patterns.elements();
        for (int i = 0, size = patterns.size(); i < size; i++) {
            long times = plan.patternTimes().getLong(elements[i]);
            if (times != 0) text.append('p').append(i).append(':').append(times).append('\n');
        }
        appendMaterials(text, "usedItems", plan.usedItems());
        appendMaterials(text, "missingItems", plan.missingItems());
        appendMaterials(text, "emittedItems", plan.emittedItems());
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                                                     .digest(text.toString().getBytes(UTF_8)));
    }

    private static Fixture freshFixture(CraftingTestNetwork original, ObjectArrayList<IPatternDetails> patterns,
                                        int[] priorities) {
        var net = new CraftingTestNetwork();
        net.stock.addAll(original.stock);
        Object[] elements = patterns.elements();
        for (int i = 0, size = patterns.size(); i < size; i++) {
            net.addPattern((IPatternDetails) elements[i], priorities[i]);
        }
        return new Fixture(net, CacheBuilder.newBuilder().maximumSize(10_000).build());
    }

    private static long gcCount() {
        long result = 0;
        for (var collector : COLLECTORS) result += Math.max(0, collector.getCollectionCount());
        return result;
    }

    private static long gcMillis() {
        long result = 0;
        for (var collector : COLLECTORS) result += Math.max(0, collector.getCollectionTime());
        return result;
    }

    private static Run calculate(Fixture fixture, AEKey root, long amount, ExecutorService worker,
                                 ThreadMXBean cpu) throws Exception {
        // Constructor snapshots inventory on the driving thread, just as the service does, before worker calculation.
        var calculation = fixture.network().calculation(root, amount, CraftingPerformanceListener.NOOP, fixture.memo());
        var paused = CraftingCalculation.class.getDeclaredField("workerPausedNanos");
        paused.setAccessible(true);
        var classes = ManagementFactory.getClassLoadingMXBean();
        var future = worker.submit(() -> {
            long loaded = classes.getTotalLoadedClassCount(), collections = gcCount(), collectionMillis = gcMillis();
            long cpuStart = cpu.getCurrentThreadCpuTime(), start = System.nanoTime();
            var plan = (CraftingPlan) calculation.run();
            long wall = System.nanoTime() - start, cpuElapsed = cpu.getCurrentThreadCpuTime() - cpuStart;
            return new Run(plan, calculation, wall - paused.getLong(calculation), cpuElapsed,
                classes.getTotalLoadedClassCount() - loaded, gcCount() - collections, gcMillis() - collectionMillis);
        });
        while (!future.isDone()) calculation.simulateFor(Integer.MAX_VALUE);
        return future.get();
    }

    private static JsonObject statistics(ObjectArrayList<Timing> runs, int warmups) {
        int count = runs.size();
        var wall = new long[count];
        var cpu = new long[count];
        var rows = new JsonArray();
        Object[] elements = runs.elements();
        for (int i = 0; i < count; i++) {
            var run = (Timing) elements[i];
            wall[i] = run.activeNanos();
            cpu[i] = run.cpuNanos();
            var row = new JsonObject();
            row.addProperty("activeMillis", wall[i] / 1e6);
            row.addProperty("threadCpuMillis", cpu[i] / 1e6);
            row.addProperty("loadedClasses", run.loadedClasses());
            row.addProperty("gcCount", run.gcCount());
            row.addProperty("gcMillis", run.gcMillis());
            rows.add(row);
        }
        Arrays.sort(wall);
        Arrays.sort(cpu);
        var result = new JsonObject();
        result.addProperty("warmups", warmups);
        result.addProperty("sampleCount", count);
        result.addProperty("activeMedianMillis", (wall[(count - 1) / 2] + wall[count / 2]) / 2e6);
        result.addProperty("activeMinMillis", wall[0] / 1e6);
        result.addProperty("activeP90Millis", wall[(count * 9 - 1) / 10] / 1e6);
        result.addProperty("threadCpuMedianMillis", (cpu[(count - 1) / 2] + cpu[count / 2]) / 2e6);
        result.addProperty("threadCpuMinMillis", cpu[0] / 1e6);
        result.addProperty("threadCpuP90Millis", cpu[(count * 9 - 1) / 10] / 1e6);
        result.add("samples", rows);
        return result;
    }

    @Test
    void warmedSnapshotRemainsExactWithAndWithoutPlannerCaches() throws Exception {
        memo(10_000);
        byte[] bytes = Files.readAllBytes(Path.of(System.getenv("AE2_SNAPSHOT_INPUT")));
        var dataset = new JsonParser().parse(new String(bytes, UTF_8)).getAsJsonObject();
        var fixtureReader = new CraftingSnapshotDatasetTest();
        var original = fixtureReader.loadFixture(dataset);
        var patterns = fixtureReader.patternsByIndex();
        var rows = dataset.getAsJsonArray("patterns");
        var priorities = new int[patterns.size()];
        for (int i = 0, size = priorities.length; i < size; i++)
            priorities[i] = rows.get(i).getAsJsonObject().get("priority").getAsInt();
        var root = fixtureReader.keyFor(dataset.getAsJsonObject("root"));
        long amount = dataset.getAsJsonObject("root").get("count").getAsLong();
        var cpu = ManagementFactory.getThreadMXBean();
        assertTrue(cpu.isCurrentThreadCpuTimeSupported());
        cpu.setThreadCpuTimeEnabled(true);
        int oldInterval = AEConfig.CRAFTING.craftingCalculationPausingInterval;
        int oldLimit = AEConfig.CRAFTING.craftingCalculationLimitSeconds;
        boolean oldLogging = AEConfig.DEBUG.craftingPerformanceLog;
        AEConfig.CRAFTING.craftingCalculationPausingInterval = Integer.MAX_VALUE;
        AEConfig.CRAFTING.craftingCalculationLimitSeconds = 120;
        AEConfig.DEBUG.craftingPerformanceLog = false;
        var report = new JsonObject();
        report.addProperty("sourceSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        report.addProperty("javaVersion", System.getProperty("java.version"));
        report.addProperty("maxHeapBytes", Runtime.getRuntime().maxMemory());
        report.addProperty("scope", "Real CraftingCalculation.run including computePlan, validation and final repair. Worker wall time minus explicit worker pauses; thread CPU reported separately. Fixture loading, provider registration, inventory snapshot constructor, queue wait, external certificate replay and serialization excluded. GC remains in wall time and is recorded; CPU excludes off-CPU time. Each uncached sample has a new service and empty memo; cached samples reuse the same service and memo.");
        var certificates = new JsonObject();
        CraftingPlan reference = null;
        int minWarmups = Integer.parseInt(System.getenv().getOrDefault("AE2_SNAPSHOT_WARMUPS", "12"));
        int sampleCount = Integer.parseInt(System.getenv().getOrDefault("AE2_SNAPSHOT_SAMPLES", "12"));
        assertTrue(minWarmups >= 8 && sampleCount >= 5);
        try (var worker = Executors.newSingleThreadExecutor()) {
            for (boolean cached : new boolean[]{false, true}) {
                String mode = cached ? "cached" : "uncached";
                var shared = freshFixture(original, patterns, priorities);
                int quiet = 0, warmups = 0;
                do {
                    var current = cached ? shared : freshFixture(original, patterns, priorities);
                    var run = calculate(current, root, amount, worker, cpu);
                    if (reference == null) {
                        reference = run.plan();
                        if (report.get("sourceSha256").getAsString().equals(
                            "16fa2f507a673f0e7a31578a13d0408c627af49f7dff20d07922591ba5d53852")) {
                            String signature = planSignature(reference, patterns);
                            assertEquals("d6baf4a2466039a1fc3529f008f50fd4117cabea2de53ad784a7d94bf50b32c5", signature,
                                "all recipe counts and material quantities must match the independently verified TDS baseline");
                            report.addProperty("baselinePlanSha256", signature);
                        }
                    }
                    samePlan(reference, run.plan());
                    quiet = run.loadedClasses() == 0 ? quiet + 1 : 0;
                    warmups++;
                    System.out.printf(Locale.ROOT, "TDS warmup mode=%s index=%d activeMs=%.3f cpuMs=%.3f loaded=%d%n",
                        mode, warmups, run.activeNanos() / 1e6, run.cpuNanos() / 1e6, run.loadedClasses());
                } while ((warmups < minWarmups || quiet < 3) && warmups < 40);
                assertTrue(quiet >= 3, "classes must stop loading before measurement");
                var measured = new ObjectArrayList<Timing>(sampleCount);
                var additionalWarmups = new ObjectArrayList<Timing>();
                Fixture lastFixture = null;
                Run last = null;
                for (int i = 0; measured.size() < sampleCount && i < sampleCount + 20; i++) {
                    lastFixture = cached ? shared : freshFixture(original, patterns, priorities);
                    var run = calculate(lastFixture, root, amount, worker, cpu);
                    samePlan(reference, run.plan());
                    System.out.printf(Locale.ROOT, "TDS sample mode=%s index=%d activeMs=%.3f cpuMs=%.3f loaded=%d gc=%d%n",
                        mode, i, run.activeNanos() / 1e6, run.cpuNanos() / 1e6, run.loadedClasses(), run.gcCount());
                    if (run.loadedClasses() != 0) {
                        additionalWarmups.add(run.timing());
                        continue;
                    }
                    measured.add(run.timing());
                    last = run;
                }
                assertEquals(sampleCount, measured.size(), "must collect enough class-loading-free samples");
                var summary = statistics(measured, warmups);
                summary.addProperty("additionalWarmupsWithClassLoading", additionalWarmups.size());
                report.add(mode, summary);
                var verified = fixtureReader.verifiedPlan(last.plan(), last.calculation(), lastFixture.network());
                assertTrue(verified.get("replayPassed").getAsBoolean());
                certificates.add(mode, verified);
            }
        } finally {
            AEConfig.CRAFTING.craftingCalculationPausingInterval = oldInterval;
            AEConfig.CRAFTING.craftingCalculationLimitSeconds = oldLimit;
            AEConfig.DEBUG.craftingPerformanceLog = oldLogging;
        }
        report.addProperty("allPlansIdentical", true);
        var output = Path.of(System.getenv().getOrDefault("AE2_SNAPSHOT_WARMED_REPORT",
            "build/reports/crafting-tds-final/warmed.json"));
        Files.createDirectories(output.toAbsolutePath().getParent());
        var gson = new GsonBuilder().setPrettyPrinting().create();
        Files.writeString(output, gson.toJson(report));
        var certificatePath = Path.of(System.getenv().getOrDefault("AE2_SNAPSHOT_WARMED_CERTIFICATE",
            "build/tmp/crafting-tds-final/certificates.json"));
        Files.createDirectories(certificatePath.toAbsolutePath().getParent());
        try (var writer = Files.newBufferedWriter(certificatePath)) {
            gson.toJson(certificates, writer);
        }
        System.out.println("TDS warmed report: " + output.toAbsolutePath());
    }

    private record Timing(long activeNanos, long cpuNanos, long loadedClasses, long gcCount, long gcMillis) {
    }

    private record Run(CraftingPlan plan, CraftingCalculation calculation, long activeNanos, long cpuNanos,
                       long loadedClasses, long gcCount, long gcMillis) {
        Timing timing() {
            return new Timing(activeNanos, cpuNanos, loadedClasses, gcCount, gcMillis);
        }
    }

    private record Fixture(CraftingTestNetwork network, Cache<Object, Object> memo) {
    }
}
