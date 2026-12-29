package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.AmountOverflowException;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.core.AELog;
import ae2.core.localization.PlayerMessages;
import ae2.crafting.inv.ChildCraftingSimulationState;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.util.CollectionLoops;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.ints.Int2ByteOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2LongMaps;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntHeapPriorityQueue;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Map;

final class CraftingPlanCompactor {

    private static final int MAX_STEPS = 1_000_000;
    private static final int MAX_REPLAY_ROUNDS = 100_000;
    private static final int MAX_ALLOCATION_ROUNDS = 4096;
    private static final int MAX_CHAIN = 1024;
    private static final int MAX_BORROWS = 4096;
    private static final int MAX_OUTPUT_STOCK_ATTEMPTS = 8;
    private static final int PAUSE_INTERVAL = 1024;
    private static final int UNKNOWN = -2;
    private static final Int2LongLinkedOpenHashMap[] NO_ALLOCATIONS = new Int2LongLinkedOpenHashMap[0];

    private final CraftingCalculation calculation;
    @Nullable
    private final World level;
    private final ObjectArrayList<Recipe> recipes = new ObjectArrayList<>();
    private final Object2IntOpenHashMap<AEKey> keyIndex = new Object2IntOpenHashMap<>();
    private final ObjectArrayList<AEKey> keys = new ObjectArrayList<>();
    private final ObjectArrayList<ObjectArrayList<Recipe>> producers = new ObjectArrayList<>();
    private final IntArrayList candidateBuffer = new IntArrayList();
    private final BitSet candidateKeys = new BitSet();
    private final Map<Object, IntArrayList> groups = new Object2ObjectOpenHashMap<>();
    private boolean flexible;
    private boolean planBalanced = true;
    private int unbalancedKey = -1;
    private long unbalancedAmount;
    private int steps;
    private long[] balance = new long[0];
    private long[] shortfall = new long[0];
    private int[] rank = new int[0];
    private long[] stock = new long[0];

    private CraftingPlanCompactor(CraftingCalculation calculation) {
        this.calculation = calculation;
        this.level = calculation.getLevel();
        this.keyIndex.defaultReturnValue(-1);
    }

    /**
     * Checks a plan of the legacy tree the way a crafting CPU runs it, and only when it cannot run, replaces it by the
     * fewest crafts that balance and run. The legacy tree may miscount a cycle spanning several patterns, or an input
     * that can take the requested output itself, and leave the CPU stuck on a craft whose inputs never come.
     */
    static CraftingPlan repair(CraftingPlan plan, CraftingCalculation calculation) throws InterruptedException {
        var repaired = repairContents(plan, calculation);
        if (!repaired.missingItems().isEmpty()) {
            var converted = CraftingStockConversion.tryPlan(repaired, calculation);
            if (converted != null) repaired = converted;
        }
        var minimized = removeReturnedShortages(repaired, calculation);
        return removeUnusedReturningStock(minimized, calculation);
    }

    private static CraftingPlan removeUnusedReturningStock(CraftingPlan plan, CraftingCalculation calculation)
        throws InterruptedException {
        var required = plan.requiredItems();
        // Once missing inputs arrive, substitutions can change. Keep the already staged stock in previews.
        if (plan.simulation() || required == null || plan.remainderAllocations().isEmpty()) return plan;
        var returnedGroups = new ObjectOpenHashSet<>();
        var returnedKeys = new ObjectOpenHashSet<AEKey>();
        for (var returns : plan.remainderAllocations().values()) {
            for (var key : returns.keySet()) {
                returnedGroups.add(key.getPrimaryKey());
                returnedKeys.add(key);
            }
        }
        var primaryOutputs = new ObjectOpenHashSet<AEKey>();
        for (var pattern : plan.patternTimes().keySet()) {
            for (var output : pattern.getOutputs()) primaryOutputs.add(output.what());
        }
        var used = KeyCounter.checked();
        boolean changed = false;
        for (var entry : plan.usedItems()) {
            var key = entry.getKey();
            long amount = entry.getLongValue();
            if (returnedGroups.contains(key.getPrimaryKey()) && !primaryOutputs.contains(key)) {
                long needed = Math.max(0, required.get(key) - plan.missingItems().get(key) - plan.emittedItems().get(key));
                // The successful replay already proved this allocation. Keep spare identical tools
                // rather than replaying the whole plan just to minimize the number taken from storage.
                // Still remove unused variants and account for tools that change damage or charge.
                boolean stockedTool = needed > 0 && returnedKeys.contains(key) && key instanceof AEItemKey item
                    && (item.getItem().isDamageable() || item.hasTagCompound()) && amount <= calculation.getNetworkAmount(key);
                if (needed < amount && !stockedTool) {
                    amount = needed;
                    changed = true;
                }
            }
            if (amount > 0) used.add(key, amount);
        }
        if (!changed) return plan;
        var trimmed = plan.withContents(used, plan.emittedItems(), plan.missingItems(), plan.patternTimes(), calculation);
        return CraftingCpuReplay.runs(trimmed, calculation) ? trimmed : plan;
    }

    private static CraftingPlan repairContents(CraftingPlan plan, CraftingCalculation calculation) throws InterruptedException {
        if (plan.patternTimes().isEmpty()) {
            // The request is never taken from storage, so without crafts only an emitter makes it, or it is missing
            var output = plan.finalOutput().what();
            long lacking = plan.finalOutput().amount() - plan.emittedItems().get(output)
                - plan.missingItems().get(output);
            return lacking <= 0 ? plan : withMissing(plan, output, lacking, calculation);
        }
        boolean craftableMissing = !plan.missingItems().isEmpty()
            && !calculation.getMissingProducers(plan.missingItems()).isEmpty();
        if (!plan.missingItems().isEmpty() && CollectionLoops.anyMatch(plan.patternTimes().keySet(), IAssemblerPattern.class::isInstance)) {
            // Discovery follows dependencies in tree order. The CPU can run a returning sibling before the
            // sibling that finally consumes its tool, so prove whether the discovered shortage is real.
            var supplied = plan.withContents(plan.usedItems(), plan.emittedItems(), KeyCounter.checked(), plan.patternTimes(), calculation);
            if (CraftingCpuReplay.runs(supplied, calculation)) return supplied;
        }
        if (!craftableMissing && CraftingCpuReplay.runs(plan, calculation)) {
            return plan;
        }
        AELog.crafting("Repairing a crafting plan for %s the crafting CPU could not run", plan.finalOutput());
        CraftingPlan compacted;
        try {
            compacted = compact(plan, calculation);
        } catch (AmountOverflowException overflow) {
            throw overflow;
        } catch (CraftingCalculationFailure | ArithmeticException unbalanced) {
            compacted = plan;
        }
        if (compacted != plan && CraftingCpuReplay.runs(compacted, calculation)) {
            return compacted;
        }
        try {
            var guarded = new CraftingPlanCompactor(calculation).repairInputChoices(plan);
            if (guarded != null) return guarded;
        } catch (AmountOverflowException overflow) {
            throw overflow;
        } catch (ArithmeticException overflow) {
            // A conservative bound may overflow even when a more specific allocation does not.
        }
        // Whatever the CPU would still lack is reported missing, rather than leaving it stuck on a craft
        var lacking = CraftingCpuReplay.lacking(compacted, calculation);
        if (lacking.isEmpty()) {
            return compacted;
        }
        var missing = KeyCounter.checked();
        missing.addAll(compacted.missingItems());
        missing.addAll(lacking);
        var result = compacted.withContents(compacted.usedItems(), compacted.emittedItems(), missing,
            compacted.patternTimes(), calculation);
        result.recordInputAllocations(compacted.inputAllocations());
        result.recordRemainderAllocations(compacted.remainderAllocations());
        result.recordDispatchOrder(compacted.dispatchOrder());
        return result;
    }

