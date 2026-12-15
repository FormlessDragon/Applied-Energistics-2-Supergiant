package ae2.crafting;

import ae2.crafting.matching.InputMatching;
import ae2.api.crafting.CraftingKeyMatching;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.AmountOverflowException;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.api.stacks.KeyAmounts;
import ae2.core.AELog;
import ae2.core.localization.PlayerMessages;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.ints.Int2ByteOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2LongMaps;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntHeapPriorityQueue;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import ae2.crafting.planning.FrozenPatternCounts;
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
import java.util.Iterator;
import java.util.List;
import java.util.Map;

final class CraftingPlanCompactor {

    private static final int MAX_STEPS = 1_000_000;
    private static final int MAX_REPLAY_ROUNDS = 100_000;
    private static final int MAX_ALLOCATION_ROUNDS = 4096;
    private static final int MAX_TRIM_PASSES = 64;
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
    static final class Repair {
        enum Phase { CHECK, SUPPLIED, ORIGINAL, COMPACT, REPLAY, GUARD, GUARDED, LACKING, CONVERT, RETURNS, SHORTAGES, PROBE, TRIM, FINISH }

        private final CraftingCalculation calculation;
        private CraftingPlan plan, compacted, guarded;
        private CraftingCpuReplay.Shortage shortage;
        private Compaction compaction;
        private CraftingStockConversion conversion;
        private Phase phase = Phase.CHECK;
        private CraftingCalculation.MissingProducers lookup;
        private java.util.Set<IPatternDetails> additional = java.util.Set.of();
        private Guard guard;
        private java.util.Iterator<KeyCounter> returns;
        private java.util.Iterator<AEKey> keys;
        private final ObjectOpenHashSet<Object> groups = new ObjectOpenHashSet<>();
        private final ObjectOpenHashSet<AEKey> candidates = new ObjectOpenHashSet<>();
        private AEKey probe;
        private long low, high;
        private KeyCounter withoutReturns;
        private CraftingCpuReplay.Proof proof;
        private CraftingPlan proposal;
        private long middle;
        private Iterator<IPatternDetails> suppliedPatterns;
        private Trim trim;
        private CraftingPlan.Shortages shortages;
        private CraftingPlan.Revision revision;
        private Iterator<Object2LongMap.Entry<AEKey>> missingEntries;

        private void prove(CraftingPlan candidate) {
            proposal = candidate;
            proof = new CraftingCpuReplay.Proof(candidate, calculation);
        }

        private void resumeProof(boolean runs) {
            proof = null;
            switch (phase) {
                case ORIGINAL, COMPACT, GUARD, GUARDED, LACKING -> {
                    if (runs) accept(proposal);
                }
                case FINISH -> { if (runs) plan = proposal; }
                case SHORTAGES -> {
                    if (runs) {
                        plan = proposal;
                        phase = Phase.TRIM;
                    } else {
                        keys = candidates.iterator();
                        phase = Phase.PROBE;
                    }
                }
                case PROBE -> {
                    if (runs) {
                        high = middle;
                        plan = proposal;
                    } else low = middle + 1;
                }
                default -> throw new IllegalStateException();
            }
            proposal = null;
        }

        Repair(CraftingPlan plan, CraftingCalculation calculation) {
            this.plan = plan;
            this.calculation = calculation;
        }

        private void accept(CraftingPlan candidate) {
            plan = candidate;
            phase = Phase.CONVERT;
        }

