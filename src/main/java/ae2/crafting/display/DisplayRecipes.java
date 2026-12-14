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

    private record Recipe(List<GenericStack> outputs, KeyCounter inputs, CraftingMachines.MachineInfo machines) {}

    private DisplayRecipes(Map<IPatternDetails, Recipe> recipes) { this.recipes = recipes; }

    public static final class Capture {
        private final Map<IPatternDetails, Recipe> recipes = new IdentityHashMap<>();
        private final java.util.Iterator<Object2LongMap.Entry<IPatternDetails>> entries;
        private final Map<IPatternDetails, KeyCounter> allocations;
        private final CraftingCalculation calculation;
        private IPatternDetails pattern;
        private KeyCounter inputs;
        private long times;
        private int slot;

        public Capture(Object2LongMap<IPatternDetails> counts, Map<IPatternDetails, KeyCounter> allocations,
                       CraftingCalculation calculation) {
            entries = counts.size() > CraftingTreeStackRegistry.MAX_TREE_PROCESSES
                ? java.util.Collections.emptyIterator() : counts.object2LongEntrySet().iterator();
            this.allocations = allocations;
            this.calculation = calculation;
        }

        public DisplayRecipes advance() {
            if (pattern == null) {
                if (!entries.hasNext()) return new DisplayRecipes(recipes);
                var entry = entries.next();
                pattern = entry.getKey();
                times = entry.getLongValue();
                inputs = allocations.get(pattern);
                slot = inputs == null ? 0 : -1;
                if (inputs == null) inputs = new KeyCounter();
            } else if (slot >= 0 && slot < pattern.getInputs().length) {
                var input = pattern.getInputs()[slot++];
                var candidates = input.possibleInputs();
                if (candidates.length > 0) {
                    var stack = candidates[0];
                    inputs.add(stack.what(), LongMath.saturatedMultiply(times,
                        LongMath.saturatedMultiply(stack.amount(), input.getMultiplier())));
                }
            } else {
                var machines = calculation == null ? EMPTY : calculation.getMachineInfo(pattern);
                recipes.put(pattern, new Recipe(List.copyOf(pattern.getOutputs()), inputs, machines));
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