    private static CraftingPlan removeReturnedShortages(CraftingPlan plan, CraftingCalculation calculation)
        throws InterruptedException {
        if (plan.missingItems().isEmpty()) return plan;
        var returnedGroups = new ObjectOpenHashSet<>();
        for (var returns : plan.remainderAllocations().values()) {
            returns.forEach((key, amount) -> returnedGroups.add(key.getPrimaryKey()));
        }
        var candidates = new ObjectOpenHashSet<AEKey>();
        plan.missingItems().forEach((key, amount) -> {
            if (returnedGroups.contains(key.getPrimaryKey())) candidates.add(key);
        });
        // A sibling can also supply a declared alternative as a byproduct. Keep unrelated shortages
        // in place while replay proves how much of the encoded input is actually needed.
        for (var it = Object2LongMaps.fastIterator(plan.patternTimes()); it.hasNext(); ) {
            var outputs = it.next().getKey().getOutputs();
            for (int i = 1, size = outputs.size(); i < size; i++) returnedGroups.add(outputs.get(i).what().getPrimaryKey());
        }
        if (!returnedGroups.isEmpty()) {
            for (var it = Object2LongMaps.fastIterator(plan.patternTimes()); it.hasNext(); ) {
                if (!(it.next().getKey() instanceof IAssemblerPattern assembler) || !assembler.canSubstitute()) continue;
                for (var input : assembler.getInputs()) {
                    var options = input.possibleInputs();
                    if (options.length == 0 || plan.missingItems().get(options[0].what()) <= 0) continue;
                    for (var option : options) {
                        if (returnedGroups.contains(option.what().getPrimaryKey())) {
                            candidates.add(options[0].what());
                            break;
                        }
                    }
                }
            }
        }
        if (candidates.isEmpty()) return plan;
        var missing = KeyCounter.checked();
        missing.addAll(plan.missingItems());
        for (var key : candidates) missing.remove(key, missing.get(key));
        missing.removeZeros();
        var supplied = plan.withContents(plan.usedItems(), plan.emittedItems(), missing, plan.patternTimes(), calculation);
        if (CraftingCpuReplay.runs(supplied, calculation)) return supplied;
        // Some simultaneous seeds really are missing. Find their minimum without iterating over item counts.
        for (var key : candidates) {
            // The preceding replay already ruled out zero for a single missing key.
            long low = candidates.size() == 1 ? 1 : 0, high = plan.missingItems().get(key);
            while (low < high) {
                long middle = low + (high - low) / 2;
                missing = KeyCounter.checked();
                missing.addAll(plan.missingItems());
                missing.set(key, middle);
                missing.removeZeros();
                supplied = plan.withContents(plan.usedItems(), plan.emittedItems(), missing, plan.patternTimes(), calculation);
                if (CraftingCpuReplay.runs(supplied, calculation)) {
                    high = middle;
                    plan = supplied;
                } else low = middle + 1;
            }
        }
        return plan;
    }

    static CraftingPlan compact(CraftingPlan plan, CraftingCalculation calculation) throws InterruptedException {
        if (plan.patternTimes()
                .isEmpty()) {
            // The request is never taken from storage, so without crafts only an emitter makes it, or it is missing
            final AEKey output = plan.finalOutput()
                                     .what();
            final long lacking = plan.finalOutput()
                                     .amount()
                - plan.emittedItems()
                      .get(output)
                - plan.missingItems()
                      .get(output);
            return lacking <= 0 ? plan : withMissing(plan, output, lacking, calculation);
        }
        final CraftingPlanCompactor compactor = new CraftingPlanCompactor(calculation);
        try {
            final CraftingPlan compacted = compactor.run(plan);
            // Balanced as a whole, a catalyst the plan crafted looks like surplus, yet the first craft needs it
            if (!compactor.flexible && total(compacted.missingItems()) > total(plan.missingItems())
                && compactor.runsAsIs(plan)) {
                return plan;
            }
            return compacted;
        } catch (AmountOverflowException overflow) {
            throw overflow;
        } catch (ArithmeticException overflow) {
            // Raising crafts without limit overflows on a cycle that consumes more than it makes
            try {
                return compactor.repairAsIs(plan);
            } catch (AmountOverflowException materialOverflow) {
                throw materialOverflow;
            } catch (ArithmeticException again) {
                return compactor.keepOrFail(plan);
            }
        }
    }

    private static CraftingPlan withMissing(CraftingPlan plan, AEKey what, long amount,
                                            CraftingCalculation calculation) {
        final KeyCounter missing = KeyCounter.checked();
        missing.addAll(plan.missingItems());
        missing.add(what, amount);
        return plan.withContents(plan.usedItems(), plan.emittedItems(), missing, plan.patternTimes(), calculation);
    }

    private static long total(KeyCounter counter) {
        long total = 0;
        for (Object2LongMap.Entry<AEKey> entry : counter) {
            total = LongMath.saturatedAdd(total, entry.getLongValue());
        }
        return total;
    }

    private static void borrow(int key, long amount, long[] inventory, long[] borrowed) {
        inventory[key] = Math.addExact(inventory[key], amount);
        borrowed[key] = Math.addExact(borrowed[key], amount);
    }

    private static long ceilDiv(long dividend, long divisor) {
        final long quotient = dividend / divisor;
        return dividend % divisor == 0 ? quotient : quotient + 1;
    }

    /**
     * An allocation to one input variant is not a reservation on the CPU. In an acyclic plan, reserve the maximum
     * consumption of each available variant and propagate those demands once, from consumers to producers. This
     * may add crafts, but cannot leave a consumer short when another consumer chooses its ingredient. Cycles,
     * containers and competing producers still need the general solver.
     */
    private @Nullable CraftingPlan repairInputChoices(CraftingPlan plan) throws InterruptedException {
        if (!prepare(plan) || !this.flexible) return null;
        int finalKey = this.keyIndex.getInt(plan.finalOutput().what());
        if (finalKey < 0 || this.producers.get(finalKey).size() != 1) return null;
        this.stock = new long[this.keys.size()];
        for (int key = 0; key < this.stock.length; key++) {
            this.stock[key] = key == finalKey ? plan.usedItems().get(this.keys.get(key))
                : Math.max(plan.usedItems().get(this.keys.get(key)), this.calculation.getNetworkAmount(this.keys.get(key)));
        }
        var available = this.stock.clone();
        addAll(available, plan.emittedItems());
        int recipeCount = this.recipes.size();
        var inputs = new Int2LongLinkedOpenHashMap[recipeCount];
        var dependencies = new IntArrayList[recipeCount];
        var consumers = new int[recipeCount];
        Object[] recipes = this.recipes.elements();
        for (int r = 0; r < recipeCount; r++) {
            var recipe = (Recipe) recipes[r];
            this.calculation.handlePausing();
            if (PseudoPatternDetails.isPseudo(recipe.pattern)
                || recipe.pattern instanceof IAssemblerPattern assembler
                && (assembler.canSubstitute() || assembler.canSubstituteFluids())) return null;
            for (int i = 0; i < recipe.keys.length; i++) {
                if (recipe.in[i] > 0 && recipe.out[i] > 0) return null;
            }
            var bound = new Int2LongLinkedOpenHashMap();
            for (var input : recipe.pattern.getInputs()) {
                var possible = input.possibleInputs();
                var included = new IntOpenHashSet(possible.length);
                for (var variant : possible) {
                    if (input.getRemainingKey(variant.what()) != null) return null;
                    int key = this.keyIndex.getInt(variant.what());
                    // A variant absent from both stock and planned outputs can never steal another input.
                    if (possible.length == 1 || available[key] > 0 || !this.producers.get(key).isEmpty()
                        || plan.missingItems().get(variant.what()) > 0) {
                        included.add(key);
                    }
                }
                if (included.isEmpty()) included.add(this.keyIndex.getInt(possible[0].what()));
                long amount = Math.multiplyExact(possible[0].amount(), input.getMultiplier());
                for (int key : included) {
                    bound.put(key, Math.addExact(bound.get(key), amount));
                }
            }
            inputs[r] = bound;
            var before = new IntArrayList();
            var seen = new IntOpenHashSet(bound.size());
            for (var it = Int2LongMaps.fastIterator(bound); it.hasNext(); ) {
                int key = it.next().getIntKey();
                var makers = this.producers.get(key);
                if (makers.size() > 1) return null;
                if (!makers.isEmpty()) {
                    int producer = makers.getFirst().index;
                    if (seen.add(producer)) {
                        before.add(producer);
                        consumers[producer]++;
                    }
                }
            }
            dependencies[r] = before;
        }
        var order = new IntArrayList();
        for (int i = 0; i < consumers.length; i++) {
            if (consumers[i] == 0) order.add(i);
        }
        var demand = new long[this.keys.size()];
        var produced = new long[this.keys.size()];
        var times = new long[recipeCount];
        demand[finalKey] = plan.finalOutput().amount();
        for (int next = 0, orderCount = order.size(); next < orderCount; next++) {
            this.calculation.handlePausing();
            int index = order.getInt(next);
            var recipe = (Recipe) recipes[index];
            long crafts = recipe.limit;
            for (int i = 0; i < recipe.keys.length; i++) {
                int key = recipe.keys[i];
                if (recipe.out[i] > 0 && demand[key] > available[key]) {
                    crafts = Math.max(crafts, ceilDiv(demand[key] - available[key], recipe.out[i]));
                }
            }
            times[index] = crafts;
            for (int i = 0; i < recipe.keys.length; i++) {
                int key = recipe.keys[i];
                produced[key] = Math.addExact(produced[key], Math.multiplyExact(recipe.out[i], crafts));
            }
            for (var inputIterator = Int2LongMaps.fastIterator(inputs[index]); inputIterator.hasNext(); ) {
                var input = inputIterator.next();
                int key = input.getIntKey();
                demand[key] = Math.addExact(demand[key], Math.multiplyExact(input.getLongValue(), crafts));
            }
            var before = dependencies[index];
            int[] producers = before.elements();
            for (int i = 0, size = before.size(); i < size; i++) {
                int producer = producers[i];
                if (--consumers[producer] == 0) {
                    order.add(producer);
                    orderCount++;
                }
            }
        }
        if (order.size() != recipeCount) return null;
        var taken = new long[this.keys.size()];
        for (int key = 0; key < taken.length; key++) {
            taken[key] = Math.max(0, demand[key] - produced[key]);
        }
        var guarded = rebuild(plan, times, taken);
        // The bound includes mutually exclusive choices. The actual CPU order may need less stock than that bound.
        if (!guarded.missingItems().isEmpty()) {
            var supplied = guarded.withContents(guarded.usedItems(), guarded.emittedItems(), KeyCounter.checked(),
                guarded.patternTimes(), this.calculation);
            if (CraftingCpuReplay.runs(supplied, this.calculation)) return supplied;
        }
        return CraftingCpuReplay.runs(guarded, this.calculation) ? guarded : null;
    }

