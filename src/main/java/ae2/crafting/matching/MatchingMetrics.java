package ae2.crafting.matching;

import ae2.api.networking.crafting.PlanningPolicy;
import java.lang.management.ManagementFactory;

/** A request alternates between the tick thread and its worker. Scope boundaries exclude idle ticks. */
public final class MatchingMetrics {
    private static final ThreadLocal<MatchingMetrics> ACTIVE = new ThreadLocal<>();
    private static final com.sun.management.ThreadMXBean THREADS =
        ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean bean
            && bean.isThreadAllocatedMemorySupported() && bean.isThreadAllocatedMemoryEnabled() ? bean : null;

    private long exact;
    private long groups;
    private long variants;
    private long checks;
    private long capture;
    private long main;
    private long planning;
    private long allocated;

    public static void exact() {
        var request = ACTIVE.get();
        if (request != null) request.exact++;
    }

    public static void group() {
        var request = ACTIVE.get();
        if (request != null) request.groups++;
    }

    public static void variant() {
        var request = ACTIVE.get();
        if (request != null) request.variants++;
    }

    public static void check() {
        var request = ACTIVE.get();
        if (request != null) request.checks++;
    }

    public enum Stage { SNAPSHOT, TICK, WORKER_CAPTURE, WORKER }

    public Scope enter(Stage stage) { return new Scope(stage); }

    private static long bytes() {
        return THREADS == null ? 0 : THREADS.getCurrentThreadAllocatedBytes();
    }

    public final class Scope implements AutoCloseable {
        private final MatchingMetrics previous = ACTIVE.get();
        private final long start = System.nanoTime();
        private final long before = bytes();
        private final Stage stage;

        private Scope(Stage stage) {
            this.stage = stage;
            ACTIVE.set(MatchingMetrics.this);
        }

        @Override public void close() {
            long elapsed = System.nanoTime() - start;
            long delta = bytes() - before;
            synchronized (MatchingMetrics.this) {
                if (stage == Stage.SNAPSHOT || stage == Stage.WORKER_CAPTURE) capture += elapsed;
                if (stage == Stage.WORKER || stage == Stage.WORKER_CAPTURE) planning += elapsed;
                else main += elapsed;
                allocated += delta;
            }
            if (previous == null) ACTIVE.remove();
            else ACTIVE.set(previous);
        }
    }

    public synchronized PlanningPolicy.MatchingReport report() {
        return new PlanningPolicy.MatchingReport(exact, groups, variants, checks, capture, planning,
            main, THREADS == null ? -1 : allocated);
    }
}
