package ae2.crafting;

import ae2.api.config.Actionable;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.api.storage.AEKeyFilter;
import ae2.container.ContainerConstants;
import ae2.core.localization.PlayerMessages;
import ae2.crafting.execution.CraftingCpuHelper;
import ae2.crafting.inv.ICraftingInventory;
import ae2.crafting.inv.NetworkCraftingSimulationState;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.util.CollectionLoops;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Complete-grid allocation and deterministic state transitions. Caches belong to one calculation, never a world.
 */
public final class CraftingAssemblerSimulation {
    private static final int CACHE_SIZE = 256;
    private static final int MAX_GRID_CHOICES = 65_536;
    private final IAssemblerPattern pattern;
    private final World level;
    private final Map<List<List<GenericStack>>, Evaluation> results = boundedCache();
    private final Map<Validity, Boolean> valid = boundedCache();
    private final Map<Selection, SelectionOutcome> selections = boundedCache();
    private final AEKey2LongMap gridCapacity = new AEKey2LongMap.SaturatingOpenHashMap();
    private @Nullable SelectionFailure lastFailure;
    private @Nullable Grid scratch;
    private boolean defaultEvaluated;
    private @Nullable Evaluation defaultEvaluation;
    private List<List<GenericStack>> defaultInputs;
    private @Nullable Result defaultResult;
    private @Nullable Boolean hasAlternative;
    private @Nullable AECraftingPattern.AssemblyFailure assemblyFailure;
    private final Consumer<AECraftingPattern.AssemblyFailure> assemblyDiagnostics = failure -> assemblyFailure = failure;

    CraftingAssemblerSimulation(IAssemblerPattern pattern, World level) {
        this.pattern = pattern;
        this.level = level;
    }

    /**
     * CPU execution bridge; mutable simulation state and selected results stay inside the crafting package.
     */
    public static KeyCounter @Nullable [] extractInputs(IAssemblerPattern assembler, ICraftingInventory source,
                                                        World level, KeyCounter outputs, KeyCounter containers,
                                                        int multiplier) {
        if (multiplier <= 0) return null;
        var simulation = new CraftingAssemblerSimulation(assembler, level);
        // A provider receives per-slot bags, not a sequence of grids. Keep a merged push homogeneous so
        // independently draining those bags cannot recombine two valid grids into an invalid one.
        var scaled = new ICraftingInventory() {
            public void insert(AEKey key, long amount, Actionable mode) {
                throw new UnsupportedOperationException();
            }

            public long extract(AEKey key, long amount, Actionable mode) {
                if (mode != Actionable.SIMULATE) throw new UnsupportedOperationException();
                return Math.min(amount, source.extract(key, Long.MAX_VALUE, Actionable.SIMULATE) / multiplier);
            }

            public Iterable<AEKey> findFuzzyTemplates(AEKey key) {
                return source.findFuzzyTemplates(key);
            }
        };
        var choice = simulation.select(scaled, false);
        if (choice == null) return null;
        var table = new KeyCounter[assembler.getInputs().length];
        for (int i = 0; i < table.length; i++) {
            table[i] = KeyCounter.checked();
            for (var stack : choice.inputs().get(i)) {
                long amount = KeyAmounts.multiply(stack.what(), stack.amount(), multiplier);
                long extracted = source.extract(stack.what(), amount, Actionable.MODULATE);
                table[i].add(stack.what(), extracted);
                if (extracted != amount) {
                    CraftingCpuHelper.reinjectPatternInputs(source, table);
                    return null;
                }
            }
        }
        choice.returned().forEach((key, amount) -> containers.add(key, KeyAmounts.multiply(key, amount, multiplier)));
        for (var output : assembler.getOutputs())
            outputs.add(output.what(),
                KeyAmounts.multiply(output.what(), output.amount(), multiplier));
        return table;
    }

    private static <K, V> Map<K, V> boundedCache() {
        return new Object2ObjectLinkedOpenHashMap<>(0) {
            @Override
            public V put(K key, V value) {
                V previous = putAndMoveToLast(key, value);
                if (size() > CACHE_SIZE) removeFirst();
                return previous;
            }
        };
    }

    @Nullable Result select(ICraftingInventory inventory, boolean allowMissing) {
        return select(inventory, allowMissing, null);
    }