    /**
     * @return false when a pattern of the plan cannot be modelled, and the plan is kept as it is
     */
    private boolean prepare(CraftingPlan plan) {
        var included = new ObjectOpenHashSet<IPatternDetails>();
        for (var entryIterator = Object2LongMaps.fastIterator(plan.patternTimes()); entryIterator.hasNext(); ) {
            var entry = entryIterator.next();
            if (entry.getLongValue() <= 0) continue;
            final Recipe recipe = Recipe.of(entry.getKey(), entry.getLongValue(), this);
            if (recipe == null) {
                return false;
            }
            this.recipes.add(recipe);
            included.add(entry.getKey());
            this.flexible |= recipe.slots.length > 0;
        }
        // A returned byproduct may have been declared missing before its producer was ever scheduled.
        // Admit only direct producers of the reported shortages; do not expand the whole network recipe catalog.
        if (!plan.missingItems().isEmpty()) {
            ChildCraftingSimulationState candidates = null;
            for (var pattern : this.calculation.getMissingProducers(plan.missingItems())) {
                if (!included.add(pattern)) continue;
                if (included.size() > MAX_STEPS) return false;
                Recipe recipe;
                if (pattern instanceof IAssemblerPattern assembler
                    && calculation.assemblerSimulation(assembler).defaultRemainders() == null) {
                    // A declaration alone cannot supply a shortage. A rejected default grid may still
                    // have a valid substitute, but modelling its encoded slots would undo that choice.
                    if (!assembler.canSubstitute() && !assembler.canSubstituteFluids()
                        && !CollectionLoops.anyMatch(pattern.getInputs(), input -> input.possibleInputs().length > 1))
                        continue;
                    if (candidates == null) candidates = calculation.repairCandidates(plan);
                    var selected = calculation.assemblerSimulation(assembler).select(candidates, true);
                    if (selected == null) continue;
                    var inputs = new AEKey2LongMap.CheckedOpenHashMap();
                    var outputs = new AEKey2LongMap.CheckedOpenHashMap();
                    selected.consumed().forEach(inputs::addTo);
                    selected.output().forEach(outputs::addTo);
                    recipe = Recipe.register(pattern, 0, this, inputs, outputs, new Slot[0]);
                } else {
                    recipe = Recipe.of(pattern, 0, this);
                }
                if (recipe == null) return false;
                this.recipes.add(recipe);
                this.flexible |= recipe.slots.length > 0;
            }
        }
        return true;
    }

    private CraftingPlan run(CraftingPlan plan) throws InterruptedException {
        if (!prepare(plan)) {
            return plan;
        }
        final int finalKey = this.keyIndex.getInt(
            plan.finalOutput()
                .what());
        if (finalKey < 0) {
            return plan;
        }
        Object[] keys = this.keys.elements();
        for (int key = 0, keyLimit = this.producers.size(); key < keyLimit; key++) {
            var makers = this.producers.get(key);
            if (makers.size() < 2) continue;
            final AEKey what = (AEKey) keys[key];
            // A pattern made for the key comes before those that only make it on the side
            makers.sort((a, b) -> Boolean.compare(!a.makesFirst(what), !b.makesFirst(what)));
        }
        this.rank = rankFrom(finalKey);

        // Everything the network held, not just what the plan took: the legacy tree takes whole crafts of each
        // variant and may report items missing that a different split covers. The requested output itself is never
        // taken from storage, see CraftingTreeNode#isTopLevelRequestedOutput.
        this.stock = new long[this.keys.size()];
        addAll(this.stock, plan.usedItems());
        for (int key = 0; key < this.stock.length; key++) {
            if (key != finalKey) {
                this.stock[key] = Math.max(this.stock[key], this.calculation.getNetworkAmount((AEKey) keys[key]));
            }
        }
        final long[] available = this.stock.clone();
        addAll(available, plan.emittedItems());
        final long[] initial = available.clone();
        initial[finalKey] = Math.subtractExact(
            initial[finalKey],
            plan.finalOutput()
                .amount());

        final long[] limits = new long[this.recipes.size()];
        Object[] recipes = this.recipes.elements();
        for (int i = 0; i < limits.length; i++) {
            limits[i] = ((Recipe) recipes[i]).limit;
        }
        // Without variants a plan can be checked for balance as it is; with them, which variant each craft took is
        // not part of the plan
        if (!this.flexible) {
            final long[] planBalance = initial.clone();
            addAll(planBalance, plan.missingItems());
            for (int i = 0; i < limits.length; i++) {
                var recipe = (Recipe) recipes[i];
                recipe.apply(planBalance, recipe.limit);
            }
            for (int key = 0; key < planBalance.length; key++) {
                if (planBalance[key] < 0) {
                    this.planBalanced = false;
                    this.unbalancedKey = key;
                    this.unbalancedAmount = planBalance[key];
                    break;
                }
            }
        }

        long[] times = null;
        // The stored requested output may only serve crafts consuming it: as long as more of it is stored than the
        // crafts consume, the rest went to the request, so solve again with less of it
        for (int attempt = 0; attempt < MAX_OUTPUT_STOCK_ATTEMPTS; attempt++) {
            // Below the crafts of the plan first. They bound the crafts from what the plan took while the fill starts
            // from what the network held, and the legacy tree may miscount the pattern closing a cycle, so without
            // that bound next.
            times = fill(initial, limits);
            if (times == null) {
                final long[] unlimited = new long[limits.length];
                Arrays.fill(unlimited, Long.MAX_VALUE);
                times = fill(initial, unlimited);
            }
            if (times == null) break;
            final long consumed = consumedOf(finalKey, times);
            if (this.stock[finalKey] <= consumed) break;
            final long excess = this.stock[finalKey] - consumed;
            this.stock[finalKey] = consumed;
            available[finalKey] -= excess;
            initial[finalKey] -= excess;
        }
        if (times == null) {
            return repairAsIs(plan);
        }

        // What nothing could make is missing, and the replay starts with it like the CPU does in missing mode. Even
        // crafts that are already the fewest are replayed: a catalyst nothing holds balances out, yet the first craft
        // needs one.
        final long[] grownSupply = Arrays.copyOf(available, this.keys.size());
        for (int key = 0; key < grownSupply.length; key++) {
            grownSupply[key] = Math.addExact(grownSupply[key], this.shortfall[key]);
        }
        if (!this.flexible) {
            // Running one recipe to exhaustion can consume the seeds its siblings need to return its inputs.
            // First try the balanced counts in CPU order, which interleaves mutually growing recipes.
            var balanced = rebuild(plan, times, grownSupply);
            var required = CraftingCpuReplay.requiredStock(balanced, this.calculation);
            if (required != null) {
                var taken = new long[grownSupply.length];
                addAll(taken, required);
                var trimmed = rebuild(plan, times, taken);
                return CraftingCpuReplay.runs(trimmed, this.calculation) ? trimmed : balanced;
            }
        }
        final long[] demand = new long[this.keys.size()];
        demand[finalKey] = plan.finalOutput()
                               .amount();
        final long[] borrowed = new long[grownSupply.length];
        if (replay(times, grownSupply, demand, borrowed) == null) {
            return repairAsIs(plan);
        }
        // Seeds the replay had to borrow are there from the start, like the missing items the CPU is given
        for (int key = 0; key < grownSupply.length; key++) {
            grownSupply[key] = Math.addExact(grownSupply[key], borrowed[key]);
        }
        final long[] lowest = replay(times, grownSupply, demand);
        if (lowest == null) {
            return repairAsIs(plan);
        }
        long[] taken = new long[grownSupply.length];
        for (int key = 0; key < grownSupply.length; key++) {
            taken[key] = grownSupply[key] - lowest[key];
        }
        if (replay(times, taken, demand) == null) {
            // Another order may need more than the first replay borrowed, keep the original amounts
            taken = grownSupply;
        }
        return rebuild(plan, times, taken);
    }

