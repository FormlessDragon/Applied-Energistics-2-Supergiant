package ae2.crafting.display;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.CraftingCalculation;
import ae2.integration.data.CraftingTreeStackRegistry;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.Object2LongMap;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Captures display data while the request still owns its calculation and provider context. */
public final class DisplayRecipes {
    private static final CraftingMachines.MachineInfo EMPTY = new CraftingMachines.MachineInfo(List.of(), Map.of());
    private final Map<IPatternDetails, Recipe> recipes;

    /** Freeze slot quantities while the pattern is owned. Build variant maps only for an opened tree. */
    private record Recipe(List<GenericStack> outputs, KeyCounter allocation, GenericStack[] slots,
                          CraftingMachines.MachineInfo machines) {
        KeyCounter inputs() {
            if (allocation != null) return allocation.copyPositive();
            var result = new KeyCounter();
            for (var stack : slots) if (stack != null) result.add(stack.what(), stack.amount());
            return result;
        }
    }

    private DisplayRecipes(Map<IPatternDetails, Recipe> recipes) { this.recipes = recipes; }

    public static final class Capture {
        private final Map<IPatternDetails, Recipe> recipes = new IdentityHashMap<>();
        private final java.util.Iterator<Object2LongMap.Entry<IPatternDetails>> entries;
        private final Map<IPatternDetails, KeyCounter> allocations;
        private final CraftingCalculation calculation;
        private final Map<IPatternDetails, CraftingMachines.MachineInfo> machines = new IdentityHashMap<>();
        private final java.util.Iterator<IPatternDetails> providers;
        private IPatternDetails pattern;
        private KeyCounter inputs;
        private GenericStack[] slots;
        private long times;
        private int slot;

        public Capture(Object2LongMap<IPatternDetails> counts, Map<IPatternDetails, KeyCounter> allocations,
                       CraftingCalculation calculation) {
            entries = counts.size() > CraftingTreeStackRegistry.MAX_TREE_PROCESSES
                ? java.util.Collections.emptyIterator() : counts.object2LongEntrySet().iterator();
            this.allocations = allocations;
            this.calculation = calculation;
            providers = calculation == null || !entries.hasNext()
                ? java.util.Collections.emptyIterator() : counts.keySet().iterator();
        }

        public DisplayRecipes advance() {
            if (providers.hasNext()) {
                calculation.captureMachines(providers, machines);
                return null;
            }
            if (pattern == null) {
                if (!entries.hasNext()) return new DisplayRecipes(recipes);
                var entry = entries.next();
                pattern = entry.getKey();
                times = entry.getLongValue();
                inputs = allocations.get(pattern);
                slot = inputs == null ? 0 : -1;
                slots = inputs == null ? new GenericStack[pattern.getInputs().length] : null;
            } else if (slots != null && slot < slots.length) {
                var input = pattern.getInputs()[slot++];
                var candidates = input.possibleInputs();
                if (candidates.length > 0) {
                    var stack = candidates[0];
                    slots[slot - 1] = new GenericStack(stack.what(), LongMath.saturatedMultiply(times,
                        LongMath.saturatedMultiply(stack.amount(), input.getMultiplier())));
                }
            } else {
                recipes.put(pattern, new Recipe(List.copyOf(pattern.getOutputs()), inputs, slots,
                    machines.getOrDefault(pattern, EMPTY)));
                pattern = null;
            }
            return null;
        }

        public DisplayRecipes finish() {
            DisplayRecipes result;
            while ((result = advance()) == null) { }
            return result;
        }
    }

    public List<GenericStack> outputs(IPatternDetails pattern) { return recipes.get(pattern).outputs(); }
    public KeyCounter inputs(IPatternDetails pattern) { return recipes.get(pattern).inputs(); }
    public CraftingMachines.MachineInfo machines(IPatternDetails pattern) { return recipes.get(pattern).machines(); }
}
