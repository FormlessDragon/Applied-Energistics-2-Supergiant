package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.stacks.GenericStack;
import ae2.crafting.pattern.AECraftingPattern;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Input choices from a successful replay. No recipe callback, inventory, world or mutable
 * calculation state is shared with the CPU. A repeated replay window refers to its earlier
 * suffix, so a cycling tool need not allocate an entry for every craft.
 */
final class CraftingGridPlan {
    private final ObjectArrayList<Run> runs = new ObjectArrayList<>(2);

    static @Nullable CraftingGridPlan forPattern(ICraftingPlan plan, IPatternDetails pattern) {
        if (plan instanceof CraftingPlan concrete) return concrete.gridPlan(pattern);
        if (plan instanceof BatchCraftingPlan batch) return batch.gridPlans.get(pattern);
        return null;
    }

    static CraftingGridPlan encoded(AECraftingPattern pattern, long count) {
        var result = new CraftingGridPlan();
        result.runs.add(new Run(count, encodedSlots(pattern), 0));
        return result;
    }

    static GenericStack[] encodedSlots(AECraftingPattern pattern) {
        var inputs = pattern.getInputs();
        var slots = new GenericStack[inputs.length];
        for (int i = 0; i < slots.length; i++) slots[i] = inputs[i].possibleInputs()[0];
        return slots;
    }

    void add(CraftingAssemblerSimulation.Result choice, long count) {
        var last = runs.isEmpty() ? null : runs.getLast();
        var inputs = choice.inputs();
        if (last != null && last.matches(inputs)) {
            last.end += count;
            return;
        }
        var slots = new GenericStack[inputs.size()];
        for (int i = 0; i < slots.length; i++) slots[i] = inputs.get(i).getFirst();
        runs.add(new Run(size() + count, slots, 0));
    }

    void repeat(long length, long copies) {
        if (length == 0) return;
        var last = runs.getLast();
        long start = runs.size() == 1 ? 0 : runs.get(runs.size() - 2).end;
        if (last.period == 0 && last.end - start >= length) {
            last.end += length * copies;
        } else {
            runs.add(new Run(last.end + length * copies, null, length));
        }
    }

    /** Append an independent plan without modifying its published trace. Missing hints are gaps. */
    void append(@Nullable CraftingGridPlan other, long count) {
        long start = size();
        if (other == null) {
            if (count > 0) runs.add(new Run(start + count, null, 0));
            return;
        }
        Object[] entries = other.runs.elements();
        for (int i = 0, size = other.runs.size(); i < size; i++) {
            var run = (Run) entries[i];
            runs.add(new Run(start + run.end, run.slots, run.period));
        }
    }

    long size() {
        return runs.isEmpty() ? 0 : runs.getLast().end;
    }

    /** A run boundary also limits how many copies may be pushed as one homogeneous batch. */
    @Nullable Choice at(long offset, int limit) {
        int high = runs.size() - 1;
        while (true) {
            int low = 0;
            while (low < high) {
                int mid = (low + high) >>> 1;
                if (offset < runs.get(mid).end) high = mid;
                else low = mid + 1;
            }
            var run = runs.get(low);
            limit = (int) Math.min(limit, run.end - offset);
            if (run.period == 0) return run.slots == null ? null : new Choice(run.slots, limit);
            high = low - 1;
            long start = runs.get(high).end;
            offset = start - run.period + (offset - start) % run.period;
        }
    }

    record Choice(GenericStack[] slots, int limit) {}

    private static final class Run {
        long end;
        final GenericStack[] slots;
        final long period;

        Run(long end, GenericStack[] slots, long period) {
            this.end = end;
            this.slots = slots;
            this.period = period;
        }

        boolean matches(List<List<GenericStack>> inputs) {
            if (slots == null) return false;
            for (int i = 0; i < slots.length; i++) {
                if (!slots[i].equals(inputs.get(i).getFirst())) return false;
            }
            return true;
        }
    }
}