        CraftingPlan advance() throws InterruptedException {
            if (revision != null) {
                var revised = revision.advance();
                if (revised != null) {
                    revision = null;
                    prove(revised);
                }
                return null;
            }
            if (shortages != null) {
                var revised = shortages.advance();
                if (revised == null) return null;
                shortages = null;
                if (phase == Phase.PROBE) prove(revised);
                else {
                    if (phase == Phase.LACKING) revised.recordDispatchOrder(compacted.dispatchOrder());
                    accept(revised);
                }
                return null;
            }
            if (proof != null) {
                var runs = proof.advance();
                if (runs != null) resumeProof(runs);
                return null;
            }
            switch (phase) {
                case CHECK -> {
                    if (plan.patternTimes().isEmpty()) {
                        var output = plan.finalOutput().what();
                        long lacking = plan.finalOutput().amount() - plan.emittedAmount(output)
                            - plan.missingAmount(output);
                        if (lacking <= 0) accept(plan);
                        else shortages = plan.new Shortages(output, KeyAmounts.add(output, plan.missingAmount(output), lacking), calculation);
                    } else {
                        if (plan.hasMissing()) {
                            if (lookup == null) lookup = calculation.new MissingProducers(plan);
                            if (!lookup.advance()) break;
                            additional = lookup.result;
                            lookup = null;
                        }
                        phase = Phase.SUPPLIED;
                    }
                }
                case SUPPLIED -> {
                    if (plan.hasMissing()) {
                        if (suppliedPatterns == null) suppliedPatterns = plan.patternTimes().keySet().iterator();
                        if (suppliedPatterns.hasNext()) {
                            if (!(suppliedPatterns.next() instanceof IAssemblerPattern)) break;
                            revision = plan.new Revision(null, null, KeyCounter.checked(), plan.patternTimes(), calculation);
                        }
                    }
                    phase = Phase.ORIGINAL;
                }
                case ORIGINAL -> {
                    if (additional.isEmpty()) prove(plan);
                    phase = Phase.COMPACT;
                }
                case COMPACT -> {
                    try {
                        if (compaction == null) compaction = new CraftingPlanCompactor(calculation).new Compaction(plan, additional);
                        compacted = compaction.advance();
                        if (compacted == null) break;
                        compaction = null;
                    } catch (AmountOverflowException overflow) {
                        throw overflow;
                    } catch (CraftingCalculationFailure | ArithmeticException unbalanced) {
                        if (calculation.limitExceeded) throw unbalanced;
                        compacted = plan;
                    }
                    phase = Phase.REPLAY;
                }
                case REPLAY -> {
                    if (compacted != plan) prove(compacted);
                    phase = Phase.GUARD;
                }
                case GUARD -> {
                    try {
                        if (guard == null) guard = new CraftingPlanCompactor(calculation).new Guard(plan, additional);
                        if (!guard.advance()) break;
                        guarded = guard.result;
                        guard = null;
                        phase = Phase.LACKING;
                        if (guarded != null) {
                            phase = Phase.GUARDED;
                            if (guarded.hasMissing()) {
                                revision = guarded.new Revision(null, null, KeyCounter.checked(), guarded.patternTimes(), calculation);
                            }
                        }
                    } catch (AmountOverflowException overflow) {
                        throw overflow;
                    } catch (ArithmeticException overflow) {
                        // A conservative allocation bound can exceed a concrete shortage.
                        guard = null;
                        phase = Phase.LACKING;
                    }
                }
                case GUARDED -> {
                    prove(guarded);
                    phase = Phase.LACKING;
                }
                case LACKING -> {
                    if (shortage == null) shortage = new CraftingCpuReplay.Shortage(compacted, calculation);
                    var lacking = shortage.advance();
                    if (lacking == null) break;
                    shortage = null;
                    if (lacking.isEmpty()) accept(compacted);
                    else shortages = compacted.new Shortages(lacking, calculation);
                }
                case CONVERT -> {
                    if (plan.hasMissing()) {
                        if (conversion == null) conversion = CraftingStockConversion.start(plan, calculation, false);
                        if (!conversion.advance()) break;
                        if (conversion.result() != null) plan = conversion.result();
                        conversion = null;
                    }
                    phase = Phase.RETURNS;
                }
                case RETURNS -> {
                    if (!plan.hasMissing() || plan.remainderAllocations().isEmpty()) phase = Phase.TRIM;
                    else if (returns == null) returns = plan.remainderAllocations().values().iterator();
                    else if (keys != null && keys.hasNext()) groups.add(keys.next().getPrimaryKey());
                    else if (returns.hasNext()) keys = returns.next().keySet().iterator();
                    else {
                        missingEntries = plan.missingEntries();
                        withoutReturns = KeyCounter.checked();
                        phase = Phase.SHORTAGES;
                    }
                }
                case SHORTAGES -> {
                    if (missingEntries.hasNext()) {
                        var key = missingEntries.next().getKey();
                        if (groups.contains(key.getPrimaryKey())) candidates.add(key);
                        else withoutReturns.add(key, plan.missingAmount(key));
                    } else if (candidates.isEmpty()) phase = Phase.TRIM;
                    else {
                        revision = plan.new Revision(null, null, withoutReturns, plan.patternTimes(), calculation);
                    }
                }
                case PROBE -> {
                    if (low == high) {
                        if (!keys.hasNext()) phase = Phase.TRIM;
                        else {
                            probe = keys.next();
                            low = 0;
                            high = plan.missingAmount(probe);
                        }
                        break;
                    }
                    middle = low + (high - low) / 2;
                    shortages = plan.new Shortages(probe, middle, calculation);
                }
                case TRIM -> {
                    if (trim == null) trim = new Trim(plan);
                    var trimmed = trim.advance(calculation);
                    if (trimmed == null) break;
                    if (trimmed != plan) prove(trimmed);
                    phase = Phase.FINISH;
                }
                case FINISH -> { return plan; }
            }
            return null;
        }
    }

    /** Keep returned material groups, actual products and staged balances private until replay. */
    private static final class Trim {
        final CraftingPlan plan;
        final KeyCounter required;
        final ObjectOpenHashSet<Object> groups = new ObjectOpenHashSet<>();
        final ObjectOpenHashSet<AEKey> products = new ObjectOpenHashSet<>();
        final KeyCounter used = KeyCounter.checked();
        final Iterator<KeyCounter> remainders;
        final Iterator<IPatternDetails> patterns;
        final Iterator<Object2LongMap.Entry<AEKey>> stock;
        Iterator<AEKey> keys;
        Iterator<GenericStack> outputs;
        boolean changed;
        CraftingPlan.Revision revision;

        Trim(CraftingPlan plan) {
            this.plan = plan;
            required = plan.requiredItems();
            remainders = plan.remainderAllocations().values().iterator();
            patterns = plan.patternTimes().keySet().iterator();
            stock = plan.usedEntries();
        }

        CraftingPlan advance(CraftingCalculation calculation) {
            if (plan.simulation() || required == null || plan.remainderAllocations().isEmpty()) return plan;
            if (keys != null && keys.hasNext()) groups.add(keys.next().getPrimaryKey());
            else if (remainders.hasNext()) keys = remainders.next().keySet().iterator();
            else if (outputs != null && outputs.hasNext()) products.add(outputs.next().what());
            else if (patterns.hasNext()) outputs = patterns.next().getOutputs().iterator();
            else if (stock.hasNext()) {
                var entry = stock.next();
                var key = entry.getKey();
                long amount = entry.getLongValue();
                if (groups.contains(key.getPrimaryKey()) && !products.contains(key)) {
                    long needed = Math.max(0, required.get(key) - plan.missingAmount(key) - plan.emittedAmount(key));
                    if (needed < amount) {
                        amount = needed;
                        changed = true;
                    }
                }
                if (amount > 0) used.add(key, amount);
            } else {
                if (!changed) return plan;
                if (revision == null) revision = plan.new Revision(used, null, null, plan.patternTimes(), calculation);
                return revision.advance();
            }
            return null;
        }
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
    private final class Guard {
        final CraftingPlan plan;
        final Preparation preparation;
        final IntArrayList order = new IntArrayList();
        int finalKey, position;
        int[] consumers;
        long[] available, demand, produced, times, taken;
        Int2LongLinkedOpenHashMap[] inputs;
        IntArrayList[] dependencies;
        CraftingPlan result;
        Rebuild rebuild;
        enum Phase { MODEL, STOCK, BOUNDS, ROOTS, PROPAGATE, TAKE }
        Phase phase = Phase.MODEL;