    @Nullable Result select(ICraftingInventory inventory, boolean allowMissing,
                            @Nullable List<GenericStack> craftableInputs) {
        boolean worker = CraftingCalculation.isCalculationThread();
        if (worker && pattern.getClass() != AECraftingPattern.class) {
            return CraftingCalculation.runOnMainThread(() -> select(inventory, allowMissing, craftableInputs));
        }
        lastFailure = null;
        var inputs = pattern.getInputs();
        gridCapacity.clear();
        var available = new AEKey2LongMap.OpenHashMap();
        var choices = new ObjectArrayList<List<GenericStack>>(inputs.length);
        long combinations = 1;
        for (int slot = 0, inputCount = inputs.length; slot < inputCount; slot++) {
            var input = inputs[slot];
            var options = new ObjectArrayList<GenericStack>();
            var seen = new ObjectOpenHashSet<GenericStack>();
            int templatesSeen = 0, understockedTemplates = 0, invalidTemplates = 0;
            var declared = input.possibleInputs();
            for (int p = 0; p < declared.length; p++) {
                var possible = declared[p];
                if (p > 0 && possible.equals(declared[0])) continue;
                for (var key : inventory.findFuzzyTemplates(possible.what())) {
                    templatesSeen++;
                    if (!available.containsKey(key)) {
                        available.put(key, inventory.extract(key, Long.MAX_VALUE, Actionable.SIMULATE));
                    }
                    if (available.getLong(key) < possible.amount()) {
                        understockedTemplates++;
                        continue;
                    }
                    var option = new GenericStack(key, possible.amount());
                    if (!seen.add(option)) continue;
                    // Batch all cold ingredient callbacks and the grid search in a single handoff. The
                    // tick thread rebuilds the choices once; a hit or an empty slot stays on the worker.
                    Boolean accepted = cachedAcceptance(input, key);
                    if (accepted == null && worker) {
                        return CraftingCalculation.runOnMainThread(() -> select(inventory, allowMissing, craftableInputs));
                    }
                    if (accepted != null ? accepted : checkCandidate(input, key)) options.add(option);
                    else invalidTemplates++;
                }
            }
            if (options.size() > 1) {
                options.sort(Comparator.comparingInt(o -> o.what() instanceof AEItemKey item && item.getItem().isDamageable()
                    ? item.getFuzzySearchValue() : 0));
            }
            if (allowMissing && declared.length > 0) {
                var first = declared[0];
                var replacement = craftableInputs == null ? null : craftableInputs.get(slot);
                if (replacement != null) {
                    if (!available.containsKey(replacement.what())) {
                        available.put(replacement.what(), inventory.extract(replacement.what(), Long.MAX_VALUE, Actionable.SIMULATE));
                    }
                    if (!options.contains(replacement)) options.add(replacement);
                }
                if (!available.containsKey(first.what())) {
                    available.put(first.what(), inventory.extract(first.what(), Long.MAX_VALUE, Actionable.SIMULATE));
                }
                if (!options.contains(first)) options.add(first);
            }
            if (options.isEmpty()) {
                lastFailure = new SelectionFailure(PlayerMessages.CraftingNoInputCandidate, slot, allowMissing,
                    available, null, null, 0, 0, templatesSeen, understockedTemplates, invalidTemplates);
                return null;
            }
            choices.add(options);
            Object[] variants = options.elements();
            for (int i = 0, size = options.size(); i < size; i++) {
                var option = (GenericStack) variants[i];
                var key = option.what();
                long amount = LongMath.saturatedMultiply(option.amount(), input.getMultiplier());
                gridCapacity.addTo(key, amount);
            }
            if (combinations <= MAX_GRID_CHOICES) combinations *= options.size();
        }
        // Only simultaneous input capacity matters to a grid choice. Larger stock counts may change between
        // crafts without changing this search. New variants, depleted inputs and missing-item mode remain in the key.
        for (var it = Object2LongMaps.fastIterator(available); it.hasNext(); ) {
            var entry = it.next();
            long capacity = gridCapacity.getLong(entry.getKey());
            if (capacity == 0) it.remove();
            else if (entry.getLongValue() > capacity) entry.setValue(capacity);
        }
        var selection = new Selection(choices, available, allowMissing, craftableInputs);
        var cachedSelection = selections.get(selection);
        if (cachedSelection instanceof Result result) return result;
        if (cachedSelection instanceof SelectionFailure failure) {
            lastFailure = failure;
            return null;
        }
        // Stock checks and cache hits use calculation-local data. Keep the whole uncached grid search in
        // one tick-thread callback, including custom recipes, crafting events and remainder validation.
        boolean wide = combinations > MAX_GRID_CHOICES && pattern instanceof AECraftingPattern;
        if (worker) {
            return CraftingCalculation.runOnMainThread(() -> search(selection, wide));
        }
        return search(selection, wide);
    }

