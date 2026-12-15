package ae2.crafting.planning;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import jdk.jfr.Recording;

/** Optional bounded flight recording. Dump the pre-stall window off the world thread. */
public final class StallRecorder {
    private static final String DIRECTORY = "ae2.crafting.stallDirectory";
    private static final long THRESHOLD = TimeUnit.MILLISECONDS.toNanos(
        Long.getLong("ae2.crafting.stallMillis", 200));
    private static volatile Recording active;
    private static Path directory;
    private static long last;
    private static CompletableFuture<Void> dump = CompletableFuture.completedFuture(null);

    private StallRecorder() {}

    public static synchronized void start() {
        String path = System.getProperty(DIRECTORY);
        if (path == null || active != null) return;
        try (var setup = new Setup()) {
            directory = Files.createDirectories(Path.of(path));
            var recording = setup.recording;
            recording.setMaxAge(Duration.ofSeconds(30));
            recording.setMaxSize(32L << 20);
            for (var event : new String[]{"ae2.CraftingRequest", "ae2.CraftingTick", "ae2.CraftingWorker", "ae2.SnapshotSlice",
                    "ae2.Scheduling", "ae2.GraphStage", "jdk.SafepointBegin", "jdk.JavaMonitorWait",
                    "jdk.ThreadSleep", "jdk.GCPhasePause", "jdk.Compilation", "jdk.JavaMonitorEnter", "jdk.ThreadPark",
                    "jdk.ExecutionSample", "jdk.ThreadCPULoad"}) recording.enable(event);
            recording.start();
            last = 0;
            active = recording;
        } catch (Exception failure) {
            ae2.core.AELog.error(failure, "Cannot start crafting stall recorder");
        }
    }

    private static final class Setup implements AutoCloseable {
        final Recording recording = new Recording();
        public void close() { if (active != recording) recording.close(); }
    }

    public static synchronized void stop() {
        var recording = active;
        active = null;
        if (recording != null) dump.whenComplete((ignored, failure) -> recording.close());
    }

    static synchronized void observe(UUID id, long elapsed) {
        if (active == null || elapsed < THRESHOLD || !dump.isDone()) return;
        long now = System.nanoTime();
        if (last != 0 && now - last < active.getMaxAge().toNanos()) return;
        last = now;
        var recording = active;
        var file = directory.resolve("crafting-" + id + ".jfr");
        dump = CompletableFuture.runAsync(() -> {
            try {
                recording.dump(file);
                ae2.core.AppEngBase.LOGGER.info("Crafting stall {} ms recorded in {}",
                    TimeUnit.NANOSECONDS.toMillis(elapsed), file);
            } catch (Exception failure) {
                ae2.core.AELog.error(failure, "Cannot dump crafting stall recording");
            }
        });
    }
}