    private long consumedOf(int key, long[] times) {
        long consumed = 0;
        Object[] recipes = this.recipes.elements();
        for (int r = 0; r < times.length; r++) {
            var recipe = (Recipe) recipes[r];
            for (int i = 0; i < recipe.keys.length; i++) {
                if (recipe.keys[i] == key && recipe.in[i] > 0) {
                    consumed = Math.addExact(consumed, Math.multiplyExact(recipe.in[i], times[recipe.index]));
                }
            }
            for (Slot slot : recipe.slots) {
                consumed = Math.addExact(consumed, Math.multiplyExact(slot.amount, slot.allocation.get(key)));
            }
        }
        return consumed;
    }

    private CraftingPlan repairAsIs(CraftingPlan plan) throws InterruptedException {
        final int finalKey = this.keyIndex.getInt(
            plan.finalOutput()
                .what());
        if (finalKey < 0 || this.recipes.isEmpty()) {
            return keepOrFail(plan);
        }
        final long[] times = new long[this.recipes.size()];
        Object[] recipes = this.recipes.elements();
        for (int r = 0; r < times.length; r++) {
            var recipe = (Recipe) recipes[r];
            times[r] = recipe.limit;
            for (Slot slot : recipe.slots) {
                slot.allocation.clear();
            }
        }
        // The plan takes what it listed, nothing else
        this.stock = new long[this.keys.size()];
        addAll(this.stock, plan.usedItems());
        final long[] supply = this.stock.clone();
        addAll(supply, plan.emittedItems());
        addAll(supply, plan.missingItems());
        final long[] demand = new long[this.keys.size()];
        demand[finalKey] = plan.finalOutput()
                               .amount();
        final long[] borrowed = new long[this.keys.size()];
        if (replayGreedy(times, supply, demand, borrowed, finalKey) != Replay.DONE) {
            return keepOrFail(plan);
        }
        final long[] taken = Arrays.copyOf(supply, this.keys.size());
        for (int key = 0; key < taken.length; key++) {
            taken[key] = Math.addExact(taken[key], key < borrowed.length ? borrowed[key] : 0);
        }
        return rebuild(plan, times, taken);
    }

    // Whether every craft of the plan runs, in some order, from what the plan lists alone
    private boolean runsAsIs(CraftingPlan plan) throws InterruptedException {
        final int finalKey = this.keyIndex.getInt(
            plan.finalOutput()
                .what());
        if (finalKey < 0) {
            return false;
        }
        final long[] times = new long[this.recipes.size()];
        Object[] recipes = this.recipes.elements();
        for (int r = 0; r < times.length; r++) {
            times[r] = ((Recipe) recipes[r]).limit;
        }
        this.stock = new long[this.keys.size()];
        addAll(this.stock, plan.usedItems());
        final long[] supply = this.stock.clone();
        addAll(supply, plan.emittedItems());
        addAll(supply, plan.missingItems());
        final long[] demand = new long[this.keys.size()];
        demand[finalKey] = plan.finalOutput()
                               .amount();
        final long[] borrowed = new long[this.keys.size()];
        if (replayGreedy(times, supply, demand, borrowed, finalKey) != Replay.DONE) {
            return false;
        }
        for (long amount : borrowed) {
            if (amount > 0) {
                return false;
            }
        }
        return true;
    }

    private Replay replayGreedy(long[] times, long[] supply, long[] demand, long[] borrowed, int avoided)
        throws InterruptedException {
        this.steps = 0;
        final long[] inventory = Arrays.copyOf(supply, this.keys.size());
        final long[] lowest = inventory.clone();
        final long[] left = times.clone();
        long remaining = 0;
        for (long value : left) {
            remaining = Math.addExact(remaining, value);
        }
        final Batch batch = new Batch();
        Object[] recipes = this.recipes.elements();
        int rounds = 0;
        int borrows = 0;
        while (remaining > 0) {
            if (++rounds > MAX_REPLAY_ROUNDS) return Replay.LIMIT;
            boolean progress = false;
            for (int r = 0; r < left.length; r++) {
                var recipe = (Recipe) recipes[r];
                while (left[recipe.index] > 0) {
                    final long crafts = recipe.slots.length == 0 ? recipe.runnable(inventory, left[recipe.index])
                        : prepareGreedyBatch(recipe, inventory, left[recipe.index], batch, avoided);
                    if (crafts <= 0) break;
                    if (recipe.slots.length == 0) {
                        recipe.run(inventory, lowest, crafts);
                    } else {
                        batch.run(inventory, lowest, crafts);
                        for (int s = 0; s < recipe.slots.length; s++) {
                            recipe.slots[s].allocation.addTo(batch.variants[s], crafts);
                        }
                    }
                    left[recipe.index] -= crafts;
                    remaining -= crafts;
                    progress = true;
                    if (!step()) return Replay.LIMIT;
                }
            }
            if (!progress) {
                if (++borrows > MAX_BORROWS) return Replay.LIMIT;
                if (!borrowGreedy(left, inventory, borrowed)) return Replay.SHORT;
            }
        }
        // Every craft ran and the request is still not covered: the rest of it is missing, as the legacy tree reports
        // a request it cannot make
        for (int key = 0; key < demand.length; key++) {
            if (inventory[key] < demand[key]) {
                borrow(key, demand[key] - inventory[key], inventory, borrowed);
            }
        }
        return Replay.DONE;
    }

