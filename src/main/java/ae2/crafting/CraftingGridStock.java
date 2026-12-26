package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.List;

/**
 * Allocate stock once, then offer independent repairs of that grid. A rejected repair never
 * becomes the starting point of another repair, so slot alternatives do not form a product.
 */
final class CraftingGridStock {
    record Proposal(GenericStack[] slots, int copies, long missing, long uncraftable) { }

    private final List<List<GenericStack>> choices;
    private final AEKey2LongMap stock;
    private final GenericStack[] encoded, replacement, assigned;
    private final int[] order;
    private final boolean allowMissing;
    private final int maximum;
    private final int widest;
    private int visited;

    private Proposal first;
    private ObjectOpenHashSet<List<GenericStack>> seen;
    private enum Stage { ALLOCATE, SINGLE_GAP, REFILL, SETS, POSITION, SWAP, ENCODED, DONE }
    private Stage stage = Stage.ALLOCATE;
    private int slot, variant;
    private int singleGap = -1;
    private int[] group;
    private List<ObjectSet<GenericStack>> membership;
    private Proposal deferred;

    CraftingGridStock(IPatternDetails.IInput[] inputs, CraftingAssemblerSimulation.Selection selection,
                      int size, int maximum) {
        this.maximum = maximum;
        stock = selection.available();
        allowMissing = selection.allowMissing();
        choices = new ObjectArrayList<>(size);
        encoded = new GenericStack[size];
        replacement = new GenericStack[size];
        assigned = new GenericStack[size];
        order = new int[size];
        int width = 0;
        for (int i = 0; i < inputs.length; i++) {
            var options = selection.choices().get(i);
            width = Math.max(width, options.size());
            for (long unit = 0; unit < inputs[i].getMultiplier(); unit++) {
                int index = choices.size();
                choices.add(options);
                encoded[index] = inputs[i].possibleInputs()[0];
                if (selection.craftableInputs() != null) replacement[index] = selection.craftableInputs().get(i);
                int j = index;
                while (j > 0 && choices.get(order[j - 1]).size() > options.size()) {
                    order[j] = order[j - 1];
                    j--;
                }
                order[j] = index;
            }
        }
        widest = width;
    }

    // Reserve encoded stock before spreading substitutes. A scarce slot can displace a flexible
    // one along an augmenting path, but a free alternative always wins over shuffling other slots.
    private int fill(int copies) {
        Arrays.fill(assigned, null);
        for (int i : order) {
            if (encoded[i].equals(choices.get(i).getFirst()) && fits(encoded[i], copies, -1)) assigned[i] = encoded[i];
        }
        int missing = 0;
        for (int i : order) {
            if (assigned[i] != null) continue;
            visited = 0;
            if (!assign(i, copies)) missing++;
        }
        return missing;
    }

    private boolean fits(GenericStack option, int copies, int exclude) {
        return fits(assigned, option, copies, exclude);
    }

    private boolean fits(GenericStack[] grid, GenericStack option, int copies, int exclude) {
        long remaining = stock.getLong(option.what()) / copies;
        for (int i = 0; i < grid.length; i++) {
            if (i != exclude && grid[i] != null && grid[i].what().equals(option.what())) {
                remaining -= grid[i].amount();
            }
        }
        return remaining >= option.amount();
    }

    private boolean assign(int slot, int copies) {
        if ((visited & 1 << slot) != 0) return false;
        visited |= 1 << slot;
        for (var option : choices.get(slot)) {
            if (fits(option, copies, -1)) {
                assigned[slot] = option;
                return true;
            }
        }
        for (var option : choices.get(slot)) {
            for (int other : order) {
                if (assigned[other] == null || !assigned[other].what().equals(option.what())
                    || !fits(option, copies, other) || !assign(other, copies)) continue;
                assigned[slot] = option;
                return true;
            }
        }
        return false;
    }

