package ae2.crafting.planning;

import java.util.function.BooleanSupplier;

/** One tick owns a single allowance across provider indexing, cache lookup and snapshot traversal. */
public final class PlanningSlice {
    private final long deadline;
    private final BooleanSupplier cancelled;
    private int remaining;
    private boolean started;

    public PlanningSlice(int operations, long deadline, BooleanSupplier cancelled) {
        remaining = operations;
        this.deadline = deadline;
        this.cancelled = cancelled;
    }

    public boolean take() {
        // Even a one-microsecond share must make progress. Only the first atomic operation has this guarantee.
        if (remaining <= 0 || cancelled.getAsBoolean() || started && System.nanoTime() >= deadline) return false;
        started = true;
        remaining--;
        return true;
    }

    public int remainingMicros() {
        return (int) Math.max(0, (deadline - System.nanoTime()) / 1000L);
    }

    public boolean exhaustedOperations() { return remaining == 0; }
}
