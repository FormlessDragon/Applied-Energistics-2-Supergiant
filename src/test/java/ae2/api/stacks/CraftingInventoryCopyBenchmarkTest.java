package ae2.api.stacks;

import ae2.util.CollectionLoops;

import ae2.crafting.inv.NetworkCraftingSimulationState;
import com.sun.management.ThreadMXBean;
import net.minecraft.init.Bootstrap;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Run explicitly with craftingInventoryCopyBenchmark; timing bounds do not belong in the normal CI suite. */
@Tag("crafting-benchmark")
class CraftingInventoryCopyBenchmarkTest {
    private static final int WARMUPS = 6;
    private static final int SAMPLES = 9;
    private static final long TARGET_BATCH_NANOS = 15_000_000;
    private static volatile Object sink;

    @Test
    void measureFullSnapshotsAndIndependentCounterCopies() throws Exception {
        Bootstrap.register();
        var bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        assertTrue(bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);
        var csv = new StringBuilder("run,fixture,operation,entries,iterations,median_ns,min_ns,max_ns,bytes_per_op\n");
        var run = System.getProperty("ae2.inventoryCopyBenchmark.run", "manual");
        assertTrue(run.matches("[a-zA-Z0-9_-]+"));
        System.out.printf("INVENTORY_COPY java=%s implementation=%s%n", System.getProperty("java.version"),
            KeyCounter.class.getProtectionDomain().getCodeSource().getLocation());
        for (var fixture : InventoryCopyFixtures.benchmarkFixtures()) {
            var source = fixture.source();
            int positiveEntries = (int) CollectionLoops.count(InventoryCopyFixtures.amounts(source).values(), amount -> amount > 0);
            assertEquals(positiveEntries, new NetworkCraftingSimulationState(source).getSnapshotEntryCount());
            measure(csv, run, fixture, "full-snapshot", () -> new NetworkCraftingSimulationState(source), bean);
            var copy = KeyCounter.checked();
            copy.addAll(source);
            assertEquals(InventoryCopyFixtures.amounts(source), InventoryCopyFixtures.amounts(copy));
            measure(csv, run, fixture, "counter-copy", () -> {
                var result = KeyCounter.checked();
                result.addAll(source);
                return result;
            }, bean);
        }
        var directory = Path.of(System.getProperty("ae2.inventoryCopyBenchmark.directory",
            "build/reports/crafting-inventory-copy"));
        Files.createDirectories(directory);
        var report = directory.resolve(run + ".csv");
        Files.writeString(report, csv);
        System.out.println("INVENTORY_COPY report=" + report.toAbsolutePath());
    }

    private static void measure(StringBuilder csv, String run, InventoryCopyFixtures.Fixture fixture,
                                String operation, Supplier<?> copy, ThreadMXBean bean) {
        int iterations = 1;
        for (int warmup = 0; warmup < WARMUPS; warmup++) {
            long elapsed = batch(copy, iterations, bean).nanos();
            iterations = (int) Math.clamp((long) (iterations * (double) TARGET_BATCH_NANOS / Math.max(1, elapsed)),
                1, 100_000);
        }
        var nanos = new double[SAMPLES];
        var bytes = new double[SAMPLES];
        for (int sample = 0; sample < SAMPLES; sample++) {
            var result = batch(copy, iterations, bean);
            nanos[sample] = result.nanos() / (double) iterations;
            bytes[sample] = result.bytes() / (double) iterations;
        }
        Arrays.sort(nanos);
        Arrays.sort(bytes);
        double median = nanos[SAMPLES / 2];
        double allocation = bytes[SAMPLES / 2];
        csv.append(String.format(Locale.ROOT, "%s,%s,%s,%d,%d,%.1f,%.1f,%.1f,%.1f%n",
            run, fixture.name(), operation, fixture.source().size(), iterations, median,
            nanos[0], nanos[SAMPLES - 1], allocation));
        System.out.printf(Locale.ROOT, "INVENTORY_COPY %s %-20s %-14s %10.1f ns/op %10.1f B/op%n",
            run, fixture.name(), operation, median, allocation);
    }

    private static Sample batch(Supplier<?> copy, int iterations, ThreadMXBean bean) {
        long allocated = bean.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        for (int iteration = 0; iteration < iterations; iteration++) sink = copy.get();
        long elapsed = System.nanoTime() - start;
        return new Sample(elapsed, bean.getCurrentThreadAllocatedBytes() - allocated);
    }

    private record Sample(long nanos, long bytes) {
    }
}