    private @Nullable Result search(Selection selection, boolean wide) {
        var inputs = pattern.getInputs();
        var choices = selection.choices();
        var available = selection.available();
        boolean allowMissing = selection.allowMissing();
        var order = new Integer[inputs.length];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, Comparator.comparingInt(i -> choices.get(i).size()));
        var search = new Search(available, inputs, choices, order, allowMissing, selection.craftableInputs());
        if (wide) {
            search.visitDeclaredFirst();
        } else {
            search.visit(0, 0);
        }
        var result = search.best == null ? null : result(search.bestInputs, search.best);
        if (result == null) {
            lastFailure = new SelectionFailure(search.failureReason(), -1, allowMissing, available, search.firstRejectedInputs,
                search.firstRejected, search.completeChoices, search.stockRejections, 0, 0, 0);
        }
        // A large search may have evicted its winning grid. Keep that evaluation for narrower replay inventories.
        if (search.best != null) results.put(search.bestInputs, search.best);
        selections.put(selection, result == null ? lastFailure : result);
        // An exhaustive missing-mode search that found a fully stocked grid also solved real-stock mode,
        // provided that mode enumerates exactly the same choices. A truncated search cannot prove this.
        if (allowMissing && search.bestMissing == 0 && search.completeChoices < MAX_GRID_CHOICES) {
            selections.put(new Selection(choices, available, false, null), result);
        }
        return result;
    }

    boolean hasAlternative(CraftingCalculation calculation, NetworkCraftingSimulationState stock) {
        if (hasAlternative != null) return hasAlternative;
        // A single item can have hundreds of unrelated metadata variants. Batch ingredient callbacks
        // for the whole grid and validate the encoded result on the same tick when no variant qualifies.
        if (CraftingCalculation.isCalculationThread()) {
            return CraftingCalculation.runOnMainThread(() -> hasAlternative(calculation, stock));
        }
        for (var input : pattern.getInputs()) {
            var choices = input.possibleInputs();
            var first = choices[0];
            for (var choice : choices) {
                AEKeyFilter other = key -> (choice.amount() != first.amount() || !key.equals(first.what()))
                    && accepts(input, key);
                if (stock.anyVariant(choice.what(), (key, amount) -> other.matches(key))
                    || calculation.getFuzzyCraftable(choice.what(), other) != null) return hasAlternative = true;
            }
        }
        defaultRemainders();
        return hasAlternative = false;
    }

    private @Nullable Boolean cachedAcceptance(IPatternDetails.IInput input, AEKey key) {
        if (pattern.getClass() == AECraftingPattern.class) {
            if (key.matches(input.possibleInputs()[0])) return true;
            if (!pattern.canSubstitute()) return false;
        }
        return valid.get(new Validity(input, key));
    }

    // Unknown variants are possible for scheduling purposes. Only a complete selection can consume them.
    boolean mayAccept(IPatternDetails.IInput input, AEKey key) {
        return cachedAcceptance(input, key) != Boolean.FALSE;
    }

    private boolean accepts(IPatternDetails.IInput input, AEKey key) {
        var cached = cachedAcceptance(input, key);
        if (cached != null) return cached;
        if (CraftingCalculation.isCalculationThread()) {
            return CraftingCalculation.runOnMainThread(() -> checkCandidate(input, key));
        }
        return checkCandidate(input, key);
    }

    private boolean checkCandidate(IPatternDetails.IInput input, AEKey key) {
        boolean accepted;
        try {
            accepted = pattern instanceof AECraftingPattern nativePattern
                ? nativePattern.isInputCandidate(input, key) : input.isValid(key, level);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("Assembler callback failed: stage=validateInput, candidate=" + key.toTag()
                + ", " + describePattern(), failure);
        }
        valid.put(new Validity(input, key), accepted);
        return accepted;
    }

    boolean acceptsReplacement(AEKey seed, AEKey returned) {
        if (CraftingCalculation.isCalculationThread()) {
            return CraftingCalculation.runOnMainThread(() -> acceptsReplacement(seed, returned));
        }
        for (var input : pattern.getInputs()) {
            if (CollectionLoops.anyMatch(input.possibleInputs(), p -> p.what().equals(seed)) && accepts(input, returned))
                return true;
        }
        return false;
    }

    long defaultRemainderAmount(AEKey key) {
        var remainders = defaultRemainders();
        return remainders == null ? 0 : remainders.get(key);
    }

    @Nullable KeyCounter defaultRemainders() {
        if (defaultEvaluated) return defaultEvaluation == null ? null : defaultEvaluation.returned;
        if (CraftingCalculation.isCalculationThread()) {
            return CraftingCalculation.runOnMainThread(this::defaultRemainders);
        }
        var inputs = pattern.getInputs();
        var selected = new ObjectArrayList<List<GenericStack>>(inputs.length);
        for (var input : inputs) {
            var possible = input.possibleInputs();
            if (possible.length == 0) {
                defaultEvaluated = true;
                return null;
            }
            var bag = new ObjectArrayList<GenericStack>(1);
            bag.add(new GenericStack(possible[0].what(),
                KeyAmounts.multiply(possible[0].what(), possible[0].amount(), input.getMultiplier())));
            selected.add(bag);
        }
        defaultInputs = selected;
        defaultEvaluation = evaluate(selected);
        defaultEvaluated = true;
        return defaultEvaluation.returned;
    }

    @Nullable Result defaultResult() {
        if (defaultResult == null && defaultRemainders() != null) {
            defaultResult = result(defaultInputs, defaultEvaluation);
        }
        return defaultResult;
    }

    boolean hasFixedResultWithoutRemainders() {
        for (var input : pattern.getInputs()) {
            if (input.possibleInputs().length > 1) return false;
        }
        var returned = defaultRemainders();
        return returned != null && returned.isEmpty();
    }

    private Evaluation evaluate(List<List<GenericStack>> inputs) {
        var cached = results.get(inputs);
        if (cached != null) return cached;
        if (scratch == null) scratch = new Grid(inputs.size());
        var evaluated = evaluateUncached(inputs, scratch);
        results.put(inputs, evaluated);
        return evaluated;
    }

    private Evaluation evaluateUncached(List<List<GenericStack>> inputs, Grid scratch) {
        // The adapter may consume its input table or write only occupied grid slots. Reset both before reuse.
        // No scratch counter or ItemStack is retained in an evaluation or a selected result.
        scratch.fill(inputs);
        var grid = scratch.inventory;
        String stage = "fillCraftingGrid";
        try {
            pattern.fillCraftingGrid(scratch.table, grid::setInventorySlotContents);
            stage = "assemble";
            assemblyFailure = null;
            // Subclasses may override assemble; their callback must keep its original virtual dispatch.
            var actual = GenericStack.fromItemStack(pattern.getClass() == AECraftingPattern.class
                ? ((AECraftingPattern) pattern).assemble(grid, level, assemblyDiagnostics) : pattern.assemble(grid, level));
            if (!pattern.getPrimaryOutput().equals(actual)) {
                var observedGrid = assemblyFailure == null ? new GenericStack[grid.getSizeInventory()] : assemblyFailure.grid();
                if (assemblyFailure == null)
                    for (int slot = 0, size = observedGrid.length; slot < size; slot++)
                        observedGrid[slot] = GenericStack.fromItemStack(grid.getStackInSlot(slot));
                return new Evaluation(null, 0, assemblyFailure == null ? actual : assemblyFailure.actualOutput(),
                    observedGrid, assemblyFailure);
            }
            stage = "getRemainingItems";
            var returns = KeyCounter.checked();
            for (var remaining : pattern.getRemainingItems(grid)) {
                var stack = GenericStack.fromItemStack(remaining);
                if (stack != null) returns.add(stack.what(), stack.amount());
            }
            long reusable = 0;
            stage = "validateRemainder";
            for (var returned : returns) {
                for (var input : pattern.getInputs()) {
                    if (accepts(input, returned.getKey())) {
                        reusable = LongMath.saturatedAdd(reusable, returned.getLongValue());
                        break;
                    }
                }
            }
            return new Evaluation(returns, reusable, null, null, null);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("Assembler callback failed: stage=" + stage + ", " + describePattern()
                + ", selectedInputs=" + describeInputs(inputs), failure);
        }
    }

    CraftBranchFailure selectionFailure(AEKey what, long amount, String stage) {
        var failure = java.util.Objects.requireNonNull(lastFailure, "select must fail before reporting its failure");
        var reported = CraftBranchFailure.diagnosed(what, amount, failure.reason(),
            "stage=" + stage + ", " + describePattern() + ", " + failure.describe());
        if (failure.rejected() != null && failure.rejected().assemblyFailure() != null) {
            var cause = failure.rejected().assemblyFailure().cause();
            if (cause != null) reported.initCause(cause);
        }
        return reported;
    }

    String describePattern() {
        var detail = new StringBuilder("patternClass=").append(pattern.getClass().getName())
            .append(", definition=").append(pattern.getDefinition().toTag())
            .append(", expectedOutput=").append(describeStack(pattern.getPrimaryOutput())).append(", declaredInputs=[");
        var inputs = pattern.getInputs();
        for (int slot = 0, size = inputs.length; slot < size; slot++) {
            detail.append(slot).append(" multiplier=").append(inputs[slot].getMultiplier()).append(" options=[");
            for (var option : inputs[slot].possibleInputs()) detail.append(describeStack(option)).append(';');
            detail.append("];");
        }
        return detail.append(']').toString();
    }

    private static String describeStack(@Nullable GenericStack stack) {
        return stack == null ? "EMPTY" : stack.what().toTag() + " x " + stack.amount();
    }

    private static String describeInputs(List<List<GenericStack>> inputs) {
        var result = new StringBuilder("[");
        int[] slot = {0};
        CollectionLoops.forEach(inputs, bag -> {
            result.append(" slot ").append(slot[0]++).append('=');
            CollectionLoops.forEach(bag, stack -> result.append(describeStack(stack)).append(';'));
        });
        return result.append(']').toString();
    }

    private record SelectionFailure(PlayerMessages reason, int slot, boolean allowMissing, AEKey2LongMap available,
                                    @Nullable List<List<GenericStack>> rejectedInputs, @Nullable Evaluation rejected,
                                    int evaluatedGrids, long stockRejections, int templatesSeen, int understockedTemplates,
                                    int invalidTemplates) implements SelectionOutcome {
        String describe() {
            var detail = new StringBuilder("allowMissing=").append(allowMissing).append(", inputSlot=").append(slot)
                .append(", evaluatedGrids=").append(evaluatedGrids).append(", gridLimit=").append(MAX_GRID_CHOICES)
                .append(", stockRejectedBranches=").append(stockRejections).append(", observedStock=[");
            available.forEachEntry((key, amount) -> detail.append(key.toTag()).append('=').append(amount).append(';'));
            detail.append(']');
            if (slot >= 0) detail.append(", templatesSeen=").append(templatesSeen)
                .append(", understockedTemplates=").append(understockedTemplates)
                .append(", invalidTemplates=").append(invalidTemplates);
            if (rejected != null) {
                detail.append(", firstRejectedInputs=").append(describeInputs(rejectedInputs))
                    .append(", actualOutput=").append(describeStack(rejected.actualOutput()))
                    .append(", observedGrid=[");
                var grid = rejected.observedGrid();
                for (int i = 0, size = grid.length; i < size; i++)
                    detail.append(i).append('=').append(describeStack(grid[i])).append(';');
                detail.append(']');
                var nativeFailure = rejected.assemblyFailure();
                if (nativeFailure != null) detail.append(", nativeRejection=").append(nativeFailure.reason().getTranslationKey())
                    .append(", recipeId=").append(nativeFailure.recipeId()).append(", recipeClass=").append(nativeFailure.recipeClass())
                    .append(", gridWidth=").append(nativeFailure.width()).append(", gridHeight=").append(nativeFailure.height());
            }
            return detail.toString();
        }
    }

    private Result result(List<List<GenericStack>> inputs, Evaluation evaluated) {
        // Only the selected grid needs full material accounting. Candidate evaluations retain their returns alone.
        var consumed = KeyCounter.checked();
        for (var bag : inputs) {
            for (var stack : bag) consumed.add(stack.what(), stack.amount());
        }
        var output = KeyCounter.checked();
        output.addAll(evaluated.returned);
        for (var stack : pattern.getOutputs()) output.add(stack.what(), stack.amount());
        return new Result(inputs, consumed, evaluated.returned, output);
    }

    /**
     * Required stock before this same complete grid can execute a sequential batch.
     */
    long required(Result result, AEKey key, long crafts) {
        long in = result.consumed.get(key);
        if (!result.returned.isEmpty()) {
            if (CraftingCalculation.isCalculationThread()) {
                return CraftingCalculation.runOnMainThread(() -> required(result, key, crafts));
            }
            for (var input : pattern.getInputs()) {
                if (CollectionLoops.noneMatch(input.possibleInputs(), p -> p.what().getPrimaryKey() == key.getPrimaryKey()))
                    continue;
                if (result.returned.anyMatch((returned, amount) -> !returned.equals(key)
                    && (returned.getPrimaryKey() == key.getPrimaryKey() || accepts(input, returned)))) return in;
            }
        }
        return KeyAmounts.add(key, in, KeyAmounts.multiply(key, Math.max(0, in - result.output.get(key)), crafts - 1));
    }

    // Borrowed, read-only material accounts. The simulator never changes a published result.
    record Result(List<List<GenericStack>> inputs, KeyCounter consumed, KeyCounter returned, KeyCounter output)
        implements SelectionOutcome {
        long batchSize(ICraftingInventory inventory, long limit) {
            for (var entry : consumed) {
                long held = inventory.extract(entry.getKey(), Long.MAX_VALUE, Actionable.SIMULATE);
                if (held < entry.getLongValue()) return 0;
                long loss = entry.getLongValue() - output.get(entry.getKey());
                if (loss > 0) limit = Math.min(limit, (held - entry.getLongValue()) / loss + 1);
            }
            return limit;
        }
    }

    private record Validity(IPatternDetails.IInput input, AEKey key) {
    }

    private record Evaluation(@Nullable KeyCounter returned, long reusable, @Nullable GenericStack actualOutput,
                              GenericStack @Nullable [] observedGrid, @Nullable AECraftingPattern.AssemblyFailure assemblyFailure) {
    }

    private static final class Grid {
        private final KeyCounter[] table;
        private final InventoryCrafting inventory = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, 3, 3);

        private Grid(int inputs) {
            table = new KeyCounter[inputs];
            Arrays.setAll(table, i -> KeyCounter.checked());
        }

        private void fill(List<List<GenericStack>> inputs) {
            inventory.clear();
            for (int i = 0; i < table.length; i++) {
                table[i].clear();
                for (var stack : inputs.get(i)) table[i].add(stack.what(), stack.amount());
            }
        }
    }

    private record Selection(List<List<GenericStack>> choices, AEKey2LongMap available, boolean allowMissing,
                             @Nullable List<GenericStack> craftableInputs) {
    }

    private sealed interface SelectionOutcome permits Result, SelectionFailure {
    }

    private final class Search {
        final AEKey2LongMap available;
        final IPatternDetails.IInput[] inputs;
        List<List<GenericStack>> options;
        final Integer[] order;
        final boolean allowMissing;
        final @Nullable List<GenericStack> craftableInputs;
        final KeyCounter[] selected;
        final KeyCounter taken = KeyCounter.checked();
        long bestMissing = Long.MAX_VALUE;
        long uncraftable;
        long bestUncraftable = Long.MAX_VALUE;
        int completeChoices;
        Evaluation best;
        List<List<GenericStack>> bestInputs;
        Evaluation firstRejected;
        List<List<GenericStack>> firstRejectedInputs;
        long stockRejections;

        Search(AEKey2LongMap available, IPatternDetails.IInput[] inputs, List<List<GenericStack>> options,
               Integer[] order, boolean allowMissing, @Nullable List<GenericStack> craftableInputs) {
            this.available = available;
            this.inputs = inputs;
            this.options = options;
            this.order = order;
            this.allowMissing = allowMissing;
            this.craftableInputs = craftableInputs;
            selected = new KeyCounter[inputs.length];
            Arrays.setAll(selected, i -> KeyCounter.checked());
        }

        // A single unrelated metadata variant in the first slot can exhaust the grid budget.
        // Give the encoded grid and declared alternatives a turn before the wider fuzzy search.
        // Both passes share the same stock accounting, complete-grid validation and search budget.
        void visitDeclaredFirst() {
            var declared = new ObjectArrayList<List<GenericStack>>(inputs.length);
            boolean narrowed = false;
            for (int i = 0; i < inputs.length; i++) {
                var candidates = options.get(i);
                var remaining = new ObjectOpenHashSet<>(candidates);
                var preferred = new ObjectArrayList<GenericStack>();
                var replacement = craftableInputs == null ? null : craftableInputs.get(i);
                if (replacement != null && remaining.remove(replacement)) preferred.add(replacement);
                for (var stack : inputs[i].possibleInputs()) {
                    if (remaining.remove(stack)) preferred.add(stack);
                }
                if (preferred.isEmpty()) {
                    declared.add(candidates);
                } else {
                    narrowed |= !remaining.isEmpty();
                    declared.add(preferred);
                }
            }
            var all = options;
            options = declared;
            visit(0, 0);
            options = all;
            if (narrowed) visit(0, 0);
        }

        PlayerMessages failureReason() {
            if (completeChoices >= MAX_GRID_CHOICES) return PlayerMessages.CraftingGridSearchLimit;
            if (firstRejected == null) return PlayerMessages.CraftingGridInsufficientStock;
            var nativeFailure = firstRejected.assemblyFailure();
            return nativeFailure == null ? PlayerMessages.CraftingGridOutputMismatch : nativeFailure.reason();
        }

        void visit(int depth, long missing) {
            if (missing > bestMissing || completeChoices >= MAX_GRID_CHOICES) return;
            if (depth == order.length) {
                if (++completeChoices > MAX_GRID_CHOICES) return;
                var key = new ObjectArrayList<List<GenericStack>>(selected.length);
                for (var bag : selected) {
                    var stacks = new ObjectArrayList<GenericStack>();
                    for (var entry : bag) {
                        if (entry.getLongValue() > 0)
                            stacks.add(new GenericStack(entry.getKey(), entry.getLongValue()));
                    }
                    key.add(stacks);
                }
                var result = evaluate(key);
                if (result.returned() == null) {
                    if (firstRejected == null) {
                        firstRejected = result;
                        firstRejectedInputs = key;
                    }
                    return;
                }
                // Damage values and NBT are opaque recipe state. Prefer grids that return usable inputs,
                // so a consumable alternative cannot crowd a circulating tool out of every slot.
                if (missing < bestMissing || best == null || uncraftable < bestUncraftable
                    || uncraftable == bestUncraftable && result.reusable() > best.reusable()) {
                    best = result;
                    bestInputs = key;
                    bestMissing = missing;
                    bestUncraftable = uncraftable;
                }
                return;
            }
            int index = order[depth];
            visitUnits(depth, index, inputs[index].getMultiplier(), 0, missing);
        }

        private void visitUnits(int depth, int index, long units, int start, long missing) {
            if (missing > bestMissing || completeChoices >= MAX_GRID_CHOICES) return;
            if (units == 0) {
                visit(depth + 1, missing);
                return;
            }
            var candidates = options.get(index);
            for (int optionIndex = start, optionIndexLimit = candidates.size(); optionIndex < optionIndexLimit; optionIndex++) {
                if (completeChoices >= MAX_GRID_CHOICES) break;
                var option = candidates.get(optionIndex);
                long count = option.amount();
                long held = this.available.getLong(option.what());
                long already = taken.get(option.what());
                long available = Math.max(0, held - already);
                long addedMissing = Math.max(0, count - available);
                if (addedMissing > 0 && !allowMissing) {
                    stockRejections++;
                    continue;
                }
                // A slot's node can resolve a producer for a substitute even when it has no stock.
                // Keep the encoded input as a fallback for recipes rejecting the joint substitution.
                long previousUncraftable = uncraftable;
                if (addedMissing > 0) {
                    var replacement = craftableInputs == null ? null : craftableInputs.get(index);
                    if (!option.equals(replacement)) {
                        if (!option.equals(inputs[index].possibleInputs()[0])) continue;
                        if (replacement != null) uncraftable = LongMath.saturatedAdd(uncraftable, addedMissing);
                    }
                }
                taken.add(option.what(), count);
                selected[index].add(option.what(), count);
                visitUnits(depth, index, units - 1, optionIndex, LongMath.saturatedAdd(missing, addedMissing));
                selected[index].remove(option.what(), count);
                taken.remove(option.what(), count);
                uncraftable = previousUncraftable;
            }
        }
    }
}
