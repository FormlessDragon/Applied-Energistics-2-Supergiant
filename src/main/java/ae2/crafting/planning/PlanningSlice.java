package ae2.crafting.planning;

import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

/** One tick owns a single allowance across provider indexing, cache lookup and snapshot traversal. */
public final class PlanningSlice {
    private final long deadline;
    private final BooleanSupplier cancelled;
    private int remaining;
    private long lastBoundary;
    private final long coldReserve;
    private int previous;
    private final Forecast forecast;

    /** Per-request operation costs survive tick boundaries without charging time spent asleep. */
    public static final class Forecast {
        private static final int FLUSH = SnapshotTrace.Step.values().length + 1;
        private static final int PATTERN = SnapshotTrace.Step.INDEX_PATTERN.ordinal() + 1;
        private final long[] costs = new long[FLUSH + 1];
        private long typicalPattern;
        private long observe(int previous, long duration, int next) {
            if (previous == PATTERN)
                typicalPattern = typicalPattern == 0 ? duration : typicalPattern + (duration - typicalPattern) / 8;
            costs[previous] = Math.max(duration, costs[previous] - (costs[previous] >>> 2));
            return costs[next];
        }
    }

    private CompletableFuture<Void> indexWrites;

    public void awaitIndex(CompletableFuture<Void> writes) {
        indexWrites = writes;
    }

    public CompletableFuture<Void> indexWrites() { return indexWrites; }

    private boolean yielded;
    private SnapshotTrace trace;
    private String requestId;
    private int tick;

    public void trace(RequestTrace request) { trace = SnapshotTrace.start(request); }

    public void preparing(SnapshotTrace.Preparation phase) {
        if (trace != null) trace.stage(phase);
    }

    public void finishCapture(boolean submitted) {
        if (trace == null) return;
        trace.finish(deadline, submitted);
        trace = null;
    }

    public void label(SnapshotTrace.Step step) {
        if (trace != null) trace.label(step);
    }

    private SnapshotTrace.IndexWrites writes;

    public PlanningSlice indexWorker() {
        var worker = new PlanningSlice(Integer.MAX_VALUE, Long.MAX_VALUE, () -> false);
        if (trace != null) {
            worker.requestId = trace.requestId;
            worker.tick = trace.tick;
        }
        return worker;
    }

    public void beginIndex() {
        if (!jdk.jfr.FlightRecorder.isInitialized()) return;
        var event = new SnapshotTrace.IndexWrites();
        if (!event.isEnabled()) return;
        event.requestId = trace != null ? trace.requestId : requestId;
        event.tick = trace != null ? trace.tick : tick;
        event.begin();
        writes = event;
    }

    public void indexPhase(SnapshotTrace.WritePhase phase) {
        if (writes != null) writes.transition(phase);
    }

    public void finishIndex() {
        if (writes == null) return;
        writes.commit();
        writes = null;
    }

    public PlanningSlice(int operations, long deadline, BooleanSupplier cancelled) {
        this(operations, deadline, cancelled, null);
    }

    public PlanningSlice(int operations, long deadline, BooleanSupplier cancelled, Forecast forecast) {
        this.forecast = forecast;
        coldReserve = forecast == null || deadline == Long.MAX_VALUE ? 0
            : Math.max(0, deadline - System.nanoTime()) / 4;
        remaining = operations;
        this.deadline = deadline;
        this.cancelled = cancelled;
    }

    public boolean take() { return take(null); }

    public boolean take(SnapshotTrace.Step step) {
        return take(step == null ? 0 : step.ordinal() + 1, Integer.MAX_VALUE);
    }

    /** Batch handoff is a separate operation. Recheck the deadline even on a predicted cheap tail. */
    public boolean takePattern(int left, boolean flush) {
        return take(flush ? Forecast.FLUSH : Forecast.PATTERN, left);
    }

    private boolean take(int next, int left) {
        if (yielded || remaining <= 0 || cancelled.getAsBoolean()) return false;
        long now = System.nanoTime();
        if (trace != null) trace.boundary(now);
        long predicted = forecast == null || lastBoundary == 0 ? 0 : forecast.observe(previous, now - lastBoundary, next);
        // A new operation type has no measured cost. Start it with headroom or defer to a fresh grant.
        if (predicted == 0 && lastBoundary != 0) predicted = coldReserve;
        if (forecast != null && next == Forecast.PATTERN && left != Integer.MAX_VALUE
                && forecast.typicalPattern > 0 && forecast.costs[Forecast.FLUSH] > 0) {
            long available = deadline - now - forecast.costs[Forecast.FLUSH];
            if (available / left > forecast.typicalPattern)
                predicted = Math.min(predicted, available);
        }
        yielded = now >= deadline || deadline != Long.MAX_VALUE && deadline - now <= predicted;
        if (yielded) return false;
        lastBoundary = now;
        previous = next;
        remaining--;
        return true;
    }

    /** Protect first-use callbacks and object construction that cannot be interrupted midway. */
    public boolean canStartColdOperation() {
        if (spent() || cancelled.getAsBoolean()) return false;
        if (lastBoundary != 0 && deadline != Long.MAX_VALUE && deadline - System.nanoTime() <= coldReserve)
            yielded = true;
        return !yielded;
    }

    public long deadline() { return deadline; }

    public boolean spent() { return yielded || exhaustedOperations() || System.nanoTime() >= deadline; }

    public boolean exhaustedOperations() { return remaining == 0; }
}
