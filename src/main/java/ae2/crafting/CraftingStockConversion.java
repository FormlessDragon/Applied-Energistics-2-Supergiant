package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.helpers.patternprovider.PseudoPatternDetails;

import ae2.crafting.planning.FrozenPatternCounts;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import org.jetbrains.annotations.Nullable;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
    private final CraftingCalculation calculation;
    private final Map<AEKey, Integer> indices = new LinkedHashMap<>();
    private final List<Recipe> recipes = new ArrayList<>();
    private boolean allowPartial;
    private boolean fullyModeled = true;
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
        var search = start(plan, calculation, partial);
        while (!search.advance()) calculation.handlePausing();
        return search.result;
    }

    static CraftingStockConversion start(CraftingPlan plan, CraftingCalculation calculation, boolean partial) {
        var search = new CraftingStockConversion(plan, calculation);
        search.allowPartial = partial;
        search.index(plan.finalOutput().what());
        search.pendingKeys.add(plan.finalOutput().what());
        return search;
    }

    private final ArrayDeque<AEKey> pendingKeys = new ArrayDeque<>();
    private final ObjectOpenHashSet<AEKey> seenKeys = new ObjectOpenHashSet<>();
    private final ObjectOpenHashSet<IPatternDetails> patterns = new ObjectOpenHashSet<>();
    private java.util.Iterator<IPatternDetails> candidates = java.util.Collections.emptyIterator();
    private final ArrayDeque<State> pending = new ArrayDeque<>();
    private final HashSet<State> visited = new HashSet<>();
    private State best, current;
    private int transitions, recipeIndex, stockIndex = 1;
    private long batch;
    private CraftingPlan result;
    private Witness witness;

    CraftingPlan result() { return result; }

    boolean advance() throws InterruptedException {
        return calculation.timed("stock-conversion", () -> {
            if (best != null) return transition();
            try {
                return prepare();
            } catch (ArithmeticException overflow) {
                return true;
            }
        });
    }

    private static BigInteger total(KeyCounter counter) {
        var total = BigInteger.ZERO;
        for (var entry : counter) total = total.add(BigInteger.valueOf(entry.getLongValue()));
        return total;
    }

    private boolean prepare() {
        if (!original.emittedItems().isEmpty()) return true;
        if (candidates.hasNext()) {
            var pattern = candidates.next();
            if (!patterns.add(pattern)) return false;
            if (patterns.size() > MAX_PATTERN_CANDIDATES) return true;
            Recipe recipe;
            try {
                recipe = readRecipe(pattern, original.finalOutput().what());
            } catch (ArithmeticException overflow) {
                return false;
            }
            if (recipe == null) {
                fullyModeled = false;
                return false;
            }
            if (recipes.size() == MAX_PATTERNS) return true;
            for (var input : recipe.inputs.keySet()) {
                pendingKeys.add(input);
                index(input);
            }
            for (var output : recipe.outputs.keySet()) index(output);
            recipes.add(recipe);
            return indices.size() > MAX_KEYS;
        }
        if (!pendingKeys.isEmpty()) {
            var key = pendingKeys.removeFirst();
            if (seenKeys.add(key)) candidates = calculation.getCraftingFor(key).iterator();
        } else if (recipes.isEmpty()) return true;
        else if (keys == null) {
            keys = List.copyOf(indices.keySet());
            initial = new long[keys.size()];
            reserves = new long[keys.size()];
            supplied = KeyCounter.checked();
        } else if (stockIndex < keys.size()) {
            int i = stockIndex++;
            var key = keys.get(i);
            initial[i] = calculation.getNetworkAmount(key);
            reserves[i] = original.recursiveReserveTargets().get(key);
            if (initial[i] > 0) supplied.add(key, initial[i]);
        } else if (recipeIndex < recipes.size()) recipes.get(recipeIndex++).compile(indices);
        else {
            recipeIndex = 0;
            best = new State(initial, new long[recipes.size()], null);
            pending.add(best);
            visited.add(best);
        }
        return false;
    }

    private @Nullable Recipe readRecipe(IPatternDetails pattern, AEKey target) {
        if (pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern)) return null;
        var structure = this.calculation.patternStructure(pattern);
        if (structure != null) {
            if (!structure.nonGrowing || structure.inputs.isEmpty() || structure.produced.isEmpty() || structure.consumes(target))
                return null;
            var keys = new ObjectOpenHashSet<AEKey>();
            keys.add(target);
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
        for (var output : pattern.getOutputs()) {
            if (output.amount() <= 0) return null;
            if (keys.add(output.what()) && keys.size() > MAX_KEYS) return null;
            outputs.add(output.what(), output.amount());
        }
        if (inputs.isEmpty() || outputs.isEmpty() || total(outputs).compareTo(total(inputs)) > 0) return null;
        return new Recipe(pattern, inputs, outputs);
    }

    private void index(AEKey key) {
        this.indices.computeIfAbsent(key, ignored -> this.indices.size());
    }

    /** Unit and maximum batches are separate transitions of the breadth-first search. */
    private boolean transition() throws InterruptedException {
        if (witness != null) {
            try {
                if (!witness.advance()) return false;
            } catch (ArithmeticException overflow) {
                // A speculative path may overflow aggregate totals even though individual inventories fit.
            }
            if (result != null || witness.last) return true;
            pending.addLast(witness.end);
            witness = null;
            return false;
        }
        if (current == null || recipeIndex == recipes.size()) {
            if (pending.isEmpty()) {
                if (!allowPartial || !fullyModeled) return true;
                witness = new Witness(best, true);
                return false;
            }
            current = pending.removeFirst();
            recipeIndex = 0;
        }
        int i = recipeIndex;
        var recipe = recipes.get(i);
        long times = batch;
        if (batch == 0) {
            if (++transitions > MAX_TRANSITIONS) return true;
            long maximum = recipe.runnable(current.inventory);
            long output = recipe.outputs.get(keys.getFirst());
            if (output > 0) {
                long remaining = original.finalOutput().amount() - current.inventory[0];
                maximum = remaining <= 0 ? 0 : Math.min(maximum, 1 + (remaining - 1) / output);
            }
            if (maximum > 1) batch = maximum;
            else recipeIndex++;
            if (maximum == 0) return false;
            times = 1;
        } else {
            batch = 0;
            recipeIndex++;
        }
        var inventory = recipe.run(current.inventory, times);
        if (inventory == null || times > Long.MAX_VALUE - current.crafts[i]) return false;
        var crafts = current.crafts.clone();
        crafts[i] += times;
        var next = new State(inventory, crafts, current);
        if (!visited.add(next)) return false;
        if (visited.size() > MAX_STATES) return true;
        if (inventory[0] > best.inventory[0]) best = next;
        if (coversRequest(inventory)) {
            witness = new Witness(next, false);
            return false;
        }
        pending.addLast(next);
        return false;
    }

    private boolean coversRequest(long[] inventory) {
        if (inventory[0] < this.original.finalOutput().amount()) return false;
        for (int i = 1; i < inventory.length; i++) if (inventory[i] < this.reserves[i]) return false;
        return true;
    }

    /** Retain the search path while the CPU proves the count vector or its exact execution order. */
    private final class Witness {
        final State end;
        final boolean last;
        final FrozenPatternCounts.Builder times = new FrozenPatternCounts.Builder(recipes.size());
        CraftingPlan.Revision revision;
        final KeyCounter missing = KeyCounter.checked();
        final ArrayList<CraftingDispatchOrder.Step> steps = new ArrayList<>();
        int index;
        State path;
        CraftingPlan candidate, trimmed;
        CraftingCalculation.Validation validation;
        CraftingCpuReplay.Required replay;
        CraftingCpuReplay.Proof proof;
        KeyCounter required;

        Witness(State end, boolean last) {
            this.end = end;
            this.last = last;
        }

        boolean advance() throws InterruptedException {
            if (candidate == null) {
                if (revision != null) {
                    candidate = revision.advance();
                    if (candidate != null) {
                        revision = null;
                        validation = new CraftingCalculation.Validation(candidate, false);
                    }
                } else if (index < end.crafts.length) {
                    int i = index++;
                    if (end.crafts[i] > 0) times.put(recipes.get(i).pattern, end.crafts[i]);
                } else {
                    long shortfall = original.finalOutput().amount() - end.inventory[0];
                    if (shortfall > 0) missing.add(original.finalOutput().what(), shortfall);
                    revision = original.new Revision(supplied, KeyCounter.checked(), missing, times.freeze(), calculation);
                }
            } else if (validation != null) {
                if (validation.advance()) {
                    validation = null;
                    replay = new CraftingCpuReplay.Required(candidate, calculation);
                }
            } else if (replay != null) {
                if (!replay.advance()) return false;
                required = replay.result;
                replay = null;
                if (required == null) {
                    if (path != null) return true;
                    path = end;
                    index = 0;
                } else index = 1;
            } else if (required == null) {
                if (path.parent == null) {
                    if (steps.isEmpty()) return true;
                    Collections.reverse(steps);
                    candidate.recordDispatchOrder(List.of(new CraftingDispatchOrder.Batch(steps, 1, true)));
                    replay = new CraftingCpuReplay.Required(candidate, calculation);
                } else {
                    int i = index++;
                    long crafts = path.crafts[i] - path.parent.crafts[i];
                    if (crafts > 0) steps.add(new CraftingDispatchOrder.Step(recipes.get(i).pattern, crafts));
                    if (index == end.crafts.length) {
                        path = path.parent;
                        index = 0;
                    }
                }
            } else if (index < initial.length) {
                int i = index++;
                long keep = Math.max(0, initial[i] - (end.inventory[i] - reserves[i]));
                if (keep > required.get(keys.get(i))) required.set(keys.get(i), keep);
            } else if (proof == null) {
                if (revision == null) revision = candidate.new Revision(required, null, null, candidate.patternTimes(), calculation);
                trimmed = revision.advance();
                if (trimmed == null) return false;
                trimmed.recordDispatchOrder(candidate.dispatchOrder());
                proof = new CraftingCpuReplay.Proof(trimmed, calculation);
            } else {
                var runs = proof.advance();
                if (runs == null) return false;
                result = runs ? trimmed : candidate;
                return true;
            }
            return false;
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
        public int hashCode() {
            return this.hash;
        }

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

        long @Nullable [] run(long[] inventory, long times) {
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
