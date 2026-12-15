package ae2.api.networking.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;

import java.util.List;
import java.util.UUID;

/** A policy belongs to one calculation. Callbacks on workers must use captured data only. */
public interface PlanningPolicy {
    record Limits(boolean substitutions, boolean cycles, int sliceOperations) {
        public static final Limits DEFAULT = new Limits(true, true, Integer.MAX_VALUE);
        public Limits {
            if (sliceOperations <= 0) throw new IllegalArgumentException("Non-positive slice");
        }

        public boolean permits(IPatternDetails pattern) {
            return substitutions || !(pattern instanceof ae2.api.crafting.IAssemblerPattern assembler)
                || !(assembler.canSubstitute() || assembler.canSubstituteFluids());
        }
    }

    PlanningPolicy DEFAULT = new PlanningPolicy() {
        // Capture checks the tick deadline per operation. VM checkpoints use a separate interval.
        @Override public int captureOperations() { return Integer.MAX_VALUE; }
    };

    @FunctionalInterface
    interface Selector {
        Selector IDENTITY = (target, remaining, parent, slot, candidates) -> candidates;

        List<IPatternDetails> select(AEKey target, long remaining, IPatternDetails parent, int slot,
                                     List<IPatternDetails> candidates);
    }

    default Selector selector() { return Selector.IDENTITY; }

    default int captureOperations() { return sliceOperations(); }
    default int sliceOperations() { return 4096; }
    default long operationBudget() { return 50_000_000; }
    /** Times are elapsed nanoseconds per active scope. Unsupported allocation counters report -1. */
    record MatchingReport(long exactReads, long fuzzyLoads, long variants, long validityChecks,
                          long snapshotNanos, long planningNanos, long mainThreadNanos, long allocatedBytes) {}

    default void matching(UUID id, MatchingReport report) {}
    default void started(UUID id) {}
    default void finished(UUID id, String status, long operations, int depth, long attempts, long rollbacks) {}
}
