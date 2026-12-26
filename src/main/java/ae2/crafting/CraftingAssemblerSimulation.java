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
    private static final int CALLBACK_BATCH = 128;
    static final int MAX_GRID_CHOICES = 65_536;
    private final IAssemblerPattern pattern;
    private final World level;
    private Map<Object, Evaluation> results;
    private final boolean directGrid;
    private Map<Validity, Boolean> valid;
    private Map<Selection, SelectionOutcome> selections;
    private AEKey2LongMap gridCapacity;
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
        this.directGrid = singleSlots(pattern);
    }

    static boolean singleSlots(IAssemblerPattern pattern) {
        if (pattern.getClass() != AECraftingPattern.class) return false;
        for (var input : pattern.getInputs()) if (input.getMultiplier() != 1) return false;
        return true;
    }

    /**
     * CPU execution bridge; mutable simulation state and selected results stay inside the crafting package.
     */
    public static KeyCounter @Nullable [] extractInputs(IAssemblerPattern assembler, ICraftingInventory source,
                                                        World level, KeyCounter outputs, KeyCounter containers,
                                                        int multiplier) {
        if (multiplier <= 0) return null;
        var simulation = new CraftingAssemblerSimulation(assembler, level);
        var choice = simulation.selectBatch(source, multiplier);
        return choice == null ? null : extractSelected(assembler, source, outputs, containers, multiplier,
            choice.inputs(), choice.returned());
    }

    @Nullable Result selectBatch(ICraftingInventory source, int multiplier) {
        if (multiplier == 1) return select(source, false);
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
        return select(scaled, false);
    }

    static KeyCounter @Nullable [] extractSelected(IAssemblerPattern assembler, ICraftingInventory source,
                                                  KeyCounter outputs, KeyCounter containers, int multiplier,
                                                  List<List<GenericStack>> inputs, KeyCounter returned) {
        var table = new KeyCounter[assembler.getInputs().length];
        for (int i = 0; i < table.length; i++) {
            table[i] = KeyCounter.checked();
            var bag = inputs.get(i);
            for (int j = 0, count = bag.size(); j < count; j++) {
                var stack = bag.get(j);
                long amount = KeyAmounts.multiply(stack.what(), stack.amount(), multiplier);
                long extracted = source.extract(stack.what(), amount, Actionable.MODULATE);
                table[i].add(stack.what(), extracted);
                if (extracted != amount) {
                    CraftingCpuHelper.reinjectPatternInputs(source, table);
                    return null;
                }
            }
        }
        returned.forEach((key, amount) -> containers.add(key, KeyAmounts.multiply(key, amount, multiplier)));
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
        var selection = candidates(inventory, allowMissing, craftableInputs, worker, 1);
        if (selection == null && worker && lastFailure == null) {
            // Finish small cold searches in the same handoff as their ingredient callbacks.
            // Large native grids return just the candidates for incremental worker traversal.
            SelectionOutcome outcome = CraftingCalculation.runOnMainThread(() -> {
                var cold = candidates(inventory, allowMissing, craftableInputs, false, 1);
                if (cold == null || directGrid && cold.batchCallbacks()) return cold;
                return resolve(cold, false);
            });
            if (outcome instanceof Selection ready) return resolve(ready, true);
            return (Result) outcome;
        }
        return selection == null ? null : resolve(selection, worker);
    }

    private @Nullable Result resolve(Selection selection, boolean worker) {
        if (selections == null) selections = boundedCache();
        var cachedSelection = selections.get(selection);
        if (cachedSelection instanceof Result result) return result;
        if (cachedSelection instanceof SelectionFailure failure) {
            lastFailure = failure;
            return null;
        }
        if (worker && (!directGrid || !selection.batchCallbacks())) {
            return CraftingCalculation.runOnMainThread(() -> search(selection));
        }
        return search(selection);
    }

    @Nullable Selection candidates(ICraftingInventory inventory, boolean allowMissing,
                                   @Nullable List<GenericStack> craftableInputs, boolean worker, int copies) {
        var inputs = pattern.getInputs();
        if (gridCapacity == null) gridCapacity = new AEKey2LongMap.SaturatingOpenHashMap(inputs.length);
        else gridCapacity.clear();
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
                    // Batch cold ingredient callbacks; a hit or an empty slot stays on the worker.
                    Boolean accepted = cachedAcceptance(input, key);
                    if (accepted == null && worker) return null;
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
            long capacity = LongMath.saturatedMultiply(gridCapacity.getLong(entry.getKey()), copies);
            if (capacity == 0) it.remove();
            else if (entry.getLongValue() > capacity) entry.setValue(capacity);
        }
        return new Selection(choices, available, allowMissing, craftableInputs,
            combinations > MAX_GRID_CHOICES && pattern instanceof AECraftingPattern, combinations > CALLBACK_BATCH);
    }

    private @Nullable Result search(Selection selection) {
        var inputs = pattern.getInputs();
        var choices = selection.choices();
        var available = selection.available();
        boolean allowMissing = selection.allowMissing();
        var order = new Integer[inputs.length];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, Comparator.comparingInt(i -> choices.get(i).size()));
        var search = new Search(available, inputs, choices, order, allowMissing, selection.craftableInputs());
        if (selection.wide()) {
            search.visitDeclaredFirst();
        } else {
            search.visit(0, 0);
        }
        search.flush();
        var result = search.best == null ? null : result(search.bestInputs, search.best);
        if (result == null) {
            lastFailure = new SelectionFailure(search.failureReason(), -1, allowMissing, available, search.firstRejectedInputs,
                search.firstRejected, search.completeChoices, search.stockRejections, 0, 0, 0);
        }
        // A large search may have evicted its winning grid. Keep that evaluation for narrower replay inventories.
        if (search.best != null) results.put(directGrid ? new GridKey(flatten(search.bestInputs)) : search.bestInputs, search.best);
        selections.put(selection, result == null ? lastFailure : result);
        // An exhaustive missing-mode search that found a fully stocked grid also solved real-stock mode,
        // provided that mode enumerates exactly the same choices. A truncated search cannot prove this.
        if (allowMissing && search.bestMissing == 0 && search.completeChoices < MAX_GRID_CHOICES) {
            selections.put(new Selection(choices, available, false, null, selection.wide(), selection.batchCallbacks()), result);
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
        return valid == null ? null : valid.get(new Validity(input, key));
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
        if (valid == null) valid = boundedCache();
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
        if (directGrid) return evaluateGrid(flatten(inputs), true);
        if (results == null) results = boundedCache();
        var cached = results.get(inputs);
        if (cached != null) return cached;
        if (scratch == null) scratch = new Grid(inputs.size());
        var evaluated = evaluateUncached(inputs, scratch);
        results.put(inputs, evaluated);
        return evaluated;
    }

    private static GenericStack[] flatten(List<List<GenericStack>> inputs) {
        var slots = new GenericStack[inputs.size()];
        for (int i = 0; i < slots.length; i++) slots[i] = inputs.get(i).getFirst();
        return slots;
    }

    private static List<List<GenericStack>> bags(GenericStack[] slots) {
        var inputs = new ObjectArrayList<List<GenericStack>>(slots.length);
        for (var slot : slots) inputs.add(List.of(slot));
        return inputs;
    }

    private Evaluation evaluateGrid(GenericStack[] slots, boolean diagnose) {
        if (results == null) results = boundedCache();
        var key = new GridKey(slots);
        var cached = results.get(key);
        if (cached != null) return cached;
        var evaluated = evaluateSelected(slots, diagnose);
        // A rejected grid without diagnostics is disposable; do not evict reusable grids
        // or deprive another search of its first concrete failure.
        if (evaluated != REJECTED) {
            key.slots = slots.clone();
            results.put(key, evaluated);
        }
        return evaluated;
    }

    private static final Evaluation REJECTED = new Evaluation(null, 0, null, null, null);

    Evaluation evaluateSelected(GenericStack[] slots, boolean diagnose) {
        if (!directGrid) {
            var inputs = adapterBags(slots);
            if (scratch == null) scratch = new Grid(inputs.size());
            return evaluateUncached(inputs, scratch, null, diagnose);
        }
        if (scratch == null) scratch = new Grid(0);
        return evaluateUncached(null, scratch, slots, diagnose);
    }

    CraftingAssemblerDispatch.Prepared prepared(GenericStack[] slots, Evaluation evaluated, int copies) {
        return new CraftingAssemblerDispatch.Prepared(directGrid ? bags(slots) : adapterBags(slots),
            evaluated.returned(), copies);
    }

    boolean missingStock() {
        return lastFailure != null && lastFailure.invalidTemplates() == 0;
    }

    // Unlike native grids, an addon may combine multiple physical slots into one input.
    // Reconstruct that input's bag without imposing one variant on all its units.
    private List<List<GenericStack>> adapterBags(GenericStack[] slots) {
        var inputs = pattern.getInputs();
        var bags = new ObjectArrayList<List<GenericStack>>(inputs.length);
        int index = 0;
        for (var input : inputs) {
            long units = input.getMultiplier();
            if (units == 1) {
                bags.add(List.of(slots[index++]));
            } else {
                var totals = KeyCounter.checked();
                for (long j = 0; j < units; j++) {
                    var slot = slots[index++];
                    totals.add(slot.what(), slot.amount());
                }
                var bag = new ObjectArrayList<GenericStack>(totals.size());
                totals.forEach((key, amount) -> bag.add(new GenericStack(key, amount)));
                bags.add(bag);
            }
        }
        return bags;
    }

    private static final class GridKey {
        GenericStack[] slots;
        final int hash;

        GridKey(GenericStack[] slots) {
            this.slots = slots;
            hash = Arrays.hashCode(slots);
        }

        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return other instanceof GridKey key && Arrays.equals(slots, key.slots);
        }
    }

    private Evaluation evaluateUncached(List<List<GenericStack>> inputs, Grid scratch) {
        return evaluateUncached(inputs, scratch, null, true);
    }

    private Evaluation evaluateUncached(@Nullable List<List<GenericStack>> inputs, Grid scratch,
                                        GenericStack @Nullable [] slots, boolean diagnose) {
        // The adapter may consume its input table or write only occupied grid slots. Reset both before reuse.
        // No scratch counter or ItemStack is retained in an evaluation or a selected result.
        var grid = scratch.inventory;
        String stage = "fillCraftingGrid";
        try {
            if (slots == null) {
                scratch.fill(inputs);
                pattern.fillCraftingGrid(scratch.table, grid::setInventorySlotContents);
            }
            stage = "assemble";
            assemblyFailure = null;
            // Subclasses may override assemble; their callback must keep its original virtual dispatch.
            var diagnostics = diagnose ? assemblyDiagnostics : null;
            var actual = GenericStack.fromItemStack(slots != null
                ? ((AECraftingPattern) pattern).assembleSelected(slots, grid, level, diagnostics)
                : pattern.getClass() == AECraftingPattern.class
                    ? ((AECraftingPattern) pattern).assemble(grid, level, diagnostics) : pattern.assemble(grid, level));
            if (!pattern.getPrimaryOutput().equals(actual)) {
                if (!diagnose) return REJECTED;
                var observedGrid = assemblyFailure == null ? new GenericStack[grid.getSizeInventory()] : assemblyFailure.grid();
                if (assemblyFailure == null)
                    for (int slot = 0, size = observedGrid.length; slot < size; slot++)
                        observedGrid[slot] = GenericStack.fromItemStack(grid.getStackInSlot(slot));
                return new Evaluation(null, 0, assemblyFailure == null ? actual : assemblyFailure.actualOutput(),
                    observedGrid, assemblyFailure);
            }
            stage = "getRemainingItems";
            var returns = KeyCounter.checked();
            var remainders = pattern.getRemainingItems(grid);
            for (int i = 0, size = remainders.size(); i < size; i++) {
                var stack = GenericStack.fromItemStack(remainders.get(i));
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
                + ", selectedInputs=" + describeInputs(slots == null ? inputs : bags(slots)), failure);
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

    record Evaluation(@Nullable KeyCounter returned, long reusable, @Nullable GenericStack actualOutput,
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
                var bag = inputs.get(i);
                for (int j = 0, size = bag.size(); j < size; j++) {
                    var stack = bag.get(j);
                    table[i].add(stack.what(), stack.amount());
                }
            }
        }
    }

    record Selection(List<List<GenericStack>> choices, AEKey2LongMap available, boolean allowMissing,
                     @Nullable List<GenericStack> craftableInputs, boolean wide, boolean batchCallbacks) implements SelectionOutcome {
    }

    private sealed interface SelectionOutcome permits Result, SelectionFailure, Selection {
    }

    private final class Search {
        final AEKey2LongMap available;
        final IPatternDetails.IInput[] inputs;
        List<List<GenericStack>> options;
        final Integer[] order;
        final boolean allowMissing;
        final @Nullable List<GenericStack> craftableInputs;
        final KeyCounter[] selected;
        final GenericStack[] slots;
        final GenericStack[][] batch;
        int queued;
        long queuedMissing, queuedUncraftable;
        final AEKey2LongMap taken = new AEKey2LongMap.CheckedOpenHashMap();
        List<List<GenericStack>> alreadySearched;
        int outsideDeclared;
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
            slots = directGrid ? new GenericStack[inputs.length] : null;
            batch = CraftingCalculation.isCalculationThread() ? new GenericStack[CALLBACK_BATCH][inputs.length] : null;
            selected = new KeyCounter[directGrid ? 0 : inputs.length];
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
            if (narrowed) {
                alreadySearched = declared;
                visit(0, 0);
            }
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
                if (alreadySearched != null && outsideDeclared == 0) return;
                if (batch != null) {
                    // Flush before changing score so a lower shortage prunes exactly the same later grids.
                    if (queued > 0 && (queuedMissing != missing || queuedUncraftable != uncraftable)) flush();
                    if (missing > bestMissing) return;
                    queuedMissing = missing;
                    queuedUncraftable = uncraftable;
                    System.arraycopy(slots, 0, batch[queued++], 0, slots.length);
                    completeChoices++;
                    if (queued == batch.length) flush();
                } else {
                    completeChoices++;
                    consider(slots, missing, uncraftable);
                }
                return;
            }
            int index = order[depth];
            visitUnits(depth, index, inputs[index].getMultiplier(), 0, missing);
        }

        private void flush() {
            if (queued == 0) return;
            CraftingCalculation.runOnMainThread(() -> {
                for (int i = 0; i < queued; i++) consider(batch[i], queuedMissing, queuedUncraftable);
                return null;
            });
            queued = 0;
        }

        private void consider(GenericStack[] grid, long missing, long uncraftable) {
            var key = directGrid ? null : selectedBags();
            var result = directGrid ? evaluateGrid(grid, firstRejected == null) : evaluate(key);
            if (result.returned() == null) {
                if (firstRejected == null) {
                    firstRejected = result;
                    firstRejectedInputs = directGrid ? bags(grid) : key;
                }
                return;
            }
            // Damage and NBT are opaque. Preserve reusable tools even when they sort after consumables.
            if (missing < bestMissing || best == null || uncraftable < bestUncraftable
                || uncraftable == bestUncraftable && result.reusable() > best.reusable()) {
                best = result;
                bestInputs = directGrid ? bags(grid) : key;
                bestMissing = missing;
                bestUncraftable = uncraftable;
            }
        }

        private List<List<GenericStack>> selectedBags() {
            var key = new ObjectArrayList<List<GenericStack>>(selected.length);
            for (var bag : selected) {
                var stacks = new ObjectArrayList<GenericStack>();
                bag.forEach((what, amount) -> {
                    if (amount > 0) stacks.add(new GenericStack(what, amount));
                });
                key.add(stacks);
            }
            return key;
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
                long already = taken.getLong(option.what());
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
                boolean additional = alreadySearched != null && alreadySearched.get(index) != candidates
                    && !alreadySearched.get(index).contains(option);
                if (additional) outsideDeclared++;
                taken.addTo(option.what(), count);
                if (directGrid) slots[index] = option;
                else selected[index].add(option.what(), count);
                visitUnits(depth, index, units - 1, optionIndex, LongMath.saturatedAdd(missing, addedMissing));
                if (!directGrid) selected[index].remove(option.what(), count);
                taken.addTo(option.what(), -count);
                if (additional) outsideDeclared--;
                uncraftable = previousUncraftable;
            }
        }
    }
}