    private long prepareGreedyBatch(Recipe recipe, long[] inventory, long wanted, Batch batch, int avoided) {
        batch.reset(recipe);
        for (int s = 0; s < recipe.slots.length; s++) {
            final Slot slot = recipe.slots[s];
            int chosen = -1;
            final IntArrayList candidates = candidates(slot);
            if (candidates.rem(avoided)) candidates.add(avoided);
            for (int i = 0, iLimit = candidates.size(); i < iLimit; i++) {
                final int variant = candidates.getInt(i);
                if (variant < inventory.length && inventory[variant] >= slot.amount + batch.inputOf(variant)
                    && (!slot.dynamic || valid(slot, variant))) {
                    chosen = variant;
                    break;
                }
            }
            if (chosen < 0) return 0;
            batch.variants[s] = chosen;
            batch.add(chosen, slot.amount, 0);
            final int remaining = remaining(slot, chosen);
            if (remaining >= 0 && remaining < inventory.length) {
                batch.add(remaining, 0, slot.amount);
            }
        }
        return batch.runnable(inventory, wanted);
    }

    private boolean borrowGreedy(long[] left, long[] inventory, long[] borrowed) {
        Object[] recipes = this.recipes.elements();
        for (int r = 0; r < left.length; r++) {
            if (left[r] <= 0) continue;
            var recipe = (Recipe) recipes[r];
            boolean any = false;
            for (int i = 0; i < recipe.keys.length; i++) {
                final long lacking = recipe.in[i] - inventory[recipe.keys[i]];
                if (lacking > 0) {
                    borrow(recipe.keys[i], lacking, inventory, borrowed);
                    any = true;
                }
            }
            for (Slot slot : recipe.slots) {
                boolean covered = false;
                for (int variant : slot.fixed) {
                    if (inventory[variant] >= slot.amount && valid(slot, variant)) {
                        covered = true;
                        break;
                    }
                }
                if (!covered) {
                    borrow(slot.fixed[0], slot.amount - inventory[slot.fixed[0]], inventory, borrowed);
                    any = true;
                }
            }
            if (any) return true;
        }
        return false;
    }

