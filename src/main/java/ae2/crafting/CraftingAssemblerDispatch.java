package ae2.crafting;

import ae2.api.config.Actionable;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.inv.ICraftingInventory;
import ae2.crafting.pattern.AECraftingPattern;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.List;

/**
 * One CPU task's selection state. Only the input slots and search cursor survive a dispatch;
 * the recipe, events and remainders are evaluated live before handing anything to a machine.
 */
public final class CraftingAssemblerDispatch {
    private final IAssemblerPattern pattern;
    private final GenericStack @Nullable [] fixed;
    private @Nullable CraftingGridPlan plan;
    private boolean ownsPlan;
    private Cursor cursor;
    private long revision = -1;
    private int limit;
    private long retryAt;

    public CraftingAssemblerDispatch(IAssemblerPattern pattern, @Nullable ICraftingPlan source) {
        this.pattern = pattern;
        fixed = pattern instanceof AECraftingPattern nativePattern && !nativePattern.canSubstitute()
            && CraftingAssemblerSimulation.singleSlots(pattern) ? CraftingGridPlan.encodedSlots(nativePattern) : null;
        this.plan = source == null ? null : CraftingGridPlan.forPattern(source, pattern);
    }

    public void append(ICraftingPlan incoming, long remaining, long count) {
        var next = CraftingGridPlan.forPattern(incoming, pattern);
        if (plan != null || next != null) {
            if (!ownsPlan) {
                var joined = new CraftingGridPlan();
                joined.append(plan, remaining);
                plan = joined;
                ownsPlan = true;
            }
            plan.append(next, count);
        }
        cursor = null;
        retryAt = 0;
    }

    /** Shared across providers, tasks and all scheduling passes in one CPU tick. */
    public static final class Budget {
        private static final int GRID_LIMIT = 512;
        private static final int BRANCH_LIMIT = 16_384;
        private int grids, branches;
        private long tick;

        public void reset() {
            grids = GRID_LIMIT;
            branches = BRANCH_LIMIT;
            tick++;
        }

        public boolean exhausted() {
            return grids <= 0 || branches <= 0;
        }
    }

    /** Synchronous compatibility query. CPU dispatch uses prepare() and retains its actual choice. */
    public static int maximumCopies(IAssemblerPattern pattern, ICraftingInventory inventory, World world, int maximum) {
        var budget = new Budget();
        budget.grids = CraftingAssemblerSimulation.MAX_GRID_CHOICES;
        budget.branches = Integer.MAX_VALUE;
        var dispatch = new CraftingAssemblerDispatch(pattern, null);
        var prepared = dispatch.prepare(inventory, world, maximum, maximum, 0, budget);
        return prepared == null ? 0 : prepared.copies();
    }

    public static final class Prepared {
        private final List<List<GenericStack>> inputs;
        private final KeyCounter returned;
        private final int copies;

        Prepared(List<List<GenericStack>> inputs, KeyCounter returned, int copies) {
            this.inputs = inputs;
            this.returned = returned;
            this.copies = copies;
        }

        public int copies() {
            return copies;
        }

        public double power() {
            double power = 0;
            for (int i = 0, size = inputs.size(); i < size; i++) {
                var bag = inputs.get(i);
                for (int j = 0, count = bag.size(); j < count; j++) {
                    var stack = bag.get(j);
                    power += (double) stack.amount() / stack.what().getAmountPerOperation();
                }
            }
            return power;
        }

        public KeyCounter @Nullable [] extract(IAssemblerPattern pattern, ICraftingInventory inventory, int count,
                                               KeyCounter outputs, KeyCounter returns) {
            return CraftingAssemblerSimulation.extractSelected(pattern, inventory, outputs, returns, count, inputs, returned);
        }
    }