        Guard(CraftingPlan plan, Iterable<IPatternDetails> additional) {
            this.plan = plan;
            preparation = new Preparation(plan, additional);
        }

        boolean advance() {
            switch (phase) {
                case MODEL -> {
                    if (!preparation.advance()) return false;
                    if (preparation.failed || !flexible) return true;
                    finalKey = keyIndex.getInt(plan.finalOutput().what());
                    if (finalKey < 0 || producers.get(finalKey).size() != 1) return true;
                    stock = new long[keys.size()];
                    available = new long[stock.length];
                    phase = Phase.STOCK;
                }
                case STOCK -> {
                    if (position < stock.length) {
                        int k = position++;
                        var key = keys.get(k);
                        stock[k] = plan.usedAmount(key);
                        if (k != finalKey) stock[k] = Math.max(stock[k], calculation.getNetworkAmount(key));
                        available[k] = Math.addExact(stock[k], plan.emittedAmount(key));
                    } else {
                        inputs = new Int2LongLinkedOpenHashMap[recipes.size()];
                        dependencies = new IntArrayList[recipes.size()];
                        consumers = new int[recipes.size()];
                        position = 0;
                        phase = Phase.BOUNDS;
                    }
                }
                case BOUNDS -> {
                    if (position < recipes.size()) return !bound(position++);
                    position = 0;
                    phase = Phase.ROOTS;
                }
                case ROOTS -> {
                    if (position < consumers.length) {
                        if (consumers[position] == 0) order.add(position);
                        position++;
                    } else {
                        demand = new long[keys.size()];
                        produced = new long[keys.size()];
                        times = new long[recipes.size()];
                        demand[finalKey] = plan.finalOutput().amount();
                        position = 0;
                        phase = Phase.PROPAGATE;
                    }
                }
                case PROPAGATE -> {
                    if (position < order.size()) propagate(order.getInt(position++));
                    else {
                        if (order.size() != recipes.size()) return true;
                        taken = new long[keys.size()];
                        position = 0;
                        phase = Phase.TAKE;
                    }
                }
                case TAKE -> {
                    if (position == taken.length) {
                        if (rebuild == null) rebuild = new Rebuild(plan, times, taken);
                        result = rebuild.advance();
                        return result != null;
                    }
                    int key = position++;
                    taken[key] = Math.max(0, demand[key] - produced[key]);
                }
            }
            return false;
        }

        private boolean bound(int r) {
            var recipe = recipes.get(r);
            if (PseudoPatternDetails.isPseudo(recipe.pattern)
                || recipe.pattern instanceof IAssemblerPattern assembler
                && (assembler.canSubstitute() || assembler.canSubstituteFluids())) return false;
            for (int i = 0; i < recipe.keys.length; i++) {
                if (recipe.in[i] > 0 && recipe.out[i] > 0) return false;
            }
            var bound = new Int2LongLinkedOpenHashMap();
            for (var input : recipe.pattern.getInputs()) {
                var possible = InputMatching.declared(input);
                var included = new IntOpenHashSet(possible.size());
                for (var variant : possible) {
                    if (input.getRemainingKey(variant.what()) != null) return false;
                    int key = keyIndex.getInt(variant.what());
                    // A variant absent from both stock and planned outputs can never steal another input.
                    if (possible.size() == 1 || available[key] > 0 || !producers.get(key).isEmpty()
                        || plan.missingAmount(variant.what()) > 0) {
                        included.add(key);
                    }
                }
                if (included.isEmpty()) included.add(keyIndex.getInt(possible.getFirst().what()));
                long amount = Math.multiplyExact(possible.getFirst().amount(), input.getMultiplier());
                for (int key : included) {
                    bound.put(key, Math.addExact(bound.get(key), amount));
                }
            }
            inputs[r] = bound;
            var before = new IntArrayList();
            var seen = new IntOpenHashSet(bound.size());
            for (var it = Int2LongMaps.fastIterator(bound); it.hasNext(); ) {
                int key = it.next().getIntKey();
                var makers = producers.get(key);
                if (makers.size() > 1) return false;
                if (!makers.isEmpty()) {
                    int producer = makers.getFirst().index;
                    if (seen.add(producer)) {
                        before.add(producer);
                        consumers[producer]++;
                    }
                }
            }
            dependencies[r] = before;
            return true;
        }

