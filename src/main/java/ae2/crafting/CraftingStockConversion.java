package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyCounter;
import ae2.api.stacks.KeyAmounts;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import org.jetbrains.annotations.Nullable;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Collections;

/**
 * A bounded fallback for exact, non-growing stock conversions. Reserving a downstream input too early can prevent
 * the tree from discovering a cycle which temporarily consumes that input and then returns enough for the request.
 * Search whole inventories instead, and publish a replacement only after proving its task counts run on the CPU.
 * Unsupported recipes are omitted from the search. Limits or a missing witness leave the original plan intact;
 * search exhaustion is never a shortage proof.
 */
final class CraftingStockConversion {
    private static final int MAX_KEYS = 64;
    private static final int MAX_PATTERNS = 64;
    private static final int MAX_PATTERN_CANDIDATES = 4096;
    private static final int MAX_STATES = 10_000;
    private static final int MAX_TRANSITIONS = 100_000;

    private final CraftingPlan original;
    private boolean allowPartial;
    private boolean fullyModeled = true;
    private final CraftingCalculation calculation;
    private final Map<AEKey, Integer> indices = new LinkedHashMap<>();
    private final List<Recipe> recipes = new ArrayList<>();
    private List<AEKey> keys;
    private long[] initial;
    private long[] reserves;
    private KeyCounter supplied;

    private CraftingStockConversion(CraftingPlan original, CraftingCalculation calculation) {
        this.original = original;
        this.calculation = calculation;
    }

    static @Nullable CraftingPlan tryPlan(CraftingPlan plan, CraftingCalculation calculation) throws InterruptedException {
        return tryPlan(plan, calculation, false);
    }

    static @Nullable CraftingPlan tryPartialPlan(CraftingPlan plan, CraftingCalculation calculation) throws InterruptedException {
        return tryPlan(plan, calculation, true);
    }

    private static @Nullable CraftingPlan tryPlan(CraftingPlan plan, CraftingCalculation calculation, boolean partial)
        throws InterruptedException {
        return calculation.timed("stock-conversion", () -> findPlan(plan, calculation, partial));
    }

    private static @Nullable CraftingPlan findPlan(CraftingPlan plan, CraftingCalculation calculation, boolean partial)
        throws InterruptedException {
        if (!plan.emittedItems().isEmpty()) return null;
        var search = new CraftingStockConversion(plan, calculation);
        search.allowPartial = partial;
        try {
            if (!search.prepare()) return null;
        } catch (ArithmeticException overflow) {
            // An unused alternative may not fit this exact-input model. Keep the already validated original plan.
            return null;
        }
        return search.search();
    }

    private boolean prepare() throws InterruptedException {
        var pending = new ArrayDeque<AEKey>();
        var visited = new ObjectOpenHashSet<AEKey>();
        var patterns = new ObjectOpenHashSet<IPatternDetails>();
        var target = this.original.finalOutput().what();
        index(target);
        pending.add(target);
        while (!pending.isEmpty()) {
            this.calculation.handlePausing();
            var key = pending.removeFirst();
            if (!visited.add(key)) continue;
            for (var pattern : this.calculation.getCraftingFor(key)) {
                if (!patterns.add(pattern)) continue;
                if (patterns.size() > MAX_PATTERN_CANDIDATES) return false;
                Recipe recipe;
                try {
                    recipe = readRecipe(pattern, target);
                } catch (ArithmeticException overflow) {
                    // An unused alternative cannot invalidate a witness made entirely of supported recipes.
                    continue;
                }
                if (recipe == null) { this.fullyModeled = false; continue; }
                if (this.recipes.size() == MAX_PATTERNS) return false;
                for (var input : recipe.inputs.keySet()) {
                    pending.add(input);
                    index(input);
                }
                for (var output : recipe.outputs.keySet()) index(output);
                if (this.indices.size() > MAX_KEYS) return false;
                this.recipes.add(recipe);
            }
        }
        if (this.recipes.isEmpty()) return false;
        this.keys = List.copyOf(this.indices.keySet());
        this.initial = new long[this.keys.size()];
        this.reserves = new long[this.keys.size()];
        this.supplied = KeyCounter.checked();
        var targets = this.original.recursiveReserveTargets();
        for (int i = 1, iLimit = this.keys.size(); i < iLimit; i++) {
            var key = this.keys.get(i);
            this.initial[i] = this.calculation.getNetworkAmount(key);
            this.reserves[i] = targets.get(key);
            if (this.initial[i] > 0) this.supplied.add(key, this.initial[i]);
        }
        for (var recipe : this.recipes) recipe.compile(this.indices);
        return true;
    }