    private @Nullable Proposal allocate() {
        // A merged push needs the same grid for each copy. Find its capacity without recipe calls.
        int low = 0, high = maximum;
        if (fill(high) == 0) low = high;
        else if (high > 1) {
            high--;
            while (low < high) {
                int mid = low + (high - low + 1) / 2;
                if (fill(mid) == 0) low = mid;
                else high = mid - 1;
            }
            if (low > 0) fill(low);
        }
        if (low == 0 && !allowMissing) return null;
        for (int i : order) {
            if (assigned[i] == null) assigned[i] = replacement[i] != null ? replacement[i] : encoded[i];
        }
        return score(assigned);
    }

    // Debit each key once across all physical slots. Only declared or craftable inputs may be
    // missing. Reserve stock for all other slots before charging a shortage to a declared input.
    private @Nullable Proposal score(GenericStack[] grid) {
        int copies = maximum;
        long missing = 0, uncraftable = 0;
        for (int i = 0; i < grid.length; i++) {
            var key = grid[i].what();
            long held = stock.getLong(key);
            long total = 0, canMake = 0, fallback = 0;
            boolean counted = false;
            for (int j = 0; j < grid.length; j++) {
                var entry = grid[j];
                if (!entry.what().equals(key)) continue;
                if (j < i) {
                    counted = true;
                    break;
                }
                total = Math.addExact(total, entry.amount());
                if (entry.equals(replacement[j]) || replacement[j] == null && entry.equals(encoded[j])) {
                    canMake = Math.addExact(canMake, entry.amount());
                } else if (entry.equals(encoded[j])) fallback = Math.addExact(fallback, entry.amount());
            }
            if (counted) continue;
            copies = (int) Math.min(copies, held / total);
            if (held >= total) continue;
            long deficit = total - held;
            if (!allowMissing || deficit > canMake + fallback) return null;
            missing = LongMath.saturatedAdd(missing, deficit);
            uncraftable = LongMath.saturatedAdd(uncraftable, Math.max(0, deficit - canMake));
        }
        return new Proposal(grid, copies, missing, uncraftable);
    }

    GenericStack @Nullable [] spare(GenericStack[] grid, int slot, Proposal current) {
        for (var option : choices.get(slot)) {
            if (option.equals(grid[slot]) || option.what().getPrimaryKey() != grid[slot].what().getPrimaryKey()
                || stock.getLong(option.what()) < option.amount()) continue;
            var changed = grid.clone();
            changed[slot] = option;
            var candidate = score(changed);
            if (candidate != null && candidate.missing() <= current.missing()
                && candidate.uncraftable() <= current.uncraftable() && candidate.copies() >= current.copies()) return changed;
        }
        return null;
    }

    @Nullable Proposal next() {
        if (stage == Stage.ALLOCATE) {
            first = allocate();
            stage = first == null || widest == 1 ? Stage.DONE : Stage.SINGLE_GAP;
            return first;
        }
        if (stage == Stage.DONE) return null;
        if (seen == null) prepareRepairs();
        while (stage != Stage.DONE) {
            if (stage == Stage.ENCODED && deferred != null) {
                var next = deferred;
                deferred = null;
                return next;
            }
            var grid = repair();
            if (grid == null) continue;
            var proposal = score(grid);
            if (proposal == null || !seen.add(Arrays.asList(grid))) continue;
            // Don't try a short encoded grid before a stocked coherent set. Preserve the
            // least expensive shortage for preview if all actual stock proposals fail.
            if (proposal.missing() == 0 || stage == Stage.DONE) return proposal;
            if (deferred == null || proposal.missing() < deferred.missing()
                || proposal.missing() == deferred.missing() && proposal.uncraftable() < deferred.uncraftable()) {
                deferred = proposal;
            }
        }
        return null;
    }