        private void propagate(int index) {
            var recipe = recipes.get(index);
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
                }
            }
        }
    }

    /** Both balance passes use the same immutable producer selection with independent allocations. */
    private final class Preparation {
        final ObjectOpenHashSet<IPatternDetails> included = new ObjectOpenHashSet<>();
        final java.util.Iterator<Object2LongMap.Entry<IPatternDetails>> patterns;
        final java.util.Iterator<IPatternDetails> additional;
        boolean failed;

        Preparation(CraftingPlan plan, Iterable<IPatternDetails> additional) {
            patterns = Object2LongMaps.fastIterator(plan.patternTimes());
            this.additional = additional.iterator();
        }

        boolean advance() {
            IPatternDetails pattern;
            long limit;
            if (patterns.hasNext()) {
                var entry = patterns.next();
                limit = entry.getLongValue();
                if (limit <= 0) return false;
                pattern = entry.getKey();
                included.add(pattern);
            } else if (additional.hasNext()) {
                pattern = additional.next();
                if (!included.add(pattern)) return false;
                if (included.size() > MAX_STEPS) return failed = true;
                limit = 0;
            } else return true;
            var recipe = Recipe.of(pattern, limit, CraftingPlanCompactor.this);
            if (recipe == null) return failed = true;
            recipes.add(recipe);
            flexible |= recipe.slots.length > 0;
            return false;
        }
    }

    /** Output-stock retries own a fresh fill but share the immutable recipe model. */
    private final class Compaction {
        final CraftingPlan plan;
        int finalKey, position, attempt;
        long[] available, initial, limits, times, planBalance;
        Fill fill;
        boolean unlimited;
        long[] supply, taken, borrowed;
        CraftingPlan balanced, trimmed, fallback;
        CraftingCpuReplay.Required required;
        CraftingCpuReplay.Proof proof;
        Replay replay;
        enum Phase { PREPARE, SORT, STOCK, LIMITS, BALANCE, FILL, REPLAY, SUPPLY, REQUIRED, TRIMMED,
            BORROW, AUGMENT, LOWEST, TAKE, VERIFY, ORIGINAL, ORIGINAL_STOCK, GREEDY, RESTORE, BUILD_BALANCED,
            COLLECT, BUILD_TRIMMED, BUILD_FINAL }
        Rebuild rebuild;
        Iterator<Object2LongMap.Entry<AEKey>> requirements, before, after;
        CraftingPlan proposed;
        long previousMissing, proposedMissing;
        Phase phase = Phase.PREPARE;

        final Preparation preparation;
        Ranking ranking;

        Compaction(CraftingPlan plan, Iterable<IPatternDetails> additional) {
            this.plan = plan;
            preparation = new Preparation(plan, additional);
        }

        CraftingPlan advance() throws InterruptedException {
            try {
                if (proposed == null) {
                    var result = advancePhase();
                    if (result == null || result == plan || fallback != null || flexible) return result;
                    proposed = result;
                    before = plan.missingEntries();
                    after = result.missingEntries();
                } else if (after.hasNext()) proposedMissing = LongMath.saturatedAdd(proposedMissing, after.next().getLongValue());
                else if (previousMissing >= proposedMissing) return proposed;
                else if (before.hasNext()) previousMissing = LongMath.saturatedAdd(previousMissing, before.next().getLongValue());
                else {
                    fallback = proposed;
                    proposed = null;
                    phase = Phase.ORIGINAL;
                }
                return null;
            } catch (AmountOverflowException overflow) {
                throw overflow;
            } catch (ArithmeticException overflow) {
                if (phase == Phase.ORIGINAL || phase == Phase.ORIGINAL_STOCK || phase == Phase.GREEDY || phase == Phase.RESTORE) return keepOrFail(plan);
                phase = Phase.ORIGINAL;
                return null;
            }
        }

        CraftingPlan advancePhase() throws InterruptedException {
            switch (phase) {
                case PREPARE -> {
                    if (!preparation.advance()) break;
                    if (preparation.failed) return plan;
                    finalKey = keyIndex.getInt(plan.finalOutput().what());
                    if (finalKey < 0) return plan;
                    phase = Phase.SORT;
                }
                case SORT -> {
                    if (position < producers.size()) {
                        var makers = producers.get(position);
                        var key = keys.get(position++);
                        if (makers.size() > 1) makers.sort((a, b) -> Boolean.compare(!a.makesFirst(key), !b.makesFirst(key)));
                    } else {
                        if (ranking == null) ranking = new Ranking(finalKey);
                        if (!ranking.advance()) break;
                        rank = ranking.result;
                        ranking = null;
                        stock = new long[keys.size()];
                        available = new long[keys.size()];
                        initial = new long[keys.size()];
                        if (!flexible) planBalance = new long[keys.size()];
                        position = 0;
                        phase = Phase.STOCK;
                    }
                }
                case STOCK -> {
                    if (position < stock.length) {
                        int k = position++;
                        var key = keys.get(k);
                        stock[k] = plan.usedAmount(key);
                        if (k != finalKey) stock[k] = Math.max(stock[k], calculation.getNetworkAmount(key));
                        available[k] = Math.addExact(stock[k], plan.emittedAmount(key));
                        initial[k] = k == finalKey ? Math.subtractExact(available[k], plan.finalOutput().amount()) : available[k];
                        if (!flexible) planBalance[k] = Math.addExact(initial[k], plan.missingAmount(key));
                    } else {
                        limits = new long[recipes.size()];
                        position = 0;
                        phase = Phase.LIMITS;
                    }
                }
                case LIMITS -> {
                    if (position < recipes.size()) {
                        var recipe = recipes.get(position);
                        limits[position++] = recipe.limit;
                        if (!flexible) recipe.apply(planBalance, recipe.limit);
                    } else {
                        position = 0;
                        phase = flexible ? Phase.FILL : Phase.BALANCE;
                    }
                }
                case BALANCE -> {
                    if (position == planBalance.length) phase = Phase.FILL;
                    else if (planBalance[position] < 0) {
                        planBalanced = false;
                        unbalancedKey = position;
                        unbalancedAmount = planBalance[position];
                        phase = Phase.FILL;
                    } else position++;
                }
                case FILL -> {
                    if (fill == null) fill = new Fill(initial, limits, unlimited);
                    if (!fill.advance()) break;
                    times = fill.failed ? null : fill.times;
                    fill = null;
                    if (times == null) {
                        if (unlimited) {
                            phase = Phase.ORIGINAL;
                            break;
                        }
                        unlimited = true;
                        break;
                    }
                    unlimited = false;
                    long consumed = consumedOf(finalKey, times);
                    if (stock[finalKey] <= consumed) phase = Phase.REPLAY;
                    else {
                        long excess = stock[finalKey] - consumed;
                        stock[finalKey] = consumed;
                        available[finalKey] -= excess;
                        initial[finalKey] -= excess;
                        if (++attempt == MAX_OUTPUT_STOCK_ATTEMPTS) phase = Phase.REPLAY;
                    }
                }
                case REPLAY -> {
                    supply = Arrays.copyOf(available, keys.size());
                    position = 0;
                    phase = Phase.SUPPLY;
                }
                case SUPPLY -> {
                    if (position < supply.length) {
                        int k = position++;
                        supply[k] = Math.addExact(supply[k], shortfall[k]);
                    } else if (flexible) startBorrow();
                    else {
                        rebuild = new Rebuild(plan, times, supply);
                        phase = Phase.BUILD_BALANCED;
                    }
                }
                case BUILD_BALANCED -> {
                    balanced = rebuild.advance();
                    if (balanced == null) break;
                    required = new CraftingCpuReplay.Required(balanced, calculation);
                    phase = Phase.REQUIRED;
                }
                case REQUIRED -> {
                    if (!required.advance()) break;
                    if (required.result == null) startBorrow();
                    else {
                        taken = new long[supply.length];
                        requirements = required.result.iterator();
                        phase = Phase.COLLECT;
                    }
                    required = null;
                }
                case COLLECT -> {
                    if (requirements.hasNext()) {
                        var entry = requirements.next();
                        int k = keyIndex.getInt(entry.getKey());
                        if (k >= 0 && entry.getLongValue() > 0) taken[k] = entry.getLongValue();
                    } else {
                        rebuild = new Rebuild(plan, times, taken);
                        phase = Phase.BUILD_TRIMMED;
                    }
                }
                case BUILD_TRIMMED -> {
                    trimmed = rebuild.advance();
                    if (trimmed == null) break;
                    proof = new CraftingCpuReplay.Proof(trimmed, calculation);
                    phase = Phase.TRIMMED;
                }
                case BUILD_FINAL -> { return rebuild.advance(); }
                case TRIMMED -> {
                    var runs = proof.advance();
                    if (runs != null) return runs ? trimmed : balanced;
                }
                case BORROW, LOWEST, VERIFY, GREEDY -> {
                    if (!replay.advance()) break;
                    if (phase == Phase.VERIFY) {
                        rebuild = new Rebuild(plan, times, replay.success ? taken : supply);
                        phase = Phase.BUILD_FINAL;
                        break;
                    }
                    position = 0;
                    if (phase == Phase.GREEDY) {
                        if (!replay.success) return fallback == null ? keepOrFail(plan) : fallback;
                        taken = Arrays.copyOf(supply, keys.size());
                        phase = Phase.RESTORE;
                    } else if (!replay.success) phase = Phase.ORIGINAL;
                    else if (phase == Phase.BORROW) phase = Phase.AUGMENT;
                    else {
                        taken = new long[supply.length];
                        phase = Phase.TAKE;
                    }
                }
                case AUGMENT -> {
                    if (position < supply.length) {
                        int k = position++;
                        supply[k] = Math.addExact(supply[k], borrowed[k]);
                    } else {
                        replay = new Replay(times, supply, null, finalKey, plan.finalOutput().amount(), false);
                        phase = Phase.LOWEST;
                    }
                }
                case TAKE -> {
                    if (position < taken.length) {
                        int k = position++;
                        taken[k] = supply[k] - replay.lowest[k];
                    } else {
                        replay = new Replay(times, taken, null, finalKey, plan.finalOutput().amount(), false);
                        phase = Phase.VERIFY;
                    }
                }
                case ORIGINAL -> {
                    rebuild = null;
                    finalKey = keyIndex.getInt(plan.finalOutput().what());
                    if (finalKey < 0 || recipes.isEmpty()) return keepOrFail(plan);
                    stock = new long[keys.size()];
                    supply = new long[stock.length];
                    position = 0;
                    phase = Phase.ORIGINAL_STOCK;
                }
                case ORIGINAL_STOCK -> {
                    if (position < stock.length) {
                        int k = position++;
                        var key = keys.get(k);
                        stock[k] = plan.usedAmount(key);
                        supply[k] = Math.addExact(Math.addExact(stock[k], plan.emittedAmount(key)), plan.missingAmount(key));
                        break;
                    }
                    times = new long[recipes.size()];
                    borrowed = new long[supply.length];
                    replay = new Replay(times, supply, borrowed, finalKey, plan.finalOutput().amount(), true);
                    phase = Phase.GREEDY;
                }
                case RESTORE -> {
                    if (position == borrowed.length) {
                        if (fallback != null) return plan;
                        if (rebuild == null) rebuild = new Rebuild(plan, times, taken);
                        return rebuild.advance();
                    }
                    int k = position++;
                    if (fallback != null && borrowed[k] > 0) return fallback;
                    taken[k] = Math.addExact(taken[k], borrowed[k]);
                }
            }
            return null;
        }

        private void startBorrow() {
            borrowed = new long[supply.length];
            replay = new Replay(times, supply, borrowed, finalKey, plan.finalOutput().amount(), false);
            phase = Phase.BORROW;
        }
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

    private long prepareGreedyBatch(Recipe recipe, long[] inventory, long wanted, Batch batch, int avoided) {
        batch.reset(recipe);
        for (int s = 0; s < recipe.slots.length; s++) {
            final Slot slot = recipe.slots[s];
            int chosen = -1;
            final IntArrayList candidates = candidates(slot);
            if (candidates.rem(avoided)) candidates.add(avoided);
            for (int i = 0, iLimit = candidates.size(); i < iLimit; i++) {
                final int variant = candidates.getInt(i);
                if (variant < inventory.length && inventory[variant] >= slot.amount + batch.inputOf(variant)) {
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
            plan.finalOutput().what(), Long.toString(plan.finalOutput().amount()),
            this.keys.get(this.unbalancedKey),
            BigInteger.valueOf(this.unbalancedAmount).negate().toString());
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

    /** The deficit heap, pending slots and trim pass stay private to one allocation attempt. */
    private final class Fill {
        enum Phase { RESET, QUEUE, NEXT, PRODUCER, SLOT, TOUCHED, TRIM }
        final IntHeapPriorityQueue queue = new IntHeapPriorityQueue((a, b) -> Integer.compare(rankOf(a), rankOf(b)));
        final BitSet queued = new BitSet();
        final IntArrayList touched = new IntArrayList();
        final ObjectArrayList<Slot> pending = new ObjectArrayList<>();
        final long[] initial, limits, times;
        final boolean unlimited;
        boolean failed, changed;
        int index, key, producer, pass;
        Phase phase = Phase.RESET;
        Allocation allocation;
        ObjectArrayList<Recipe> order;

        Fill(long[] initial, long[] limits, boolean unlimited) {
            this.initial = initial;
            this.limits = limits;
            this.unlimited = unlimited;
            times = new long[limits.length];
            steps = 0;
        }

        void enqueue(int id) {
            if (balance[id] < 0 && !queued.get(id)) {
                queue.enqueue(id);
                queued.set(id);
            }
        }

        boolean advance() throws InterruptedException {
            switch (phase) {
                case RESET -> {
                    if (index < recipes.size()) {
                        for (var slot : recipes.get(index++).slots) {
                            slot.allocation.clear();
                            slot.pending = 0;
                        }
                    } else {
                        index = 0;
                        phase = Phase.QUEUE;
                    }
                }
                case QUEUE -> {
                    if (index < balance.length) {
                        balance[index] = index < initial.length ? initial[index] : 0;
                        shortfall[index] = 0;
                        enqueue(index++);
                    } else phase = Phase.NEXT;
                }
                case NEXT -> {
                    if (!queue.isEmpty()) {
                        key = queue.dequeueInt();
                        queued.clear(key);
                        producer = 0;
                        phase = Phase.PRODUCER;
                    } else if (!pending.isEmpty()) {
                        pending.sort((a, b) -> Long.compare(b.amount, a.amount));
                        touched.clear();
                        index = 0;
                        phase = Phase.SLOT;
                    } else {
                        order = recipes.clone();
                        order.sort((a, b) -> Integer.compare(rankOf(a.firstOutput()), rankOf(b.firstOutput())));
                        index = 0;
                        phase = Phase.TRIM;
                    }
                }
                case PRODUCER -> {
                    var makers = producers.get(key);
                    if (balance[key] >= 0) phase = Phase.NEXT;
                    else if (producer == makers.size()) {
                        if (!makers.isEmpty()) failed = true;
                        else {
                            shortfall[key] = Math.subtractExact(shortfall[key], balance[key]);
                            balance[key] = 0;
                            phase = Phase.NEXT;
                        }
                    } else {
                        var recipe = makers.get(producer++);
                        long room = (unlimited ? Long.MAX_VALUE : limits[recipe.index]) - times[recipe.index];
                        if (room <= 0) break;
                        long net = recipe.net(key);
                        if (net <= 0) break;
                        long crafts = Math.min(room, ceilDiv(-balance[key], net));
                        times[recipe.index] += crafts;
                        recipe.apply(balance, crafts);
                        for (var slot : recipe.slots) {
                            if (slot.pending == 0) pending.add(slot);
                            slot.pending = Math.addExact(slot.pending, crafts);
                        }
                        for (int other : recipe.keys) enqueue(other);
                        failed = !step();
                    }
                }
                case SLOT -> {
                    if (allocation != null) {
                        if (allocation.advance()) allocation = null;
                    } else if (index < pending.size()) allocation = new Allocation(pending.get(index++));
                    else {
                        pending.clear();
                        index = 0;
                        phase = Phase.TOUCHED;
                    }
                }
                case TOUCHED -> {
                    if (index < touched.size()) enqueue(touched.getInt(index++));
                    else phase = Phase.NEXT;
                }
                case TRIM -> {
                    if (index == order.size()) {
                        if (!changed || ++pass == MAX_TRIM_PASSES) return true;
                        changed = false;
                        index = 0;
                        break;
                    }
                    var recipe = order.get(index++);
                    if (recipe.slots.length > 0 || times[recipe.index] <= 0) break;
                    long removable = times[recipe.index];
                    for (int i = 0; i < recipe.keys.length && removable > 0; i++) {
                        long net = recipe.out[i] - recipe.in[i];
                        if (net > 0) removable = Math.min(removable, Math.max(0, balance[recipe.keys[i]]) / net);
                    }
                    if (removable > 0) {
                        times[recipe.index] -= removable;
                        recipe.apply(balance, -removable);
                        changed = true;
                    }
                    if (!step()) return true;
                }
            }
            return failed;
        }

        final class Allocation {
            final Slot slot;
            long rest;
            boolean freshTaken, progress;
            int round, position;
            IntArrayList options;

            Allocation(Slot slot) {
                this.slot = slot;
                rest = slot.pending;
                slot.pending = 0;
            }

            boolean advance() throws InterruptedException {
                if (options == null) {
                    if (rest == 0) return true;
                    if (round++ == MAX_ALLOCATION_ROUNDS) return finish();
                    options = candidates(slot);
                    options.sort((a, b) -> Long.compare(balance[b], balance[a]));
                    progress = false;
                    position = 0;
                } else if (position < options.size() && rest > 0) {
                    int variant = options.getInt(position++);
                    int returned = remaining(slot, variant);
                    long available = balance[variant];
                    long amount = returned == variant ? available >= slot.amount ? rest : 0
                        : Math.min(rest, Math.max(0, available) / slot.amount);
                    if (amount > 0) {
                        take(slot, variant, amount, touched);
                        rest -= amount;
                        progress = true;
                    }
                } else {
                    if (!progress) {
                        if (freshTaken) return finish();
                        int fresh = defaultVariant(slot);
                        long uses = chainLength(slot, fresh);
                        if (uses <= 1) return finish();
                        long amount = Math.min(rest, ceilDiv(rest, uses));
                        take(slot, fresh, amount, touched);
                        rest -= amount;
                        freshTaken = true;
                    }
                    failed = !step();
                    options = null;
                }
                return false;
            }

            boolean finish() {
                if (rest > 0) take(slot, defaultVariant(slot), rest, touched);
                return true;
            }
        }
    }

    private int rankOf(int key) {
        return key < this.rank.length ? this.rank[key] : Integer.MAX_VALUE;
    }

    /** DFS visits a single dependency or exit marker per instruction. */
    private final class Ranking {
        final int[] result = new int[keys.size()];
        final BitSet visited = new BitSet();
        final IntArrayList stack = new IntArrayList();
        int count, position, key, producer, slot, variant, input;
        Recipe recipe;

        Ranking(int root) { stack.add(root); }

        boolean advance() {
            if (recipe != null) {
                if (variant > 0) stack.add(recipe.slots[slot].fixed[--variant]);
                else if (slot > 0) variant = recipe.slots[--slot].fixed.length;
                else if (input > 0) {
                    if (recipe.in[--input] > 0) stack.add(recipe.keys[input]);
                } else recipe = null;
            } else if (producer > 0) {
                recipe = producers.get(key).get(--producer);
                slot = recipe.slots.length;
                input = recipe.keys.length;
            } else if (!stack.isEmpty()) {
                key = stack.popInt();
                if (key < 0) result[~key] = count++;
                else if (!visited.get(key)) {
                    visited.set(key);
                    stack.add(~key);
                    producer = producers.get(key).size();
                }
            } else if (position < result.length) {
                result[position] = visited.get(position) ? count - 1 - result[position] : Integer.MAX_VALUE;
                position++;
            } else return true;
            return false;
        }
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
        // Both callers consume this list before requesting candidates for the next slot.
        final IntArrayList result = this.candidateBuffer;
        result.clear();
        if (!slot.dynamic) {
            result.addElements(0, slot.fixed);
            return result;
        }
        this.candidateKeys.clear();
        for (int variant : slot.fixed) {
            this.candidateKeys.set(variant);
            if (valid(slot, variant)) result.add(variant);
        }
        for (Object group : slot.groupKeys) {
            final IntArrayList members = this.groups.get(group);
            int[] variants = members.elements();
            for (int i = 0, iLimit = members.size(); i < iLimit; i++) {
                final int variant = variants[i];
                if (this.candidateKeys.get(variant)) continue;
                this.candidateKeys.set(variant);
                if (valid(slot, variant)) result.add(variant);
            }
        }
        return result;
    }

    private boolean valid(Slot slot, int variant) {
        byte cached = slot.valid.get(variant);
        if (cached != 0) return cached > 0;
        final boolean valid = !slot.dynamic && slot.isFixed(variant)
            || !CraftingKeyMatching.requiresExact(this.keys.get(variant))
                && slot.input.isValid(this.keys.get(variant), this.level);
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

    /** A pass resumes at the blocked recipe. Seed masks never escape a batch instruction. */
    private final class Replay {
        final long[] times, left, inventory, lowest, borrowed, reserved;
        final int target;
        final long demand;
        final boolean greedy;
        final Batch batch = new Batch();
        final IntArrayList masked = new IntArrayList();
        final Object2ObjectOpenHashMap<IPatternDetails, Recipe> byPattern = new Object2ObjectOpenHashMap<>();
        final Int2LongLinkedOpenHashMap[][] allocations;
        CraftingSeedReservations seeds;
        int index, rounds, borrows;
        long remaining;
        boolean ready, progress, success;

        Replay(long[] times, long[] supply, long[] borrowed, int target, long demand, boolean greedy) {
            this.times = times;
            this.borrowed = borrowed;
            this.target = target;
            this.demand = demand;
            this.greedy = greedy;
            left = times.clone();
            inventory = supply.clone();
            lowest = supply.clone();
            reserved = new long[supply.length];
            allocations = new Int2LongLinkedOpenHashMap[left.length][];
            steps = 0;
        }

        boolean advance() throws InterruptedException {
            if (!ready) {
                if (index < left.length) {
                    int r = index++;
                    var recipe = recipes.get(r);
                    if (greedy) {
                        left[r] = times[r] = recipe.limit;
                        for (var slot : recipe.slots) slot.allocation.clear();
                    } else {
                        byPattern.put(recipe.pattern, recipe);
                        allocations[r] = recipe.slots.length == 0 ? NO_ALLOCATIONS
                            : new Int2LongLinkedOpenHashMap[recipe.slots.length];
                        for (int i = 0; i < recipe.slots.length; i++)
                            allocations[r][i] = new Int2LongLinkedOpenHashMap(recipe.slots[i].allocation);
                    }
                    remaining = Math.addExact(remaining, left[r]);
                } else {
                    if (!greedy) seeds = new CraftingSeedReservations(byPattern.keySet(),
                        pattern -> left[byPattern.get(pattern).index]);
                    index = 0;
                    ready = true;
                }
                return false;
            }
            if (remaining == 0) {
                if (inventory[target] < demand) {
                    if (!greedy) return true;
                    borrow(target, demand - inventory[target], inventory, borrowed);
                }
                success = true;
                return true;
            }
            if (rounds >= MAX_REPLAY_ROUNDS) return true;
            if (index == left.length) {
                if (!progress) {
                    if (borrowed == null || ++borrows > MAX_BORROWS) return true;
                    if (!(greedy ? borrowGreedy(left, inventory, borrowed)
                        : borrowFor(allocations, left, inventory, borrowed))) return true;
                }
                progress = false;
                rounds++;
                index = 0;
                return false;
            }
            if (left[index] == 0) {
                index++;
                return false;
            }
            var recipe = recipes.get(index);
            var allocation = allocations[index];
            if (!greedy) {
                for (int key : recipe.keys) maskSeed(recipe, key, seeds, inventory, reserved, masked);
                for (var slot : allocation) {
                    for (var it = Int2LongMaps.fastIterator(slot); it.hasNext(); )
                        maskSeed(recipe, it.next().getIntKey(), seeds, inventory, reserved, masked);
                }
            }
            long wanted = left[index];
            long crafts = recipe.slots.length == 0 ? recipe.runnable(inventory, wanted)
                : greedy ? prepareGreedyBatch(recipe, inventory, wanted, batch, target)
                : prepareBatch(recipe, allocation, inventory, wanted, batch);
            for (int i = 0; i < masked.size(); i++) {
                int key = masked.getInt(i);
                inventory[key] += reserved[key];
                reserved[key] = 0;
            }
            masked.clear();
            if (crafts <= 0) {
                index++;
                return false;
            }
            if (recipe.slots.length == 0) recipe.run(inventory, lowest, crafts);
            else {
                batch.run(inventory, lowest, crafts);
                for (int s = 0; s < recipe.slots.length; s++) {
                    if (greedy) recipe.slots[s].allocation.addTo(batch.variants[s], crafts);
                    else allocation[s].addTo(batch.variants[s], -crafts);
                }
            }
            left[index] -= crafts;
            remaining -= crafts;
            progress = true;
            return !step();
        }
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

    /** Allocate each material from stock, then emitters, then shortages. Preserve untouched ledger entries. */
    private final class Rebuild {
        final CraftingPlan plan;
        final long[] times, taken;
        final FrozenPatternCounts.Builder counts;
        final KeyCounter used = KeyCounter.checked(), emitted = KeyCounter.checked(), missing = KeyCounter.checked();
        final Iterator<Object2LongMap.Entry<AEKey>> priorUsed, priorEmitted, priorMissing;
        int recipe, key;
        CraftingPlan.Revision revision;

        Rebuild(CraftingPlan plan, long[] times, long[] taken) {
            this.plan = plan;
            this.times = times;
            this.taken = taken;
            counts = new FrozenPatternCounts.Builder(times.length);
            priorUsed = plan.usedEntries();
            priorEmitted = plan.emittedEntries();
            priorMissing = plan.missingEntries();
        }

        CraftingPlan advance() {
            if (revision != null) return revision.advance();
            if (recipe < times.length) {
                int r = recipe++;
                if (times[r] > 0) counts.put(recipes.get(r).pattern, times[r]);
            } else if (key < taken.length) {
                int k = key++;
                var material = keys.get(k);
                long fromStock = Math.min(taken[k], k < stock.length ? stock[k] : 0);
                if (fromStock > 0) used.add(material, fromStock);
                long left = taken[k] - fromStock;
                long supplied = Math.min(left, plan.emittedAmount(material));
                if (supplied > 0) emitted.add(material, supplied);
                if (left > supplied) missing.add(material, left - supplied);
            } else if (priorUsed.hasNext()) retain(priorUsed.next(), used);
            else if (priorEmitted.hasNext()) retain(priorEmitted.next(), emitted);
            else if (priorMissing.hasNext()) retain(priorMissing.next(), missing);
            else revision = plan.new Revision(used, emitted, missing, counts.freeze(), calculation);
            return null;
        }

        void retain(Object2LongMap.Entry<AEKey> entry, KeyCounter destination) {
            int k = keyIndex.getInt(entry.getKey());
            if (k < 0 || destination == emitted && k >= taken.length) destination.add(entry.getKey(), entry.getLongValue());
        }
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
            final AEKey2LongMap inputs = new AEKey2LongMap.CheckedOpenHashMap();
            final AEKey2LongMap outputs = new AEKey2LongMap.CheckedOpenHashMap();
            final var slots = new ObjectArrayList<Slot>();
            for (IPatternDetails.IInput input : pattern.getInputs()) {
                final GenericStack[] possible = InputMatching.declared(input).toArray(GenericStack[]::new);
                final boolean substitutes = possible.length > 0 && InputMatching.dynamic(input, possible[0].what());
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
                slots.toArray(new Slot[0]));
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
