package ae2.crafting.display;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.integration.data.CraftingTreeStackRegistry;
import ae2.crafting.graph.CompiledCraftingGraph;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.Object2LongMap;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Captures display data independently of live machine metadata. */
public final class DisplayRecipes {
    private static final CraftingMachines.MachineInfo EMPTY = new CraftingMachines.MachineInfo(List.of(), Map.of());
    private final Map<IPatternDetails, Recipe> recipes;

    /** Freeze slot quantities while the pattern is owned. Build variant maps only for an opened tree. */
    private record Recipe(List<GenericStack> outputs, KeyCounter allocation, GenericStack[] slots) {
        KeyCounter inputs() {
            if (allocation != null) return allocation.copyPositive();
            var result = new KeyCounter();
            for (var stack : slots) if (stack != null) result.add(stack.what(), stack.amount());
            return result;
        }
    }

    private final Map<IPatternDetails, CraftingMachines.MachineInfo> machines;

    private final CompiledCraftingGraph program;
    private final Object2LongMap<IPatternDetails> counts;

    public static DisplayRecipes indexed(CompiledCraftingGraph program, Object2LongMap<IPatternDetails> counts) {
        return new DisplayRecipes(Map.of(), Map.of(), program, counts);
    }

    private DisplayRecipes(Map<IPatternDetails, Recipe> recipes, Map<IPatternDetails, CraftingMachines.MachineInfo> machines,
                           CompiledCraftingGraph program, Object2LongMap<IPatternDetails> counts) {
        this.program = program;
        this.counts = counts;
        this.recipes = recipes;
        this.machines = machines;
    }

    java.util.Iterator<IPatternDetails> patterns() {
        if (program == null) return recipes.keySet().iterator();
        if (counts.size() > CraftingTreeStackRegistry.MAX_TREE_PROCESSES) return java.util.Collections.emptyIterator();
        return counts.keySet().iterator();
    }

    DisplayRecipes withMachines(Map<IPatternDetails, CraftingMachines.MachineInfo> machines) {
        return new DisplayRecipes(recipes, machines, program, counts);
    }

    public static final class Capture {
        private final Map<IPatternDetails, Recipe> recipes = new IdentityHashMap<>();
        private final java.util.Iterator<Object2LongMap.Entry<IPatternDetails>> entries;
        private final Map<IPatternDetails, KeyCounter> allocations;
        private IPatternDetails pattern;
        private KeyCounter inputs;
        private GenericStack[] slots;
        private long times;
        private int slot;

        public Capture(Object2LongMap<IPatternDetails> counts, Map<IPatternDetails, KeyCounter> allocations) {
            entries = counts.size() > CraftingTreeStackRegistry.MAX_TREE_PROCESSES
                ? java.util.Collections.emptyIterator() : counts.object2LongEntrySet().iterator();
            this.allocations = allocations;
        }

        public DisplayRecipes advance() {
            if (pattern == null) {
                if (!entries.hasNext()) return new DisplayRecipes(recipes, Map.of(), null, null);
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
                recipes.put(pattern, new Recipe(List.copyOf(pattern.getOutputs()), inputs, slots));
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

    public List<GenericStack> outputs(IPatternDetails pattern) {
        return program == null ? recipes.get(pattern).outputs() : List.of(program.output(pattern));
    }
    public KeyCounter inputs(IPatternDetails pattern) {
        return program == null ? recipes.get(pattern).inputs() : program.inputs(pattern, counts.getLong(pattern));
    }
    public CraftingMachines.MachineInfo machines(IPatternDetails pattern) { return machines.getOrDefault(pattern, EMPTY); }
}