    private void prepareRepairs() {
        seen = new ObjectOpenHashSet<>();
        seen.add(Arrays.asList(first.slots()));
        group = new int[encoded.length];
        membership = new ObjectArrayList<>(encoded.length);
        for (int i = 0; i < encoded.length; i++) {
            if (!first.slots()[i].equals(encoded[i])) singleGap = singleGap == -1 ? i : -2;
            group[i] = i;
            for (int j = 0; j < i; j++) {
                if (encoded[i].equals(encoded[j]) && choices.get(i).equals(choices.get(j))) {
                    group[i] = j;
                    break;
                }
            }
            membership.add(group[i] == i ? new ObjectOpenHashSet<>(choices.get(i)) : membership.get(group[i]));
        }
    }

    private void advance(Stage next) {
        stage = next;
        slot = variant = 0;
    }

    private GenericStack @Nullable [] repair() {
        var base = first.slots();
        if (stage == Stage.SINGLE_GAP || stage == Stage.POSITION) {
            // First change only the slots that needed a substitute. After trying coherent sets,
            // a few individual probes also cover position-sensitive recipes (e.g. B,A vs A,B).
            while (slot < base.length) {
                var options = choices.get(slot);
                boolean gap = slot == singleGap;
                if (gap != (stage == Stage.SINGLE_GAP) || variant >= (gap ? options.size() : Math.min(8, options.size()))) {
                    slot++;
                    variant = 0;
                    continue;
                }
                var option = options.get(variant++);
                if (option.equals(base[slot])) continue;
                var grid = base.clone();
                grid[slot] = option;
                return grid;
            }
            advance(stage == Stage.SINGLE_GAP ? Stage.REFILL : Stage.SWAP);
        } else if (stage == Stage.REFILL) {
            // Drop one substituted material at a time, never a subset of the other variants.
            // This covers a rejected ingredient occupying several slots with fragmented spares.
            while (singleGap == -2 && slot < base.length) {
                int index = slot++;
                if (base[index].equals(encoded[index])) continue;
                var grid = refill(base, index);
                if (grid != null) return grid;
            }
            advance(Stage.SETS);
        } else if (stage == Stage.SETS) {
            // Try one material for every occurrence of an encoded ingredient. Keep unrelated
            // ingredients fixed, including tools. Also try matching ranks across different groups.
            while (variant < widest) {
                if (slot == base.length) {
                    var grid = base.clone();
                    for (int i = 0; i < grid.length; i++) {
                        if (variant < choices.get(i).size()) grid[i] = choices.get(i).get(variant);
                    }
                    variant++;
                    slot = 0;
                    return grid;
                }
                int i = slot++;
                if (group[i] != i || variant >= choices.get(i).size()) continue;
                var option = choices.get(i).get(variant);
                var grid = base.clone();
                for (int j = 0; j < grid.length; j++) {
                    if (!encoded[i].equals(encoded[j])) continue;
                    if (!membership.get(j).contains(option)) return null;
                    grid[j] = option;
                }
                return grid;
            }
            advance(Stage.POSITION);
        } else if (stage == Stage.SWAP) {
            while (slot < base.length) {
                if (variant <= slot) variant = slot + 1;
                if (variant >= base.length) {
                    slot++;
                    continue;
                }
                int other = variant++;
                if (base[slot].equals(base[other]) || !choices.get(slot).contains(base[other])
                    || !choices.get(other).contains(base[slot])) continue;
                var grid = base.clone();
                grid[slot] = base[other];
                grid[other] = base[slot];
                return grid;
            }
            advance(Stage.ENCODED);
        } else {
            advance(Stage.DONE);
            if (allowMissing) return encoded;
        }
        return null;
    }

    private GenericStack @Nullable [] refill(GenericStack[] base, int index) {
        var rejected = base[index];
        var grid = base.clone();
        for (int i = 0; i < grid.length; i++) {
            if (!grid[i].equals(rejected) || grid[i].equals(encoded[i])) continue;
            if (i < index) return null;
            grid[i] = null;
        }
        for (int i : order) {
            if (grid[i] != null) continue;
            for (var option : choices.get(i)) {
                if (option.equals(rejected) || !fits(grid, option, 1, -1)) continue;
                grid[i] = option;
                break;
            }
            if (grid[i] == null) return null;
        }
        return grid;
    }
}
