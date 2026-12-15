package ae2.crafting.planning;

import java.util.function.BooleanSupplier;

/** One tick owns a single allowance across provider indexing, cache lookup and snapshot traversal. */
public final class PlanningSlice {
    private final long deadline;
    private final BooleanSupplier cancelled;
    private int remaining;
    private boolean started;
    private SnapshotTrace trace;

    public void trace(RequestTrace request) { trace = SnapshotTrace.start(request); }

    public void finishCapture(boolean submitted) {
        if (trace == null) return;
        trace.finish(deadline, submitted);
        trace = null;
    }

    public void label(SnapshotTrace.Step step) {
        if (trace != null) trace.label(step);
    }

    private SnapshotTrace.IndexWrites writes;

    public void beginIndex() {
        var event = new SnapshotTrace.IndexWrites();
        if (!event.isEnabled()) return;
        if (trace != null) {
            event.requestId = trace.requestId;
            event.tick = trace.tick;
        }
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
        remaining = operations;
        this.deadline = deadline;
        this.cancelled = cancelled;
    }

    public boolean take() {
        // Even a one-microsecond share must make progress. Only the first atomic operation has this guarantee.
        if (remaining <= 0 || cancelled.getAsBoolean()) return false;
        long now = System.nanoTime();
        if (trace != null) trace.boundary(now);
        if (started && now >= deadline) return false;
        started = true;
        remaining--;
        return true;
    }

    public long deadline() { return deadline; }

    public boolean exhaustedOperations() { return remaining == 0; }
}