    public @Nullable Prepared prepare(ICraftingInventory inventory, World world, int maximum, long remaining,
                                      long inventoryRevision, Budget budget) {
        if (maximum <= 0 || budget.exhausted()) return null;
        // A provider can report a different limit on every tick. Finish a pending search
        // against its original window, then clamp the result to the current offer.
        int window = cursor != null && !cursor.finished ? limit : maximum;
        if (revision == inventoryRevision && window == limit && budget.tick < retryAt) return null;
        // A fixed grid has no search at all. In particular it must not compete with wide
        // substitutions for the CPU's backtracking budget.
        if (fixed != null) {
            int copies = copiesOf(fixed, inventory, maximum);
            if (copies == 0) return null;
            var simulation = new CraftingAssemblerSimulation(pattern, world);
            var live = simulation.evaluateSelected(fixed, false);
            return live.returned() == null ? null : simulation.prepared(fixed, live, copies);
        }
        var simulation = new CraftingAssemblerSimulation(pattern, world);
        if (plan != null && remaining <= plan.size()) {
            var planned = plan.at(plan.size() - remaining, maximum);
            int copies = planned == null ? 0 : copiesOf(planned.slots(), inventory, planned.limit());
            if (copies > 0) {
                var evaluation = simulation.evaluateSelected(planned.slots(), false);
                if (evaluation.returned() != null) {
                    return simulation.prepared(planned.slots(), evaluation, copies);
                }
            }
        }
        boolean nativeGrid = pattern.getClass() == AECraftingPattern.class;
        if (!nativeGrid || inventoryRevision != revision || window != limit || cursor == null) {
            var selection = simulation.candidates(inventory, false, null, false, window);
            revision = inventoryRevision;
            limit = window;
            if (selection == null) {
                cursor = null;
                retryAt = nativeGrid && simulation.missingStock() ? Long.MAX_VALUE : budget.tick + 1;
                return null;
            }
            // Ignore unrelated inventory writes, including a refused push followed by rollback.
            // The snapshot includes newly visible variants and amounts AFTER seed reservations.
            if (cursor == null || cursor.maximum != window || !cursor.selection.equals(selection)) {
                var inputs = pattern.getInputs();
                int units = 0;
                for (var input : inputs) {
                    // A non-grid adapter may use a multiplier as a bulk quantity rather than physical slots.
                    if (input.getMultiplier() > AECraftingPattern.CRAFTING_GRID_SLOTS - units)
                        return prepareAdapter(simulation, inventory, maximum);
                    units += (int) input.getMultiplier();
                }
                cursor = new Cursor(inputs, selection, window, units);
                retryAt = 0;
            }
        }
        if (budget.tick < retryAt) return null;
        if (cursor.finished) {
            if (cursor.best != null) {
                var live = simulation.evaluateSelected(cursor.best, false);
                if (live.returned() != null && live.reusable() == cursor.reusable) {
                    return simulation.prepared(cursor.best, live, cursor.copies);
                }
            }
            cursor.restart();
        }
        var prepared = cursor.advance(simulation, budget, maximum);
        if (cursor.finished && prepared == null && cursor.best == null) {
            // Inventory cannot prove that a third-party recipe will stay invalid forever.
            // Recheck expensive complete misses periodically, small dynamic grids every tick.
            retryAt = cursor.checked == 0 && nativeGrid ? Long.MAX_VALUE : budget.tick + (cursor.checked >= 64 ? 20 : 1);
        }
        return prepared;
    }

    private static int copiesOf(GenericStack[] slots, ICraftingInventory inventory, int limit) {
        for (int i = 0; i < slots.length; i++) {
            var key = slots[i].what();
            long amount = slots[i].amount();
            for (int j = 0; j < i; j++) {
                if (key.equals(slots[j].what())) amount = Math.addExact(amount, slots[j].amount());
            }
            long held = inventory.extract(key, Long.MAX_VALUE, Actionable.SIMULATE);
            limit = (int) Math.min(limit, held / amount);
            if (limit == 0) return 0;
        }
        return limit;
    }

    private static @Nullable Prepared prepareAdapter(CraftingAssemblerSimulation simulation, ICraftingInventory inventory,
                                                      int maximum) {
        var choice = simulation.selectBatch(inventory, maximum);
        if (choice != null) return new Prepared(choice.inputs(), choice.returned(), maximum);
        int low = 0, high = maximum;
        while (low + 1 < high) {
            int mid = low + (high - low) / 2;
            var candidate = simulation.selectBatch(inventory, mid);
            if (candidate == null) high = mid;
            else {
                low = mid;
                choice = candidate;
            }
        }
        return choice == null ? null : new Prepared(choice.inputs(), choice.returned(), low);
    }

    /** Iterative joint allocation. The stack is at most nine slots, independent of inventory size. */
    private static final class Cursor {
        final CraftingAssemblerSimulation.Selection selection;
        final int maximum;
        final GenericStack[][] options;
        final GenericStack[] slots;
        final int[] order, next, bound, preferred, groups;
        final AEKey2LongMap used;
        int depth, checked, copies;
        boolean finished, declaredOnly, narrowed;
        long reusable;
        GenericStack[] best;