    private CraftingPlan keepOrFail(CraftingPlan plan) {
        if (this.planBalanced) {
            return plan;
        }
        AELog.info("Refusing an unbalanced crafting plan for %s", plan.finalOutput());
        throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingPlanUnbalanced,
            plan.finalOutput().what().getDisplayName().createCopy(), Long.toString(plan.finalOutput().amount()),
            this.keys.get(this.unbalancedKey).getDisplayName().createCopy(),
            BigInteger.valueOf(this.unbalancedAmount).negate().toString());
    }

    private void addAll(long[] target, KeyCounter counter) {
        counter.forEach((entryKey, entryAmount) -> {
            final int key = this.keyIndex.getInt(entryKey);
            if (key >= 0 && entryAmount > 0) {
                target[key] = Math.addExact(target[key], entryAmount);
            }
        });
    }

    private int indexOf(AEKey key) {
        int index = this.keyIndex.getInt(key);
        if (index < 0) {
            index = this.keys.size();
            this.keyIndex.put(key, index);
            this.keys.add(key);
            this.producers.add(new ObjectArrayList<>(1));
            this.groups.computeIfAbsent(key.getPrimaryKey(), k -> new IntArrayList(1))
                       .add(index);
            if (this.balance.length <= index) {
                this.balance = Arrays.copyOf(this.balance, Math.max(16, this.balance.length * 2));
                this.shortfall = Arrays.copyOf(this.shortfall, this.balance.length);
            }
        }
        return index;
    }

    private long[] fill(long[] initial, long[] limits) throws InterruptedException {
        this.steps = 0;
        System.arraycopy(initial, 0, this.balance, 0, initial.length);
        Arrays.fill(this.balance, initial.length, this.balance.length, 0);
        Arrays.fill(this.shortfall, 0);
        Object[] recipes = this.recipes.elements();
        for (int r = 0; r < limits.length; r++) {
            var recipe = (Recipe) recipes[r];
            for (Slot slot : recipe.slots) {
                slot.allocation.clear();
                slot.pending = 0;
            }
        }
        final ObjectArrayList<Slot> pending = new ObjectArrayList<>();
        final long[] times = new long[limits.length];
        // Keys closer to the requested output first, so a key is only raised once all of its consumers were, with
        // the whole shortfall known: raising it in pieces would round up every piece. Byproducts of crafts raised
        // later may still cover a key raised before, which the trim afterwards takes back.
        final IntHeapPriorityQueue queue = new IntHeapPriorityQueue((a, b) -> Integer.compare(rankOf(a), rankOf(b)));
        final BitSet queued = new BitSet();
        final IntArrayList touched = new IntArrayList();
        for (int key = 0; key < initial.length; key++) {
            if (initial[key] < 0) {
                queue.enqueue(key);
                queued.set(key);
            }
        }
        while (true) {
            if (queue.isEmpty()) {
                if (pending.isEmpty()) break;
                // Inputs with variants are given their variants once nothing else is short, all at once and those
                // taking the most per craft first, like packing the largest items first: given one at a time, an
                // early one may break up the variant a later one needed whole
                int pendingCount = pending.size();
                if (pendingCount > 1) pending.sort((a, b) -> Long.compare(b.amount, a.amount));
                touched.clear();
                Object[] slots = pending.elements();
                for (int s = 0; s < pendingCount; s++) {
                    var slot = (Slot) slots[s];
                    final long crafts = slot.pending;
                    slot.pending = 0;
                    if (!allocate(slot, crafts, touched)) return null;
                }
                pending.clear();
                for (int i = 0, iLimit = touched.size(); i < iLimit; i++) {
                    final int other = touched.getInt(i);
                    if (this.balance[other] < 0 && !queued.get(other)) {
                        queue.enqueue(other);
                        queued.set(other);
                    }
                }
                continue;
            }
            final int key = queue.dequeueInt();
            queued.clear(key);

            var makers = this.producers.get(key);
            Object[] producers = makers.elements();
            int producerCount = makers.size();
            for (int p = 0; p < producerCount && this.balance[key] < 0; p++) {
                var recipe = (Recipe) producers[p];
                final long room = limits[recipe.index] - times[recipe.index];
                if (room <= 0) continue;
                final long net = recipe.net(key);
                if (net <= 0) continue;
                final long crafts = Math.min(room, ceilDiv(-this.balance[key], net));
                times[recipe.index] += crafts;
                recipe.apply(this.balance, crafts);
                for (Slot slot : recipe.slots) {
                    if (slot.pending == 0) pending.add(slot);
                    slot.pending = Math.addExact(slot.pending, crafts);
                }
                for (int other : recipe.keys) {
                    if (this.balance[other] < 0 && !queued.get(other)) {
                        queue.enqueue(other);
                        queued.set(other);
                    }
                }
                if (!step()) return null;
            }
            if (this.balance[key] < 0) {
                if (producerCount != 0) return null;
                // Nothing in the plan makes it, so the rest is missing
                this.shortfall[key] = Math.subtractExact(this.shortfall[key], this.balance[key]);
                this.balance[key] = 0;
            }
        }
        trim(times);
        return times;
    }

    private void trim(long[] times) throws InterruptedException {
        final ObjectArrayList<Recipe> order = this.recipes.clone();
        order.sort((a, b) -> Integer.compare(rankOf(a.firstOutput()), rankOf(b.firstOutput())));
        Object[] recipes = order.elements();
        int count = order.size();
        boolean changed = true;
        for (int pass = 0; changed && pass < 64; pass++) {
            changed = false;
            for (int iRecipe = 0; iRecipe < count; iRecipe++) {
                var recipe = (Recipe) recipes[iRecipe];
                if (recipe.slots.length > 0 || times[recipe.index] <= 0) continue;
                long removable = times[recipe.index];
                for (int i = 0; i < recipe.keys.length && removable > 0; i++) {
                    final long net = recipe.out[i] - recipe.in[i];
                    if (net > 0) {
                        removable = Math.min(removable, Math.max(0, this.balance[recipe.keys[i]]) / net);
                    }
                }
                if (removable > 0) {
                    times[recipe.index] -= removable;
                    recipe.apply(this.balance, -removable);
                    changed = true;
                }
                if (!step()) return;
            }
        }
    }

    private int rankOf(int key) {
        return key < this.rank.length ? this.rank[key] : Integer.MAX_VALUE;
    }

    private int[] rankFrom(int root) {
        final int[] result = new int[this.keys.size()];
        Arrays.fill(result, Integer.MAX_VALUE);
        final BitSet visited = new BitSet();
        final IntArrayList stack = new IntArrayList();
        stack.add(root);
        int count = 0;
        while (!stack.isEmpty()) {
            int key = stack.popInt();
            if (key < 0) {
                result[~key] = count++;
                continue;
            }
            if (visited.get(key)) continue;
            visited.set(key);
            // Push an exit marker and the inputs in reverse so DFS keeps the original producer and slot order.
            // Rebuilding the complete input list after every child made wide recipes quadratic.
            stack.add(~key);
            var makers = this.producers.get(key);
            Object[] producers = makers.elements();
            for (int p = makers.size() - 1; p >= 0; p--) {
                var recipe = (Recipe) producers[p];
                for (int s = recipe.slots.length - 1; s >= 0; s--) {
                    int[] variants = recipe.slots[s].fixed;
                    for (int v = variants.length - 1; v >= 0; v--) stack.add(variants[v]);
                }
                for (int i = recipe.keys.length - 1; i >= 0; i--) {
                    if (recipe.in[i] > 0) stack.add(recipe.keys[i]);
                }
            }
        }
        for (int i = 0; i < result.length; i++) {
            if (result[i] != Integer.MAX_VALUE) result[i] = count - 1 - result[i];
        }
        return result;
    }

    private boolean allocate(Slot slot, long crafts, IntArrayList touched) throws InterruptedException {
        long rest = crafts;
        boolean freshTaken = false;
        for (int round = 0; rest > 0 && round < MAX_ALLOCATION_ROUNDS; round++) {
            boolean progress = false;
            final IntArrayList candidates = candidates(slot);
            // The largest leftovers first: taking whole crafts from small ones leaves remainders no craft can use
            candidates.sort((a, b) -> Long.compare(this.balance[b], this.balance[a]));
            for (int i = 0, iLimit = candidates.size(); i < iLimit && rest > 0; i++) {
                final int variant = candidates.getInt(i);
                final long available = this.balance[variant];
                if (available < slot.amount || slot.dynamic && !valid(slot, variant)) continue;
                final long taken = remaining(slot, variant) == variant ? rest : Math.min(rest, available / slot.amount);
                take(slot, variant, taken, touched);
                rest -= taken;
                progress = true;
            }
            if (!progress) {
                if (freshTaken) break;
                // A tool that wears down serves several crafts, each turning it into the next variant of its chain:
                // only as many fresh ones as needed, the rounds after this one use them up
                final int fresh = defaultVariant(slot);
                final long uses = chainLength(slot, fresh);
                if (uses <= 1) break;
                final long freshCrafts = Math.min(rest, ceilDiv(rest, uses));
                take(slot, fresh, freshCrafts, touched);
                rest -= freshCrafts;
                freshTaken = true;
            }
            if (!step()) return false;
        }
        if (rest > 0) {
            take(slot, defaultVariant(slot), rest, touched);
        }
        return true;
    }

    private long chainLength(Slot slot, int variant) {
        long uses = 1;
        int current = variant;
        final BitSet seen = new BitSet();
        seen.set(current);
        while (uses < MAX_CHAIN) {
            final int next = remaining(slot, current);
            if (next < 0 || next == current || seen.get(next) || !valid(slot, next)) break;
            seen.set(next);
            current = next;
            uses++;
        }
        return uses;
    }

    private void take(Slot slot, int variant, long crafts, IntArrayList touched) {
        slot.allocation.addTo(variant, crafts);
        final long amount = Math.multiplyExact(slot.amount, crafts);
        final int remaining = remaining(slot, variant);
        if (remaining == variant) return;
        this.balance[variant] = Math.subtractExact(this.balance[variant], amount);
        touched.add(variant);
        if (remaining >= 0) {
            this.balance[remaining] = Math.addExact(this.balance[remaining], amount);
            touched.add(remaining);
        }
    }

    private int defaultVariant(Slot slot) {
        for (int variant : slot.fixed) {
            if (!this.producers.get(variant)
                               .isEmpty() && valid(slot, variant)) {
                return variant;
            }
        }
        return slot.fixed[0];
    }

    private IntArrayList candidates(Slot slot) {
        // Validate on consumption: checking absent variants can run recipe callbacks, and a previous
        // choice can supply a new remainder before this round reaches its slot.
        final IntArrayList result = this.candidateBuffer;
        result.clear();
        if (!slot.dynamic) {
            result.addElements(0, slot.fixed);
            return result;
        }
        this.candidateKeys.clear();
        for (int variant : slot.fixed) {
            this.candidateKeys.set(variant);
            result.add(variant);
        }
        for (Object group : slot.groupKeys) {
            final IntArrayList members = this.groups.get(group);
            int[] variants = members.elements();
            for (int i = 0, iLimit = members.size(); i < iLimit; i++) {
                final int variant = variants[i];
                if (this.candidateKeys.get(variant)) continue;
                this.candidateKeys.set(variant);
                result.add(variant);
            }
        }
        return result;
    }

    private boolean valid(Slot slot, int variant) {
        byte cached = slot.valid.get(variant);
        if (cached != 0) return cached > 0;
        final boolean valid = !slot.dynamic && slot.isFixed(variant)
            || slot.input.isValid(this.keys.get(variant), this.level);
        slot.valid.put(variant, (byte) (valid ? 1 : -1));
        return valid;
    }

    private int remaining(Slot slot, int variant) {
        int remaining = slot.remaining.get(variant);
        if (remaining == UNKNOWN) {
            final AEKey container = slot.input.getRemainingKey(this.keys.get(variant));
            remaining = container == null ? -1 : indexOf(container);
            slot.remaining.put(variant, remaining);
        }
        return remaining;
    }

    private long[] replay(long[] times, long[] supply, long[] demand) throws InterruptedException {
        return replay(times, supply, demand, null);
    }

    private long[] replay(long[] times, long[] supply, long[] demand, long[] borrowed)
        throws InterruptedException {
        this.steps = 0;
        final long[] inventory = supply.clone();
        final long[] lowest = supply.clone();
        int borrows = 0;
        final long[] left = times.clone();
        var byPattern = new Object2ObjectOpenHashMap<IPatternDetails, Recipe>();
        Object[] recipes = this.recipes.elements();
        for (int r = 0; r < left.length; r++) {
            var recipe = (Recipe) recipes[r];
            byPattern.put(recipe.pattern, recipe);
        }
        var seeds = new CraftingSeedReservations(byPattern.keySet(), pattern -> left[byPattern.get(pattern).index]);
        var reserved = new long[inventory.length];
        var masked = new IntArrayList();
        final var allocations = new Int2LongLinkedOpenHashMap[left.length][];
        long remaining = 0;
        for (int r = 0; r < left.length; r++) {
            var recipe = (Recipe) recipes[r];
            remaining = Math.addExact(remaining, left[recipe.index]);
            if (recipe.slots.length == 0) {
                allocations[r] = NO_ALLOCATIONS;
                continue;
            }
            final Int2LongLinkedOpenHashMap[] copies = new Int2LongLinkedOpenHashMap[recipe.slots.length];
            for (int s = 0; s < copies.length; s++) {
                copies[s] = new Int2LongLinkedOpenHashMap(recipe.slots[s].allocation);
            }
            allocations[r] = copies;
        }
        final Batch batch = new Batch();
        int rounds = 0;
        while (remaining > 0) {
            if (++rounds > MAX_REPLAY_ROUNDS) return null;
            boolean progress = false;
            for (int r = 0; r < left.length; r++) {
                if (left[r] == 0) continue;
                var recipe = (Recipe) recipes[r];
                final Int2LongLinkedOpenHashMap[] allocation = allocations[r];
                while (left[recipe.index] > 0) {
                    // Hide only this recipe's protected inputs, using reusable scratch space rather than copying
                    // the entire inventory for every recipe/pass. Restore before recording actual consumption.
                    for (int key : recipe.keys) maskSeed(recipe, key, seeds, inventory, reserved, masked);
                    for (var slot : allocation) {
                        for (var it = Int2LongMaps.fastIterator(slot); it.hasNext(); ) {
                            maskSeed(recipe, it.next().getIntKey(), seeds, inventory, reserved, masked);
                        }
                    }
                    final long crafts = recipe.slots.length == 0 ? recipe.runnable(inventory, left[recipe.index])
                        : prepareBatch(recipe, allocation, inventory, left[recipe.index], batch);
                    int[] maskedKeys = masked.elements();
                    for (int i = 0, size = masked.size(); i < size; i++) {
                        int key = maskedKeys[i];
                        inventory[key] += reserved[key];
                        reserved[key] = 0;
                    }
                    masked.clear();
                    if (crafts <= 0) break;
                    if (recipe.slots.length == 0) {
                        recipe.run(inventory, lowest, crafts);
                    } else {
                        batch.run(inventory, lowest, crafts);
                        for (int s = 0; s < recipe.slots.length; s++) {
                            allocation[s].addTo(batch.variants[s], -crafts);
                        }
                    }
                    left[recipe.index] -= crafts;
                    remaining -= crafts;
                    progress = true;
                    if (!step()) return null;
                }
            }
            if (!progress) {
                if (borrowed == null || ++borrows > MAX_BORROWS || !borrowFor(allocations, left, inventory, borrowed)) {
                    return null;
                }
            }
        }
        for (int key = 0; key < demand.length; key++) {
            if (inventory[key] < demand[key]) return null;
        }
        return lowest;
    }

    private void maskSeed(Recipe recipe, int key, CraftingSeedReservations seeds, long[] inventory,
                          long[] reserved, IntArrayList masked) {
        if (reserved[key] != 0) return;
        long amount = seeds.reserved(recipe.pattern, this.keys.get(key));
        if (amount > 0) {
            reserved[key] = amount;
            inventory[key] -= amount;
            masked.add(key);
        }
    }

    private boolean borrowFor(Int2LongLinkedOpenHashMap[][] allocations, long[] left, long[] inventory,
                              long[] borrowed) {
        Object[] recipes = this.recipes.elements();
        for (int r = 0; r < left.length; r++) {
            if (left[r] <= 0) continue;
            var recipe = (Recipe) recipes[r];
            boolean any = false;
            for (int i = 0; i < recipe.keys.length; i++) {
                final long lacking = recipe.in[i] - inventory[recipe.keys[i]];
                if (lacking > 0) {
                    borrow(recipe.keys[i], lacking, inventory, borrowed);
                    any = true;
                }
            }
            final Int2LongLinkedOpenHashMap[] allocation = allocations[r];
            for (int s = 0; s < recipe.slots.length; s++) {
                final Slot slot = recipe.slots[s];
                for (var entryIterator = Int2LongMaps.fastIterator(allocation[s]); entryIterator.hasNext(); ) {
                    var entry = entryIterator.next();
                    if (entry.getLongValue() <= 0) continue;
                    final long lacking = slot.amount - inventory[entry.getIntKey()];
                    if (lacking > 0) {
                        borrow(entry.getIntKey(), lacking, inventory, borrowed);
                        any = true;
                    }
                    break;
                }
            }
            if (any) return true;
        }
        return false;
    }

    private long prepareBatch(Recipe recipe, Int2LongLinkedOpenHashMap[] allocation, long[] inventory, long wanted,
                              Batch batch) {
        batch.reset(recipe);
        long crafts = wanted;
        for (int s = 0; s < recipe.slots.length; s++) {
            final Slot slot = recipe.slots[s];
            int chosen = -1;
            for (var entryIterator = Int2LongMaps.fastIterator(allocation[s]); entryIterator.hasNext(); ) {
                var entry = entryIterator.next();
                if (entry.getLongValue() > 0 && inventory[entry.getIntKey()] >= slot.amount) {
                    chosen = entry.getIntKey();
                    crafts = Math.min(crafts, entry.getLongValue());
                    break;
                }
            }
            if (chosen < 0) return 0;
            batch.variants[s] = chosen;
            batch.add(chosen, slot.amount, 0);
            final int remaining = remaining(slot, chosen);
            if (remaining >= 0) {
                batch.add(remaining, 0, slot.amount);
            }
        }
        return batch.runnable(inventory, crafts);
    }

    private boolean step() throws InterruptedException {
        if (++this.steps % PAUSE_INTERVAL == 0) {
            this.calculation.handlePausing();
        }
        return this.steps <= MAX_STEPS;
    }

    private CraftingPlan rebuild(CraftingPlan plan, long[] times, long[] taken) {
        final Object2LongLinkedOpenHashMap<IPatternDetails> patternTimes = new Object2LongLinkedOpenHashMap<>();
        Object[] recipes = this.recipes.elements();
        for (int r = 0; r < times.length; r++) {
            if (times[r] > 0) {
                patternTimes.put(((Recipe) recipes[r]).pattern, times[r]);
            }
        }
        // Take from the network first, then from emitters, and only the rest is missing
        final long[] left = taken.clone();
        final KeyCounter used = KeyCounter.checked();
        for (int key = 0; key < left.length; key++) {
            final long amount = Math.min(left[key], key < this.stock.length ? this.stock[key] : 0);
            if (amount > 0) {
                used.add(this.keys.get(key), amount);
                left[key] -= amount;
            }
        }
        plan.usedItems().forEach((entryKey, entryAmount) -> {
            if (this.keyIndex.getInt(entryKey) < 0) {
                // No craft touches it, so the replay knows nothing about it
                used.add(entryKey, entryAmount);
            }
        });
        final KeyCounter emitted = take(plan.emittedItems(), left);
        final KeyCounter missing = KeyCounter.checked();
        plan.missingItems().forEach((entryKey, entryAmount) -> {
            if (this.keyIndex.getInt(entryKey) < 0) {
                missing.add(entryKey, entryAmount);
            }
        });
        for (int key = 0; key < left.length; key++) {
            if (left[key] > 0) {
                missing.add(this.keys.get(key), left[key]);
            }
        }
        return plan.withContents(used, emitted, missing, patternTimes, this.calculation);
    }

    private KeyCounter take(KeyCounter source, long[] left) {
        final KeyCounter result = KeyCounter.checked();
        source.forEach((entryKey, entryAmount) -> {
            final int key = this.keyIndex.getInt(entryKey);
            if (key < 0 || key >= left.length) {
                // No craft touches it, so the replay knows nothing about it
                result.add(entryKey, entryAmount);
                return;
            }
            final long amount = Math.min(entryAmount, left[key]);
            if (amount > 0) {
                result.add(entryKey, amount);
                left[key] -= amount;
            }
        });
        return result;
    }

    private enum Replay {
        DONE,
        SHORT,
        LIMIT
    }

    private static final class Slot {

        private final IPatternDetails.IInput input;
        private final long amount;
        private final int[] fixed;
        private final boolean dynamic;
        private final Object[] groupKeys;
        private final Int2IntOpenHashMap remaining = new Int2IntOpenHashMap();
        private final Int2ByteOpenHashMap valid = new Int2ByteOpenHashMap();
        private final Int2LongLinkedOpenHashMap allocation = new Int2LongLinkedOpenHashMap();
        private long pending;

        private Slot(IPatternDetails.IInput input, long amount, int[] fixed, boolean dynamic, Object[] groupKeys) {
            this.input = input;
            this.amount = amount;
            this.fixed = fixed;
            this.dynamic = dynamic;
            this.groupKeys = groupKeys;
            this.remaining.defaultReturnValue(UNKNOWN);
        }

        boolean isFixed(int variant) {
            for (int key : this.fixed) {
                if (key == variant) return true;
            }
            return false;
        }
    }

    private static final class Batch {

        private int[] keys = new int[8];
        private long[] in = new long[8];
        private long[] out = new long[8];
        private int size;
        private int[] variants = new int[0];

        void reset(Recipe recipe) {
            // Recipe.of already merged equal keys. Appending each entry separately scanned every prefix again.
            this.size = recipe.keys.length;
            if (this.keys.length < this.size) {
                this.keys = new int[this.size];
                this.in = new long[this.size];
                this.out = new long[this.size];
            }
            System.arraycopy(recipe.keys, 0, this.keys, 0, this.size);
            System.arraycopy(recipe.in, 0, this.in, 0, this.size);
            System.arraycopy(recipe.out, 0, this.out, 0, this.size);
            if (this.variants.length < recipe.slots.length) {
                this.variants = new int[recipe.slots.length];
            }
        }

        void add(int key, long in, long out) {
            for (int i = 0; i < this.size; i++) {
                if (this.keys[i] == key) {
                    this.in[i] = Math.addExact(this.in[i], in);
                    this.out[i] = Math.addExact(this.out[i], out);
                    return;
                }
            }
            if (this.size == this.keys.length) {
                this.keys = Arrays.copyOf(this.keys, this.size * 2);
                this.in = Arrays.copyOf(this.in, this.size * 2);
                this.out = Arrays.copyOf(this.out, this.size * 2);
            }
            this.keys[this.size] = key;
            this.in[this.size] = in;
            this.out[this.size] = out;
            this.size++;
        }

        long inputOf(int key) {
            for (int i = 0; i < this.size; i++) {
                if (this.keys[i] == key) return this.in[i];
            }
            return 0;
        }

        long runnable(long[] inventory, long wanted) {
            return Recipe.runnable(this.keys, this.in, this.out, this.size, inventory, wanted);
        }

        void run(long[] inventory, long[] lowest, long crafts) {
            Recipe.run(this.keys, this.in, this.out, this.size, inventory, lowest, crafts);
        }
    }

    private record Recipe(IPatternDetails pattern, int index, long limit, int[] keys, long[] in, long[] out,
                          Slot[] slots) {

        @Nullable
        static Recipe of(IPatternDetails pattern, long limit, CraftingPlanCompactor compactor) {
            final boolean substitutes = PseudoPatternDetails.unwrap(pattern) instanceof IAssemblerPattern assembler
                && assembler.canSubstitute();
            final AEKey2LongMap inputs = new AEKey2LongMap.CheckedOpenHashMap();
            final AEKey2LongMap outputs = new AEKey2LongMap.CheckedOpenHashMap();
            final var slots = new ObjectArrayList<Slot>();
            for (IPatternDetails.IInput input : pattern.getInputs()) {
                final GenericStack[] possible = input.possibleInputs();
                if (possible.length == 0 || input.getMultiplier() <= 0) {
                    return null;
                }
                final long amount = Math.multiplyExact(possible[0].amount(), input.getMultiplier());
                for (GenericStack variant : possible) {
                    if (variant.amount() != possible[0].amount()) return null;
                }
                if (amount <= 0) {
                    return null;
                }
                if (possible.length == 1 && !substitutes) {
                    final AEKey key = possible[0].what();
                    inputs.addTo(key, amount);
                    final AEKey container = input.getRemainingKey(key);
                    if (container != null) {
                        outputs.addTo(container, amount);
                    }
                    continue;
                }
                final int[] fixed = new int[possible.length];
                final Object[] groupKeys = new Object[possible.length];
                for (int v = 0; v < possible.length; v++) {
                    fixed[v] = compactor.indexOf(possible[v].what());
                    groupKeys[v] = possible[v].what()
                                              .getPrimaryKey();
                }
                slots.add(new Slot(input, amount, fixed, substitutes, groupKeys));
            }
            for (GenericStack output : pattern.getOutputs()) {
                if (output.amount() <= 0) {
                    return null;
                }
                outputs.addTo(output.what(), output.amount());
            }
            if (pattern instanceof IAssemblerPattern assembler) {
                var returned = compactor.calculation.assemblerSimulation(assembler).defaultRemainders();
                if (returned != null) returned.forEach(entry -> outputs.addTo(entry.getKey(), entry.getLongValue()));
            }

            return register(pattern, limit, compactor, inputs, outputs, slots.toArray(new Slot[0]));
        }

        private static Recipe register(IPatternDetails pattern, long limit, CraftingPlanCompactor compactor,
                                       AEKey2LongMap inputs, AEKey2LongMap outputs, Slot[] slots) {
            final var order = new ObjectArrayList<AEKey>(inputs.size() + outputs.size());
            for (var it = Object2LongMaps.fastIterator(inputs); it.hasNext(); ) order.add(it.next().getKey());
            for (var it = Object2LongMaps.fastIterator(outputs); it.hasNext(); ) {
                AEKey key = it.next().getKey();
                if (!inputs.containsKey(key)) {
                    order.add(key);
                }
            }
            final int[] keys = new int[order.size()];
            final long[] in = new long[keys.length];
            final long[] out = new long[keys.length];
            Object[] orderedKeys = order.elements();
            for (int i = 0; i < keys.length; i++) {
                final AEKey key = (AEKey) orderedKeys[i];
                keys[i] = compactor.indexOf(key);
                in[i] = inputs.getLong(key);
                out[i] = outputs.getLong(key);
            }
            final Recipe recipe = new Recipe(
                pattern,
                compactor.recipes.size(),
                limit,
                keys,
                in,
                out,
                slots);
            for (int i = 0; i < keys.length; i++) {
                if (out[i] > in[i]) {
                    compactor.producers.get(keys[i])
                                       .add(recipe);
                }
            }
            return recipe;
        }

        static long runnable(int[] keys, long[] in, long[] out, int size, long[] inventory, long wanted) {
            long crafts = wanted;
            for (int i = 0; i < size && crafts > 0; i++) {
                if (in[i] == 0) continue;
                final long available = inventory[keys[i]];
                if (available < in[i]) return 0;
                final long loss = in[i] - out[i];
                if (loss > 0) {
                    crafts = Math.min(crafts, (available - in[i]) / loss + 1);
                }
            }
            return crafts;
        }

        static void run(int[] keys, long[] in, long[] out, int size, long[] inventory, long[] lowest, long crafts) {
            for (int i = 0; i < size; i++) {
                final int key = keys[i];
                if (in[i] > 0) {
                    // The inputs of the last craft are out while its outputs are not back yet
                    final long loss = Math.max(0, in[i] - out[i]);
                    final long low = inventory[key] - in[i] - Math.multiplyExact(loss, crafts - 1);
                    lowest[key] = Math.min(lowest[key], low);
                }
                inventory[key] = Math.addExact(inventory[key], Math.multiplyExact(out[i] - in[i], crafts));
            }
        }

        int firstOutput() {
            for (int i = 0; i < this.keys.length; i++) {
                if (this.out[i] > this.in[i]) return this.keys[i];
            }
            return this.keys.length == 0 ? 0 : this.keys[0];
        }

        boolean makesFirst(AEKey key) {
            final List<GenericStack> outputs = this.pattern.getOutputs();
            return !outputs.isEmpty() && outputs.getFirst()
                                                .what()
                                                .equals(key);
        }

        long net(int key) {
            for (int i = 0; i < this.keys.length; i++) {
                if (this.keys[i] == key) return this.out[i] - this.in[i];
            }
            return 0;
        }

        void apply(long[] balance, long crafts) {
            for (int i = 0; i < this.keys.length; i++) {
                final long delta = Math.multiplyExact(this.out[i] - this.in[i], crafts);
                balance[this.keys[i]] = Math.addExact(balance[this.keys[i]], delta);
            }
        }

        long runnable(long[] inventory, long wanted) {
            return runnable(this.keys, this.in, this.out, this.keys.length, inventory, wanted);
        }

        void run(long[] inventory, long[] lowest, long crafts) {
            run(this.keys, this.in, this.out, this.keys.length, inventory, lowest, crafts);
        }
    }
}