    private @Nullable Recipe readRecipe(IPatternDetails pattern, AEKey target) {
        if (pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern)) return null;
        var structure = this.calculation.patternStructure(pattern);
        if (structure != null) {
            if (!structure.nonGrowing || structure.inputs.isEmpty() || structure.produced.isEmpty() || structure.consumes(target)) return null;
            var keys = new ObjectOpenHashSet<AEKey>(); keys.add(target);
            structure.inputs.forEach((key, amount) -> keys.add(key));
            structure.produced.forEach((key, amount) -> keys.add(key));
            return keys.size() > MAX_KEYS ? null : new Recipe(pattern, structure.inputs, structure.produced);
        }
        // Omit an oversized candidate before building its full variant ledger. Omitted recipes make
        // the search incomplete; they must never turn search exhaustion into a shortage proof.
        var keys = new ObjectOpenHashSet<AEKey>();
        keys.add(target);
        var inputs = KeyCounter.checked();
        var outputs = KeyCounter.checked();
        for (var input : pattern.getInputs()) {
            var variants = input.possibleInputs();
            if (variants.length != 1 || variants[0].amount() <= 0 || input.getMultiplier() <= 0
                || input.getRemainingKey(variants[0].what()) != null) return null;
            var stack = variants[0];
            // The final request is new production, never an extraction of stored output.
            // Cycles consuming the requested output keep using the general recursive planner.
            if (stack.what().equals(target)) return null;
            if (keys.add(stack.what()) && keys.size() > MAX_KEYS) return null;
            inputs.add(stack.what(), KeyAmounts.multiply(stack.what(), stack.amount(), input.getMultiplier()));
        }
        var outputStacks = ae2.util.CollectionLoops.copy(pattern.getOutputs());
        Object[] outputElements = outputStacks.elements();
        for (int i = 0, size = outputStacks.size(); i < size; i++) {
            var output = (ae2.api.stacks.GenericStack) outputElements[i];
            if (output.amount() <= 0) return null;
            if (keys.add(output.what()) && keys.size() > MAX_KEYS) return null;
            outputs.add(output.what(), output.amount());
        }
        if (inputs.isEmpty() || outputs.isEmpty() || total(outputs).compareTo(total(inputs)) > 0) return null;
        return new Recipe(pattern, inputs, outputs);
    }

    private int index(AEKey key) {
        return this.indices.computeIfAbsent(key, ignored -> this.indices.size());
    }

    private static BigInteger total(KeyCounter counter) {
        var total = BigInteger.ZERO;
        for (var entry : counter) total = total.add(BigInteger.valueOf(entry.getLongValue()));
        return total;
    }

    private @Nullable CraftingPlan search() throws InterruptedException {
        var pending = new ArrayDeque<State>();
        var visited = new HashSet<State>();
        var start = new State(this.initial, new long[this.recipes.size()], null);
        pending.add(start);
        visited.add(start);
        State best = start;
        int transitions = 0;
        while (!pending.isEmpty()) {
            this.calculation.handlePausing();
            var current = pending.removeFirst();
            for (int i = 0, iLimit = this.recipes.size(); i < iLimit; i++) {
                if (++transitions > MAX_TRANSITIONS) return null;
                var recipe = this.recipes.get(i);
                long maximum = recipe.runnable(current.inventory);
                if (recipe.outputs.get(this.keys.getFirst()) > 0) {
                    long remaining = this.original.finalOutput().amount() - current.inventory[0];
                    if (remaining <= 0) continue;
                    maximum = Math.min(maximum, 1 + (remaining - 1) / recipe.outputs.get(this.keys.getFirst()));
                }
                if (maximum == 0) continue;
                // Unit steps preserve all possible interleavings; a full batch shortcuts large conversions.
                for (long times : maximum == 1 ? new long[]{1} : new long[]{1, maximum}) {
                    long[] inventory = recipe.run(current.inventory, times);
                    if (inventory == null) continue;
                    if (times > Long.MAX_VALUE - current.crafts[i]) continue;
                    var crafts = current.crafts.clone();
                    crafts[i] += times;
                    var next = new State(inventory, crafts, current);
                    if (!visited.add(next)) continue;
                    if (visited.size() > MAX_STATES) return null;
                    if (inventory[0] > best.inventory[0]) best = next;
                    if (coversRequest(inventory)) {
                        var result = buildPlan(next);
                        if (result != null) return result;
                    }
                    pending.addLast(next);
                }
            }
        }
        return this.allowPartial && this.fullyModeled ? buildPlan(best) : null;
    }

    private boolean coversRequest(long[] inventory) {
        if (inventory[0] < this.original.finalOutput().amount()) return false;
        for (int i = 1; i < inventory.length; i++) if (inventory[i] < this.reserves[i]) return false;
        return true;
    }

    private @Nullable CraftingPlan buildPlan(State end) throws InterruptedException {
        var counts = end.crafts;
        try {
            var times = new Object2LongLinkedOpenHashMap<IPatternDetails>();
            for (int i = 0; i < counts.length; i++) if (counts[i] > 0) times.put(this.recipes.get(i).pattern, counts[i]);
            var missing = KeyCounter.checked();
            long shortfall = this.original.finalOutput().amount() - end.inventory[0];
            if (shortfall > 0) missing.add(this.original.finalOutput().what(), shortfall);
            var candidate = this.original.withContents(this.supplied, KeyCounter.checked(), missing,
                times, this.calculation);
            CraftingCalculation.validateAmounts(candidate);
            var required = CraftingCpuReplay.requiredStock(candidate, this.calculation);
            if (required == null) {
                // The search found an executable path. A different greedy hash order need not execute the same
                // count vector, so retain and independently validate the actual witness instead of rejecting it.
                var steps = new ArrayList<CraftingDispatchOrder.Step>();
                for (var current = end; current.parent != null; current = current.parent) {
                    for (int i = 0; i < counts.length; i++) {
                        long crafts = current.crafts[i] - current.parent.crafts[i];
                        if (crafts > 0) steps.add(new CraftingDispatchOrder.Step(this.recipes.get(i).pattern, crafts));
                    }
                }
                Collections.reverse(steps);
                candidate.recordDispatchOrder(List.of(new CraftingDispatchOrder.Batch(steps, 1, true)));
                required = CraftingCpuReplay.requiredStock(candidate, this.calculation);
                if (required == null) return null;
            }
            for (int i = 1; i < this.initial.length; i++) {
                long keep = Math.max(0, this.initial[i] - (end.inventory[i] - this.reserves[i]));
                if (keep > required.get(this.keys.get(i))) required.set(this.keys.get(i), keep);
            }
            var trimmed = candidate.withContents(required, KeyCounter.checked(), missing, times, this.calculation);
            trimmed.recordDispatchOrder(candidate.dispatchOrder());
            return CraftingCpuReplay.runs(trimmed, this.calculation) ? trimmed : candidate;
        } catch (ArithmeticException overflow) {
            // A speculative path may overflow aggregate crafted totals even though individual inventories fit.
            return null;
        }
    }

    private static final class State {
        final long[] inventory;
        final long[] crafts;
        final @Nullable State parent;
        private final int hash;

        State(long[] inventory, long[] crafts, @Nullable State parent) {
            this.inventory = inventory;
            this.crafts = crafts;
            this.parent = parent;
            this.hash = Arrays.hashCode(inventory);
        }

        @Override
        public int hashCode() { return this.hash; }

        @Override
        public boolean equals(Object other) {
            // The executable witness retains its own recipe counts and order. Reachability of future
            // crafts depends only on this inventory, so revisiting it cannot expose a new execution.
            return other instanceof State state && Arrays.equals(this.inventory, state.inventory);
        }
    }

    private static final class Recipe {
        final IPatternDetails pattern;
        final KeyCounter inputs;
        final KeyCounter outputs;
        int[] keys;
        long[] in;
        long[] out;

        Recipe(IPatternDetails pattern, KeyCounter inputs, KeyCounter outputs) {
            this.pattern = pattern;
            this.inputs = inputs;
            this.outputs = outputs;
        }

        void compile(Map<AEKey, Integer> indices) {
            var entries = new ArrayList<>(this.inputs.keySet());
            for (var key : this.outputs.keySet()) if (this.inputs.get(key) == 0) entries.add(key);
            this.keys = new int[entries.size()];
            this.in = new long[entries.size()];
            this.out = new long[entries.size()];
            for (int i = 0, iLimit = entries.size(); i < iLimit; i++) {
                this.keys[i] = indices.get(entries.get(i));
                this.in[i] = this.inputs.get(entries.get(i));
                this.out[i] = this.outputs.get(entries.get(i));
            }
        }

        long runnable(long[] inventory) {
            long maximum = Long.MAX_VALUE;
            for (int i = 0; i < this.keys.length; i++) {
                if (this.in[i] > 0) maximum = Math.min(maximum, inventory[this.keys[i]] / this.in[i]);
            }
            return maximum;
        }

        @Nullable long[] run(long[] inventory, long times) {
            var result = inventory.clone();
            try {
                for (int i = 0; i < this.keys.length; i++) {
                    result[this.keys[i]] = Math.addExact(result[this.keys[i]] - Math.multiplyExact(this.in[i], times),
                        Math.multiplyExact(this.out[i], times));
                }
            } catch (ArithmeticException overflow) {
                return null;
            }
            return result;
        }
    }
}