        Cursor(IPatternDetails.IInput[] inputs, CraftingAssemblerSimulation.Selection selection, int maximum, int size) {
            this.selection = selection;
            this.maximum = maximum;
            options = new GenericStack[size][];
            slots = new GenericStack[size];
            next = new int[size];
            bound = new int[size + 1];
            order = new int[size];
            groups = new int[size];
            preferred = new int[size];
            used = new AEKey2LongMap.OpenHashMap(size);
            int i = 0;
            for (int group = 0; group < inputs.length; group++) {
                var choices = selection.choices().get(group);
                var variants = choices.toArray(GenericStack[]::new);
                int count = 0;
                if (selection.wide()) {
                    for (var declared : inputs[group].possibleInputs()) {
                        for (int j = count; j < variants.length; j++) {
                            if (declared.equals(variants[j])) {
                                System.arraycopy(variants, count, variants, count + 1, j - count);
                                variants[count++] = declared;
                                break;
                            }
                        }
                    }
                }
                for (long unit = 0, units = inputs[group].getMultiplier(); unit < units; unit++, i++) {
                    groups[i] = group;
                    options[i] = variants;
                    preferred[i] = count == 0 ? variants.length : count;
                    narrowed |= preferred[i] < variants.length;
                    int j = i;
                    while (j > 0 && options[order[j - 1]].length > variants.length) {
                        order[j] = order[j - 1];
                        j--;
                    }
                    order[j] = i;
                }
            }
            restart();
        }

        void restart() {
            Arrays.fill(next, 0);
            used.clear();
            bound[0] = maximum;
            declaredOnly = narrowed;
            finished = false;
            best = null;
            depth = checked = copies = 0;
            reusable = 0;
        }

        private void pop() {
            if (depth == 0) {
                if (declaredOnly) {
                    declaredOnly = false;
                    next[0] = 0;
                } else finished = true;
                return;
            }
            var stack = slots[order[--depth]];
            used.addTo(stack.what(), -stack.amount());
        }

        private boolean alreadyVisited() {
            if (!narrowed || declaredOnly) return false;
            for (int i = 0; i < depth; i++) if (next[i] > preferred[order[i]]) return false;
            return true;
        }

        @Nullable Prepared advance(CraftingAssemblerSimulation simulation, Budget budget, int offer) {
            CraftingAssemblerSimulation.Evaluation winner = null;
            while (!finished && !budget.exhausted()) {
                budget.branches--;
                if (depth == order.length) {
                    if (!alreadyVisited()) {
                        budget.grids--;
                        checked++;
                        var evaluation = simulation.evaluateSelected(slots, false);
                        if (evaluation.returned() != null && (bound[depth] > copies || best == null
                            || bound[depth] == copies && evaluation.reusable() > reusable)) {
                            best = slots.clone();
                            winner = evaluation;
                            copies = bound[depth];
                            reusable = evaluation.reusable();
                        }
                    }
                    pop();
                    if (best != null && checked >= CraftingAssemblerSimulation.MAX_GRID_CHOICES) finished = true;
                    continue;
                }
                int slot = order[depth];
                var variants = options[slot];
                if (next[depth] >= (declaredOnly ? preferred[slot] : variants.length)) {
                    pop();
                    continue;
                }
                var stack = variants[next[depth]++];
                var key = stack.what();
                long available = selection.available().getLong(key);
                long taken = used.getLong(key);
                if (available - taken < stack.amount()) continue;
                int possible = (int) Math.min(bound[depth], available / (taken + stack.amount()));
                if (possible < copies) continue;
                slots[slot] = stack;
                used.addTo(key, stack.amount());
                bound[++depth] = possible;
                // Permutations within one condensed bag are identical. Distinct slots are not.
                if (depth < next.length) next[depth] = groups[order[depth]] == groups[slot] ? next[depth - 1] - 1 : 0;
            }
            if (!finished || best == null) return null;
            // A winning grid found in an earlier tick is a hint, not a cached callback result.
            if (winner == null) {
                if (budget.exhausted()) return null;
                budget.grids--;
                winner = simulation.evaluateSelected(best, false);
                if (winner.returned() == null || winner.reusable() != reusable) {
                    restart();
                    return null;
                }
            }
            return simulation.prepared(best, winner, Math.min(offer, copies));
        }
    }
}
