package ae2.crafting;

import ae2.api.config.Actionable;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingService;
import ae2.api.stacks.AEFluidKey;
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
import ae2.me.service.CraftingService;
import ae2.util.CollectionLoops;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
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
    static final int MAX_GRID_CHOICES = 1_024;
    private final IAssemblerPattern pattern;
    private final World level;
    private Map<Object, Evaluation> results;
    private ObjectOpenHashSet<GridKey> rejectedGrids;
    private final boolean directGrid;
    private final GenericStack[] encodedSlots;
    private boolean preferEncoded;
    private long exactSelections;
    private long gridEvaluations;
    private long rejectedCacheHits;
    private long searches;
    private long searchNanos;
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
    private List<AEKey>[] producers;
    private @Nullable AECraftingPattern.AssemblyFailure assemblyFailure;
    private final Consumer<AECraftingPattern.AssemblyFailure> assemblyDiagnostics = failure -> assemblyFailure = failure;

    CraftingAssemblerSimulation(IAssemblerPattern pattern, World level) {
        this.pattern = pattern;
        this.level = level;
        this.directGrid = singleSlots(pattern);
        this.encodedSlots = directGrid && pattern.canSubstitute()
            ? CraftingGridPlan.encodedSlots((AECraftingPattern) pattern) : null;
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
        // Check simultaneous requirements before enumerating variants. A disappearing tool can make
        // the next craft impossible, so keep comparing substitutes in that case.
        if (encodedSlots != null && CraftingAssemblerDispatch.copiesOf(encodedSlots, inventory, 1) == 1) {
            var encoded = defaultResult();
            if (encoded != null && preferEncoded) {
                exactSelections++;
                return encoded;
            }
        }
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
        long candidateCount = 0;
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
                if (directGrid) {
                    int exact = options.indexOf(declared[0]);
                    if (exact > 0) options.add(0, options.remove(exact));
                }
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
            candidateCount += options.size();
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
            candidateCount > CALLBACK_BATCH);
    }

    private @Nullable Result search(Selection selection) {
        long start = System.nanoTime();
        searches++;
        try {
            return searchGrids(selection);
        } finally {
            searchNanos += System.nanoTime() - start;
        }
    }

    void recordSearchCosts(CraftingCalculation calculation) {
        if (searches == 0 && exactSelections == 0) return;
        String id = pattern instanceof AECraftingPattern nativePattern ? nativePattern.getRecipeId().toString()
            : pattern.getClass().getName();
        var prefix = "assembler[" + id + "].";
        calculation.recordPerformanceCount(prefix + "exactSelections", exactSelections);
        calculation.recordPerformanceCount(prefix + "searches", searches);
        calculation.recordPerformanceCount(prefix + "gridEvaluations", gridEvaluations);
        calculation.recordPerformanceCount(prefix + "rejectedCacheHits", rejectedCacheHits);
        calculation.recordPerformanceStage(prefix + "searchElapsed", searchNanos);
    }

    private @Nullable Result searchGrids(Selection selection) {
        var inputs = pattern.getInputs();
        int units = 0;
        for (var input : inputs) {
            if (input.getMultiplier() > AECraftingPattern.CRAFTING_GRID_SLOTS - units) return bulk(selection);
            units += (int) input.getMultiplier();
        }
        var search = new Search(selection, units);
        if (CraftingCalculation.isCalculationThread()) {
            while (!CraftingCalculation.runOnMainThread(search::advance)) {
                // Large candidate sets must yield between batches of live recipe callbacks.
            }
        } else {
            while (!search.advance()) {
                // Already on the callback thread.
            }
        }
        var result = search.best == null ? null : result(search.bestInputs, search.best);
        if (result == null) {
            lastFailure = new SelectionFailure(search.failureReason(), -1, selection.allowMissing(), selection.available(),
                search.firstRejectedInputs, search.firstRejected, search.checked, search.checked == 0 ? 1 : 0, 0, 0, 0);
        }
        selections.put(selection, result == null ? lastFailure : result);
        if (selection.allowMissing() && search.bestMissing == 0) {
            selections.put(new Selection(selection.choices(), selection.available(), false, null, selection.batchCallbacks()), result);
        }
        return result;
    }

    // Addons may describe bulk quantities instead of physical slots. Drain each variant in
    // one operation without expanding the multiplier into a recursive stack of individual items.
    private @Nullable Result bulk(Selection selection) {
        var inputs = pattern.getInputs();
        var used = KeyCounter.checked();
        var bags = new ObjectArrayList<List<GenericStack>>(inputs.length);
        for (int i = 0; i < inputs.length; i++) {
            var bag = new ObjectArrayList<GenericStack>();
            long left = inputs[i].getMultiplier();
            for (var option : selection.choices().get(i)) {
                long held = selection.available().getLong(option.what()) - used.get(option.what());
                long count = Math.min(left, held / option.amount());
                if (count <= 0) continue;
                long amount = count * option.amount();
                used.add(option.what(), amount);
                bag.add(new GenericStack(option.what(), amount));
                left -= count;
                if (left == 0) break;
            }
            if (left > 0) {
                if (!selection.allowMissing()) {
                    lastFailure = new SelectionFailure(PlayerMessages.CraftingGridInsufficientStock, i, false,
                        selection.available(), null, null, 0, 1, 0, 0, 0);
                    return null;
                }
                var key = selection.craftableInputs() == null ? null : selection.craftableInputs().get(i);
                if (key == null) key = inputs[i].possibleInputs()[0];
                bag.add(new GenericStack(key.what(), KeyAmounts.multiply(key.what(), key.amount(), left)));
            }
            bags.add(bag);
        }
        var evaluation = evaluate(bags);
        if (evaluation.returned() != null) return result(bags, evaluation);
        lastFailure = new SelectionFailure(PlayerMessages.CraftingGridOutputMismatch, -1, selection.allowMissing(),
            selection.available(), bags, evaluation, 1, 0, 0, 0, 0);
        return null;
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

    /** Producer discovery is lazy. A fully stocked grid never needs to enumerate or test crafting routes. */
    @SuppressWarnings("unchecked")
    List<AEKey> producers(int slot, CraftingCalculation calculation, ICraftingService service) {
        if (!directGrid || !pattern.canSubstitute()) return List.of();
        var input = pattern.getInputs()[slot];
        var declared = input.possibleInputs();
        if (!(declared[0].what() instanceof AEItemKey) || declared[0].amount() != 1) return List.of();
        if (producers == null) producers = new List[pattern.getInputs().length];
        if (producers[slot] != null) return producers[slot];
        if (CraftingCalculation.isCalculationThread()) {
            return CraftingCalculation.runOnMainThread(() -> producers(slot, calculation, service));
        }
        var keys = new ObjectLinkedOpenHashSet<AEKey>();
        var families = new ObjectOpenHashSet<Object>();
        for (var option : declared) {
            if (option.amount() != 1 || !(option.what() instanceof AEItemKey key)) continue;
            if (service.canEmitFor(key) || !calculation.getCraftingFor(key).isEmpty()) keys.add(key);
            if (!families.add(key.getPrimaryKey())) continue;
            if (service instanceof CraftingService nativeService) {
                keys.addAll(nativeService.getFuzzyCraftables(key));
            } else {
                var fuzzy = service.getFuzzyCraftable(key, candidate -> !keys.contains(candidate)
                    && input.isValid(candidate, level));
                if (fuzzy != null) keys.add(fuzzy);
            }
        }
        // Ingredient lists (including OreIngredient) are hints. A different metadata or NBT
        // variant is useful only if it can still make the encoded output in this slot.
        keys.removeIf(key -> !input.isValid(key, level));
        return producers[slot] = List.copyOf(keys);
    }

    private @Nullable Boolean cachedAcceptance(IPatternDetails.IInput input, AEKey key) {
        if (pattern.getClass() == AECraftingPattern.class) {
            if (key.matches(input.possibleInputs()[0])) return true;
            if (!pattern.canSubstitute() || AEFluidKey.is(input.possibleInputs()[0])) return false;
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
        preferEncoded = encodedSlots != null && defaultEvaluation.returned() != null
            && preferStockedGrid(encodedSlots, defaultEvaluation);
        defaultEvaluated = true;
        return defaultEvaluation.returned;
    }

    @Nullable Result defaultResult() {
        if (defaultResult == null && defaultRemainders() != null) {
            defaultResult = result(defaultInputs, defaultEvaluation);
        }
        return defaultResult;
    }

    // A substitute for an ordinary ingredient need not trigger a search for better tools.
    // Treat tagged inputs conservatively: they may be chargeable tools without durability.
    private static boolean preferStockedGrid(GenericStack[] grid, Evaluation evaluation) {
        long tools = 0;
        for (var slot : grid) {
            if (!(slot.what() instanceof AEItemKey item)
                || !item.getItem().isDamageable() && !item.hasTagCompound()) continue;
            tools = LongMath.saturatedAdd(tools, slot.amount());
            long needed = 0;
            for (var input : grid) {
                if (input.what().getPrimaryKey() == item.getPrimaryKey()) {
                    needed = LongMath.saturatedAdd(needed, input.amount());
                }
            }
            long returned = 0;
            for (var remainder : evaluation.returned()) {
                if (remainder.getKey().getPrimaryKey() == item.getPrimaryKey()) {
                    returned = LongMath.saturatedAdd(returned, remainder.getLongValue());
                }
            }
            if (returned < needed) return false;
        }
        return evaluation.reusable() >= tools;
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
        if (!diagnose && rejectedGrids != null && rejectedGrids.contains(key)) {
            rejectedCacheHits++;
            return REJECTED;
        }
        var evaluated = evaluateSelected(slots, diagnose);
        // Replans often revisit the same prefix. Keep a bounded negative cache separate from results.
        // A search still obtains its first concrete diagnostic, even on a negative hit.
        if (evaluated == REJECTED) {
            if (rejectedGrids == null) rejectedGrids = new ObjectOpenHashSet<>();
            if (rejectedGrids.size() < CACHE_SIZE) {
                key.slots = slots.clone();
                rejectedGrids.add(key);
            }
        } else {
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
        gridEvaluations++;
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
                     @Nullable List<GenericStack> craftableInputs, boolean batchCallbacks) implements SelectionOutcome {
    }

    private sealed interface SelectionOutcome permits Result, SelectionFailure, Selection {
    }

    private final class Search {
        final Selection selection;
        final CraftingGridStock allocation;
        int checked;
        Evaluation best;
        CraftingGridStock.Proposal bestProposal;
        long bestMissing = Long.MAX_VALUE;
        long bestUncraftable = Long.MAX_VALUE;
        List<List<GenericStack>> bestInputs;
        Evaluation firstRejected;
        List<List<GenericStack>> firstRejectedInputs;

        Search(Selection selection, int units) {
            this.selection = selection;
            allocation = new CraftingGridStock(pattern.getInputs(), selection, units, 1);
        }

        PlayerMessages failureReason() {
            if (checked >= MAX_GRID_CHOICES) return PlayerMessages.CraftingGridSearchLimit;
            if (firstRejected == null) return PlayerMessages.CraftingGridInsufficientStock;
            var failure = firstRejected.assemblyFailure();
            return failure == null ? PlayerMessages.CraftingGridOutputMismatch : failure.reason();
        }

        boolean advance() {
            for (int step = 0; step < CALLBACK_BATCH && checked < MAX_GRID_CHOICES; step++) {
                // Even a very wide fuzzy family must not crowd the original recipe out of the search.
                var proposal = selection.allowMissing() && checked == MAX_GRID_CHOICES - 1
                    ? allocation.encodedFallback() : allocation.next();
                if (proposal == null && bestProposal != null) proposal = allocation.improve(bestProposal);
                if (proposal == null) return true;
                if (proposal.missing() > bestMissing || proposal.missing() == bestMissing
                    && proposal.uncraftable() >= bestUncraftable) continue;
                var grid = proposal.slots();
                var bags = directGrid ? null : adapterBags(grid);
                var evaluation = directGrid ? evaluateGrid(grid, firstRejected == null) : evaluate(bags);
                checked++;
                if (evaluation.returned() == null) {
                    if (firstRejected == null) {
                        firstRejected = evaluation;
                        firstRejectedInputs = directGrid ? bags(grid) : bags;
                    }
                    continue;
                }
                best = evaluation;
                bestProposal = proposal;
                bestMissing = proposal.missing();
                bestUncraftable = proposal.uncraftable();
                bestInputs = directGrid ? bags(grid) : bags;
                if (checked == 1 && bestUncraftable == 0 || bestMissing == 0) {
                    if (directGrid && encodedSlots != null && !preferStockedGrid(grid, best)
                        && !((AECraftingPattern) pattern).hasFixedGridReturns(selection.choices())) {
                        preserveTools(proposal);
                    }
                    return true;
                }
            }
            return checked >= MAX_GRID_CHOICES;
        }

        // A tool consumed here can make the next craft impossible. Only probe one spare per
        // disappearing tool, retaining an improvement without restarting the grid search.
        private void preserveTools(CraftingGridStock.Proposal proposal) {
            var grid = proposal.slots();
            for (int i = 0; i < grid.length; i++) {
                if (!(grid[i].what() instanceof AEItemKey item)
                    || !item.getItem().isDamageable() && !item.hasTagCompound()) continue;
                if (best.returned().get(item) >= grid[i].amount()) continue;
                var spare = allocation.spare(grid, i, proposal);
                if (spare == null) continue;
                var changed = evaluateGrid(spare, false);
                if (changed.returned() != null && changed.reusable() > best.reusable()) {
                    best = changed;
                    bestInputs = bags(spare);
                    grid = spare;
                }
            }
        }
    }
}
