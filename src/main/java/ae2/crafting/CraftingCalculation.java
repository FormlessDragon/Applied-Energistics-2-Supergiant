/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2014, AlgorithmX2, All rights reserved.
 *
 * Applied Energistics 2 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Applied Energistics 2 is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Applied Energistics 2.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */

package ae2.crafting;

import ae2.crafting.planning.RecipeDefinitions;
import ae2.crafting.planning.WorkerTrace;
import ae2.api.networking.crafting.PlanningPolicy;
import ae2.crafting.planning.PlanningSession;
import ae2.api.networking.crafting.CraftingRoute;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.IGrid;
import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.networking.crafting.ICraftingService;
import ae2.api.networking.crafting.ICraftingSimulationRequester;
import ae2.api.networking.storage.IStorageService;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.AmountOverflowException;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.api.storage.AEKeyFilter;
import ae2.core.AEConfig;
import ae2.core.AELog;
import ae2.core.localization.PlayerMessages;
import ae2.crafting.execution.InputTemplate;
import ae2.crafting.graph.CraftingGraph;
import ae2.crafting.graph.CraftingGraphNode;
import ae2.crafting.graph.LocalComponentPlan;
import ae2.crafting.graph.LocalPatternPlan;
import ae2.crafting.inv.ChildCraftingSimulationState;
import ae2.crafting.inv.CraftingSimulationDiff;
import ae2.crafting.inv.CraftingSimulationState;
import ae2.crafting.inv.NetworkCraftingSimulationState;
import ae2.debug.TileCraftingTreeTest;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.hooks.ticking.TickHandler;
import ae2.me.service.CraftingService;
import ae2.util.CollectionLoops;
import com.google.common.base.Stopwatch;
import com.google.common.cache.Cache;
import java.util.concurrent.Semaphore;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayFIFOQueue;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.item.ItemStack;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;
import java.lang.management.ManagementFactory;
import java.util.Collection;
import java.util.List;
import java.util.Iterator;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import java.util.Map;
import java.util.RandomAccess;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import static ae2.crafting.PlanningAmounts.accumulatePatternNet;
import static ae2.crafting.PlanningAmounts.computePatternInputCount;
import static ae2.crafting.PlanningAmounts.computePatternOutputCount;
import static ae2.crafting.PlanningAmounts.divideCeil;
import static ae2.crafting.PlanningAmounts.increasedCounterTargets;
import static ae2.crafting.PlanningAmounts.mergeCounterMaximum;
import static ae2.crafting.PlanningAmounts.positiveCounterDelta;
import static ae2.crafting.PlanningAmounts.setDelta;
import static ae2.crafting.PlanningAmounts.snapshotSet;

public class CraftingCalculation implements TickHandler.CraftingJob {
    final LocalCraftingPlanner localPlanner = new LocalCraftingPlanner(this);

    private static final ThreadLocal<CraftingCalculation> ACTIVE_CALCULATION = new ThreadLocal<>();
    private static final int MAX_LOCAL_REPLANS = 1_000_000;
    static final int MAX_GRAPH_REPLANS = 256;
    static final int ALTERNATIVE_ROUNDS = 4;
    static final int PARTIAL_ALTERNATIVE_ATTEMPTS = 16;
    static final int PARTIAL_ALTERNATIVE_MAX_NODES = 625;
    /**
     * How many root crafts of a cycle are tried before falling back to the batch in which every craft divides evenly,
     * see {@link #getCycleBatchRuns}.
     */
    private static final long MAX_CYCLE_BATCH_SEARCH = 1024;
    final CraftingRoute route;
    final ICraftingSimulationRequester simRequester;
    final ICraftingService craftingService;
    final NetworkCraftingSimulationState networkInv;
    boolean customInventorySubset;
    private final World level;
    final Set<CraftingPlan> plansKnownToRun = new ReferenceOpenHashSet<>();
    final KeyCounter recursiveMissingSeeds = KeyCounter.checked();
    private final Object monitor = new Object();
    private final CraftingPerformanceListener performanceListener;
    final CraftingAttemptMetrics attemptMetrics = new CraftingAttemptMetrics();
    private final Reference2ObjectOpenHashMap<IPatternDetails, CraftingPatternStructure> patternStructures = new Reference2ObjectOpenHashMap<>();
    private volatile long tickDeadline;
    private final Semaphore tickSignal = new Semaphore(0);
    private static final int CLOCK_INTERVAL = 64;
    final AEKey output;
    private final ObjectArrayList<AEKey> requestStack = new ObjectArrayList<>();
    private final ObjectArrayList<AEKey> availabilityStack = new ObjectArrayList<>();
    private final List<TimingFrame> timingStack = new ObjectArrayList<>();
    Map<AEKey, List<IPatternDetails>> patternCache = new Object2ObjectOpenHashMap<>();
    private @Nullable Object2ObjectOpenHashMap<AEKey, CraftBranchFailure> unavailableReasons;
    private final Map<IPatternDetails, AEKey2LongMap> expandedPatternNetOutputCache = new Reference2ObjectOpenHashMap<>();
    private final Map<IPatternDetails, AEKey2LongMap> patternOutputCountCache = new Reference2ObjectOpenHashMap<>();
    private final Map<IPatternDetails, AEKey2LongMap> patternInputCountCache = new Reference2ObjectOpenHashMap<>();
    private final Map<IPatternDetails, Map<AEKey, RecursivePatternBatch>> recursivePatternBatchCache =
        new Reference2ObjectOpenHashMap<>();
    private final Reference2BooleanOpenHashMap<IPatternDetails> positiveRecursiveNetCache =
        new Reference2BooleanOpenHashMap<>();
    final Set<AEKey> realSeededRecursiveRequests = new ObjectOpenHashSet<>();
    final Set<AEKey> realRecursiveSeeds = new ObjectOpenHashSet<>();
    final Set<AEKey> realSeededRecursiveKeys = new ObjectOpenHashSet<>();
    private final @Nullable Cache<Object, Object> memoCache;
    // Whether the memo cache can hold anything at all: recording a result copies the whole simulation state
    private final boolean memoCacheEnabled;
    final Set<AEKey> recursiveFinalOutputInputs = new ObjectOpenHashSet<>();
    final KeyCounter recursiveReserveCandidates = KeyCounter.checked();
    private final List<ICraftingProvider> temporaryProviders;
    private final long recursiveIngredientReserveAmount;
    // The initially requested amount of "output", may be reduced depending on the strategy used
    final long requestedAmount;
    final CalculationStrategy strategy;
    private final long craftingSessionEpoch;
    private final List<CraftAttempt> attempts = AELog.isCraftingLogEnabled() ? new ObjectArrayList<>() : null;
    private final Map<IAssemblerPattern, CraftingAssemblerSimulation> assemblerSimulations = new Reference2ObjectOpenHashMap<>(0);
    private final Map<IPatternDetails, List<ItemStack>> defaultRemainders = new Reference2ObjectOpenHashMap<>();
    AEKey2LongMap boundaryCapacities = new AEKey2LongMap.OpenHashMap();
    final PlanningPolicy.Limits limits;
    private final PlanningPolicy planningPolicy;

    public boolean cyclesEnabled() { return limits.cycles(); }
    private long remainingFrameBudget;
    private long sliceFloor;

    /** The VM charges the first transition. Nested transitions consume only the remaining grant. */
    boolean continueComponent() throws InterruptedException {
        if (capturedEmitters == null || remainingFrameBudget <= sliceFloor || Thread.currentThread() != workerThread)
            return false;
        if (cancelled || Thread.currentThread().isInterrupted()) throw new InterruptedException();
        handlePausing();
        return true;
    }

    void beginPublication(long budget) { remainingFrameBudget = budget; }

    public long unspentOperations() { return remainingFrameBudget; }

    long remainingFrameBudget() {
        if (remainingFrameBudget <= 0) throw new CraftingRequests.BudgetExceeded();
        return remainingFrameBudget;
    }

    PlanningSession.State advanceLocal(PlanningSession<?, ?> session) throws InterruptedException {
        session.limitCycles(limits.cycles());
        checkPause();
        // checkPause samples worker CPU time at the same interval as the outer planner.
        remainingFrameBudget();
        long before = session.operations();
        var state = session.step(1);
        remainingFrameBudget -= session.operations() - before;
        if (state == PlanningSession.State.BUDGET_EXHAUSTED) throw new CraftingRequests.BudgetExceeded();
        return state;
    }

    @Nullable AEKey stalledMaterial;
    KeyCounter missing = KeyCounter.checked();
    private long limitDeadline = Long.MAX_VALUE;
    private int limitChecks;
    boolean limitExceeded;
    boolean tryingAlternatives;
    // Published under monitor. The worker stays parked until the tick thread finishes this callback.
    private @Nullable MainThreadTask<?> mainThreadTask;
    private int localReplans;
    Reference2LongOpenHashMap<IPatternDetails> minimumPatternCrafts = new Reference2LongOpenHashMap<>();
    private @Nullable Map<AEKey, List<IPatternDetails>> additionalPatternsByOutput;
    boolean memoReplayEnabled = true;
    @Nullable CraftingGraph graph;
    boolean simulate = false;
    boolean allowMissing = false;
    private int missingSuppression = 0;
    private volatile boolean running;
    private boolean done = false;
    private volatile boolean cancelled = false;
    @Nullable
    private volatile Thread workerThread;
    private int incTime = Integer.MAX_VALUE;
    private long workerPausedNanos;
    private long callbackWaitNanos;

    long workerPausedNanos() { return workerPausedNanos; }
    long callbackWaitNanos() { return callbackWaitNanos; }
    private long workerPauses;
    private int maxRequestDepth = 0;
    long intermediateFinalOutputAmount = 0;
    int recursiveMissingSeedSuppression = 0;
    @Nullable
    private KeyCounter reserveProtectedMissingSeeds = null;
    private boolean applyingRecursiveIngredientReserve = false;
    private boolean usedCraftingTreeTestPattern;

    public CraftingCalculation(World level, IGrid grid, ICraftingSimulationRequester simRequester,
                               GenericStack output, CalculationStrategy strategy,
                               Object sharedMemoCache) {
        this(level, grid, simRequester, output, strategy, createPerformanceListener(), sharedMemoCache);
    }

    CraftingCalculation(World level, IGrid grid, ICraftingSimulationRequester simRequester,
                        GenericStack output, CalculationStrategy strategy,
                        CraftingPerformanceListener performanceListener,
                        @Nullable Object sharedMemoCache) {
        this(level, grid, simRequester, output, strategy, performanceListener, sharedMemoCache,
            TickHandler.instance().getCraftingSessionEpoch(), null);
    }

    CraftingCalculation(World level, IGrid grid, ICraftingSimulationRequester simRequester,
                        GenericStack output, CalculationStrategy strategy,
                        NetworkCraftingSimulationState inventory, long craftingSessionEpoch) {
        this(level, grid, simRequester, output, strategy, createPerformanceListener(), null,
            craftingSessionEpoch, inventory);
    }

    private CraftingCalculation(World level, IGrid grid, ICraftingSimulationRequester simRequester,
                                GenericStack output, CalculationStrategy strategy,
                                CraftingPerformanceListener performanceListener,
                                @Nullable Object sharedMemoCache, long craftingSessionEpoch,
                                @Nullable NetworkCraftingSimulationState inventory) {
        this.level = level;
        this.output = output.what();
        this.requestedAmount = output.amount();
        this.strategy = strategy;
        this.craftingSessionEpoch = craftingSessionEpoch;
        this.simRequester = simRequester;
        this.planningPolicy = simRequester.planningPolicy();
        limits = grid.getCraftingService() instanceof CraftingService service
            ? service.planningLimits() : PlanningPolicy.Limits.DEFAULT;
        if (!limits.substitutions() || !limits.cycles()) sharedMemoCache = null;
        this.remainingFrameBudget = planningPolicy.operationBudget();
        this.route = simRequester.getRoute();
        if (!route.choices().isEmpty()) sharedMemoCache = null;
        this.performanceListener = performanceListener;
        this.temporaryProviders = List.copyOf(simRequester.getAdditionalProviders());

        if (sharedMemoCache instanceof Cache) {
            @SuppressWarnings("unchecked")
            Cache<Object, Object> cache = (Cache<Object, Object>) sharedMemoCache;
            this.memoCache = cache;
        } else {
            this.memoCache = null;
        }
        this.memoCacheEnabled = sharedMemoCache instanceof Cache && memoizationCacheSize() > 0;

        var craftingService = grid.getCraftingService();
        this.craftingService = craftingService;
        this.networkInv = inventory != null ? inventory : createNetworkInventory(grid.getStorageService());
        this.recursiveIngredientReserveAmount = Math.max(0, craftingService.getRecursiveIngredientReserveAmount());

    }

    private static Map<AEKey, List<IPatternDetails>> indexAdditionalPatterns(List<IPatternDetails> additionalPatterns) {
        var patternsByOutput = new Object2ObjectOpenHashMap<AEKey, List<IPatternDetails>>();
        if (additionalPatterns instanceof RandomAccess) {
            for (int i = 0, size = additionalPatterns.size(); i < size; i++) {
                var pattern = additionalPatterns.get(i);
                var output = pattern.getPrimaryOutput();
                patternsByOutput.computeIfAbsent(output.what(), ignored -> new ObjectArrayList<>()).add(pattern);
            }
        } else {
            for (var pattern : additionalPatterns) {
                var output = pattern.getPrimaryOutput();
                patternsByOutput.computeIfAbsent(output.what(), ignored -> new ObjectArrayList<>()).add(pattern);
            }
        }
        return patternsByOutput;
    }

    private static CraftingPerformanceListener createPerformanceListener() {
        try {
            if (AEConfig.instance().isCraftingPerformanceLogEnabled()) {
                return new LoggingCraftingPerformanceListener();
            }
        } catch (IllegalStateException ignored) {
            // Tests can construct calculations before the mod configuration exists.
        }
        return CraftingPerformanceListener.NOOP;
    }

    public static boolean isCalculationThread() {
        return ACTIVE_CALCULATION.get() != null;
    }

    public static List<ItemStack> defaultRemainders(IPatternDetails pattern,
                                                    Supplier<List<ItemStack>> evaluate) {
        var calculation = ACTIVE_CALCULATION.get();
        return calculation == null ? evaluate.get()
            : calculation.defaultRemainders.computeIfAbsent(pattern, ignored -> runOnMainThread(evaluate));
    }

    /**
     * Runs thread-affine recipe code on the tick thread that is driving this calculation. Scheduling through the
     * server executor and waiting from the worker would deadlock: that tick is itself waiting in advanceUntil().
     * Outside a calculation (including inside the callback on the tick thread), execution is immediate.
     */
    public static <T> T runOnMainThread(Supplier<T> action) {
        var calculation = ACTIVE_CALCULATION.get();
        return calculation == null ? action.get() : calculation.handOff(action);
    }

    private static long workerTime() {
        var threads = ManagementFactory.getThreadMXBean();
        return threads.isCurrentThreadCpuTimeSupported() ? threads.getCurrentThreadCpuTime() : System.nanoTime();
    }

    private static long calculationLimitNanos() {
        try {
            return AEConfig.instance().getCraftingCalculationLimitNanos();
        } catch (IllegalStateException ignored) {
            return 0;
        }
    }

    /**
     * Check final per-material totals too: separate producers may each fit while their combined output does not.
     */
    static void validateAmounts(ICraftingPlan plan) {
        var validation = new Validation(plan, false);
        while (!validation.advance()) { }
    }

    /** Accumulates checked amounts across counters, including repeated outputs across recipes. */
    static final class Validation {
        final ICraftingPlan plan;
        final AEKey2LongMap.CheckedOpenHashMap required = new AEKey2LongMap.CheckedOpenHashMap();
        final AEKey2LongMap.CheckedOpenHashMap crafted = new AEKey2LongMap.CheckedOpenHashMap();
        CraftingPlan.OutputVerification verification;
        final Iterator<Iterator<Object2LongMap.Entry<AEKey>>> counters;
        Iterator<Object2LongMap.Entry<AEKey>> entries;
        Iterator<Object2LongMap.Entry<IPatternDetails>> patterns;
        Iterator<GenericStack> outputs;
        long times;

        private final boolean bound;

        Validation(ICraftingPlan plan, boolean bound) {
            this.bound = bound;
            this.plan = plan;
            counters = plan instanceof CraftingPlan concrete
                ? List.of(concrete.usedEntries(), concrete.missingEntries(), concrete.emittedEntries()).iterator()
                : List.of(plan.usedItems().iterator(), plan.missingItems().iterator(), plan.emittedItems().iterator()).iterator();
        }

        boolean advance() {
            if (entries != null && entries.hasNext()) {
                var entry = entries.next();
                required.addTo(entry.getKey(), entry.getLongValue());
            } else if (counters.hasNext()) entries = counters.next();
            else if (patterns == null) {
                if (verification == null) {
                    KeyAmounts.add(plan.finalOutput().what(), plan.finalOutput().amount(), plan.intermediateFinalOutputAmount());
                    if (bound) return true;
                    if (plan instanceof CraftingPlan concrete) verification = concrete.new OutputVerification();
                }
                if (verification != null) {
                    var result = verification.advance();
                    if (result == null) return false;
                    if (result) return true;
                }
                patterns = Object2LongMaps.fastIterator(plan.patternTimes());
            } else if (outputs != null && outputs.hasNext()) {
                var output = outputs.next();
                crafted.addTo(output.what(), KeyAmounts.multiply(output.what(), output.amount(), times));
            } else if (patterns.hasNext()) {
                var entry = patterns.next();
                times = entry.getLongValue();
                outputs = entry.getKey().getOutputs().iterator();
            } else return true;
            return false;
        }
    }

    /**
     * Checks whether a recursive seed is available. Positive-net recursive closures do not net-consume their seed, so
     * the immutable network snapshot remains authoritative even when the current local transaction has already counted
     * the seed in {@code requiredExtract}.
     */
    static boolean hasRecursiveSeedAvailability(CraftingSimulationState networkInventory,
                                                CraftingSimulationState localInventory, AEKey seed,
                                                long requiredAmount, long locallyExtractedAmount,
                                                boolean seedIsRequested) {
        long localAvailable = localInventory.getAvailableNonProducedAmount(seed);
        if (seedIsRequested) {
            localAvailable = LongMath.saturatedAdd(localAvailable, locallyExtractedAmount);
        }
        long networkAvailable = networkInventory.getOriginalAmount(seed);
        return Math.max(networkAvailable, localAvailable) >= requiredAmount;
    }

    static int memoizationCacheSize() {
        try {
            return AEConfig.instance().getMemoizationCacheSize();
        } catch (IllegalStateException ignored) {
            // Tests can construct calculations before the mod configuration exists.
            return 0;
        }
    }

    public long minimumCrafts(IPatternDetails pattern) {
        return minimumPatternCrafts.getLong(pattern);
    }

    private Map<AEKey, List<IPatternDetails>> getAdditionalPatternsByOutput() {
        var result = this.additionalPatternsByOutput;
        if (result == null) {
            result = indexAdditionalPatterns(this.simRequester.getAdditionalPatterns());
            this.additionalPatternsByOutput = result;
        }
        return result;
    }

    long getPatternOutputCount(IPatternDetails pattern, AEKey what) {
        var outputsByKey = this.patternOutputCountCache.computeIfAbsent(pattern,
            ignored -> new AEKey2LongMap.OpenHashMap());
        return outputsByKey.computeIfAbsent(what, key -> computePatternOutputCount(pattern, (AEKey) key));
    }

    private long getPatternInputCount(IPatternDetails pattern, AEKey what) {
        var inputsByKey = this.patternInputCountCache.computeIfAbsent(pattern,
            ignored -> new AEKey2LongMap.OpenHashMap());
        return inputsByKey.computeIfAbsent(what, key -> computePatternInputCount(pattern, (AEKey) key));
    }

    void unavailable(AEKey what, long amount, @Nullable CraftBranchFailure reason) {
        if (reason != null) {
            if (unavailableReasons == null) unavailableReasons = new Object2ObjectOpenHashMap<>();
            unavailableReasons.put(what, reason);
        }
        missing.add(what, amount);
    }

    @Nullable CraftBranchFailure unavailableReason(AEKey what) {
        return unavailableReasons == null ? null : unavailableReasons.get(what);
    }

    public void addMissing(AEKey what, long amount) {
        if (this.realSeededRecursiveKeys.contains(what) || this.realRecursiveSeeds.contains(what)
            || hasRealSeededRecursiveRequestFor(what)) {
            return;
        }
        missing.add(what, amount);
    }

    /** Known closures restrict the index. Unknown closures pin groups without visiting their variants. */
    private NetworkCraftingSimulationState createNetworkInventory(IStorageService storage) {
        // Fetch the cached network inventory exactly once: fetching may trigger an expensive full rebuild when the
        // cache is dirty, so it must not happen once per snapshot branch.
        var cached = storage.getCachedInventory();
        long held = this.simRequester.protectedAmount();
        if (held != 0) {
            long available = cached.get(this.output);
            if (held < 0 || held > available) throw new IllegalStateException("Stale fill baseline");
        }

        var service = route.choices().isEmpty() && this.craftingService instanceof CraftingService cs ? cs : null;
        var closure = service == null ? null : service.peekSimulationClosure(this.output);

        var requestedSubset = this.simRequester.getSimulationSubset(this.output);
        customInventorySubset = requestedSubset != null;
        if (requestedSubset != null && !requestedSubset.isEmpty() && requestedSubset.size() < cached.size()) {
            // Without a remembered closure the substitution behavior is unknown, so keep the whole group of each key.
            var fuzzyKeys = closure != null ? closure.fuzzyKeysOf(requestedSubset) : Set.copyOf(requestedSubset);
            var state = new NetworkCraftingSimulationState(cached, requestedSubset, fuzzyKeys);
            state.protect(output, held);
            if (isPerformanceTrackingEnabled()) recordPerformanceCount("inventoryIndexedKeys", state.indexedKeys());
            return state;
        }

        if (cached.size() > NetworkCraftingSimulationState.SNAPSHOT_SUBSET_THRESHOLD && service != null) {
            var graph = service.peekCachedGraph(this.output);
            // A graph built without the alternative patterns of its keys cannot tell what they read
            if (graph != null && !graph.hasAlternatives()) {
                var keys = graph.getSnapshotKeys();
                // Subsetting only pays off when the graph touches fewer keys than the network holds: otherwise the
                // subset would end up copying the whole inventory anyway, on top of one fuzzy lookup per key.
                if (keys.size() < cached.size()) {
                    var fuzzyKeys = new ObjectOpenHashSet<AEKey>();
                    fuzzyKeys.addAll(keys);
                    fuzzyKeys.retainAll(graph.getFuzzyKeys());
                    var subset = new NetworkCraftingSimulationState(cached, keys, fuzzyKeys);
                    subset.protect(output, held);
                    if (isPerformanceTrackingEnabled()) recordPerformanceCount("inventoryIndexedKeys", subset.indexedKeys());
                    return subset;
                }
            }
        }
        var snapshot = new NetworkCraftingSimulationState(cached);
        snapshot.protect(output, held);
        if (isPerformanceTrackingEnabled()) recordPerformanceCount("inventoryIndexedKeys", snapshot.indexedKeys());
        return snapshot;
    }

    // Tree branches, local previews and CPU replays share deterministic recipe work, but never inventory state.
    // Identity keys keep distinct pattern adapters separate, and each calculation owns its own cache.
    CraftingAssemblerSimulation assemblerSimulation(IAssemblerPattern pattern) {
        return this.assemblerSimulations.computeIfAbsent(pattern, p -> new CraftingAssemblerSimulation(p, this.level));
    }

    public boolean canEmitFor(AEKey what) {
        return capturedEmitters == null ? this.craftingService.canEmitFor(what) : capturedEmitters.contains(what);
    }

    @Nullable
    public AEKey getFuzzyCraftable(AEKey what) {
        return getFuzzyCraftable(what, AEKeyFilter.none());
    }

    @Nullable
    public AEKey getFuzzyCraftable(AEKey what, AEKeyFilter filter) {
        return runOnMainThread(() -> this.craftingService.getFuzzyCraftable(what, filter));
    }

    public boolean hasFixedAssemblerResult(IPatternDetails pattern) {
        return !(pattern instanceof IAssemblerPattern assembler)
            || assemblerSimulation(assembler).hasFixedResultWithoutRemainders();
    }

    public boolean hasFixedFlow(IPatternDetails pattern) {
        if (patternStructure(pattern) != null) return true;
        if (PseudoPatternDetails.isPseudo(pattern) || !hasFixedAssemblerResult(pattern)) return false;
        for (var input : pattern.getInputs()) {
            if (input.match() != IPatternDetails.IInput.Match.EXACT || input.possibleInputs().length == 0) return false;
            for (var option : input.possibleInputs()) if (input.getRemainingKey(option.what()) != null) return false;
        }
        return true;
    }

    public @Nullable CraftingPatternStructure patternStructure(IPatternDetails pattern) {
        if (!pattern.supportsStaticExecution()) return null;
        if (patternStructures.containsKey(pattern)) return patternStructures.get(pattern);
        CraftingPatternStructure result;
        try {
            if (this.memoCacheEnabled && this.temporaryProviders.isEmpty()) {
                var cache = (CraftingPatternStructure.Cache) this.memoCache.asMap().computeIfAbsent(
                    CraftingPatternStructure.CACHE_KEY, ignored -> new CraftingPatternStructure.Cache());
                result = cache.get(pattern);
            } else result = CraftingPatternStructure.capture(pattern);
        } catch (ArithmeticException speculativeMetadataOverflow) {
            result = null;
        }
        patternStructures.put(pattern, result);
        return result;
    }

    public boolean hasStatefulReturns(IPatternDetails pattern) {
        for (var input : pattern.getInputs()) {
            for (var option : input.possibleInputs()) if (input.getRemainingKey(option.what()) != null) return true;
        }
        if (pattern instanceof IAssemblerPattern assembler) {
            var returned = assemblerSimulation(assembler).defaultRemainders();
            return returned == null || !returned.isEmpty();
        }
        return false;
    }

    /** A parent graph frame owns the preview until its child ledger is complete. */
    public interface Preview<T> {
        @Nullable T advance() throws InterruptedException, CraftBranchFailure;
    }

    public Preview<LocalPatternPlan> startUnit(AEKey key, List<IPatternDetails> patterns, long amount,
                                               CraftingSimulationState parent) {
        return localPlanner.new Unit(key, patterns, amount, parent);
    }

    public Preview<LocalComponentPlan> startComponent(List<CraftingGraphNode> nodes, CraftingSimulationState parent) {
        return localPlanner.new Component(nodes, parent);
    }

    Map<AEKey, List<IPatternDetails>> restrictedPatterns = Map.of();

    public List<IPatternDetails> getCraftingFor(AEKey what) {
        var restriction = restrictedPatterns.get(what);
        if (restriction != null) return restriction;
        if (capturedEmitters != null) return patternCache.getOrDefault(what, List.of());
        return this.patternCache.computeIfAbsent(what, key -> {
            var networkPatterns = this.craftingService.getCraftingFor(key);
            var additionalPatterns = this.getAdditionalPatternsByOutput().get(key);
            var patterns = new ObjectArrayList<IPatternDetails>(networkPatterns.size()
                + (additionalPatterns == null ? 0 : additionalPatterns.size()));
            if (networkPatterns instanceof List<?> networkPatternList && networkPatternList instanceof RandomAccess) {
                for (int i = 0, size = networkPatternList.size(); i < size; i++) {
                    var pattern = (IPatternDetails) networkPatternList.get(i);
                    patterns.add(pattern);
                    if (TileCraftingTreeTest.isCraftingTreeTestPattern(pattern)) {
                        this.usedCraftingTreeTestPattern = true;
                    }
                }
            } else {
                for (var pattern : networkPatterns) {
                    patterns.add(pattern);
                    if (TileCraftingTreeTest.isCraftingTreeTestPattern(pattern)) {
                        this.usedCraftingTreeTestPattern = true;
                    }
                }
            }
            if (additionalPatterns != null) {
                for (int i = 0, iLimit = additionalPatterns.size(); i < iLimit; i++) {
                    var pattern = additionalPatterns.get(i);
                    patterns.add(pattern);
                    if (TileCraftingTreeTest.isCraftingTreeTestPattern(pattern)) {
                        this.usedCraftingTreeTestPattern = true;
                    }
                }
            }
            if (!limits.substitutions()) patterns.removeIf(pattern -> !limits.permits(PseudoPatternDetails.unwrap(pattern)));
            return patterns;
        });
    }

    /** Cached graph candidates include secondary outputs absent from the direct lookup. */
    final class MissingProducers {
        final Set<IPatternDetails> result = new ObjectOpenHashSet<>();
        private final Set<IPatternDetails> known = new ObjectOpenHashSet<>();
        private final CraftingPlan missing;
        private final Iterator<Object2LongMap.Entry<AEKey>> entries;
        private Iterator<Map.Entry<AEKey, List<IPatternDetails>>> cached;
        private Iterator<List<IPatternDetails>> restricted;
        private Iterator<CraftingGraphNode> nodes;
        private Iterator<IPatternDetails> candidates = java.util.Collections.emptyIterator();
        private Iterator<IPatternDetails> patterns;

        MissingProducers(CraftingPlan missing) {
            this.missing = missing;
            entries = missing.missingEntries();
        }

        boolean advance() {
            if (candidates.hasNext()) {
                (cached == null ? result : known).add(candidates.next());
            } else if (entries.hasNext()) {
                var entry = entries.next();
                if (entry.getLongValue() > 0) candidates = getCraftingFor(entry.getKey()).iterator();
            } else if (cached == null) {
                cached = patternCache.entrySet().iterator();
                restricted = restrictedPatterns.values().iterator();
                nodes = graph == null ? java.util.Collections.emptyIterator() : graph.getAllNodes().iterator();
            } else if (cached.hasNext()) {
                var entry = cached.next();
                if (!restrictedPatterns.containsKey(entry.getKey())) candidates = entry.getValue().iterator();
            } else if (restricted.hasNext()) candidates = restricted.next().iterator();
            else if (nodes.hasNext()) candidates = nodes.next().getPatternCandidates().iterator();
            else if (patterns == null) patterns = known.iterator();
            else if (patterns.hasNext()) {
                var pattern = patterns.next();
                for (var output : pattern.getOutputs()) {
                    if (missing.missingAmount(output.what()) > 0) {
                        result.add(pattern);
                        break;
                    }
                }
                if (!result.contains(pattern) && pattern instanceof IAssemblerPattern assembler) {
                    var returned = assemblerSimulation(assembler).defaultRemainders();
                    if (returned != null) for (var output : returned) {
                        if (missing.missingAmount(output.getKey()) > 0) {
                            result.add(pattern);
                            break;
                        }
                    }
                }
            } else return true;
            return false;
        }
    }

    private void startPerformanceListener() {
        if (this.performanceListener.isEnabled()) {
            this.performanceListener.start(this.output, this.requestedAmount);
        }
    }

    private ICraftingPlan computePlan() throws InterruptedException {
        var program = new GraphCraftingPlanner(this);
        try {
            CraftingPlan result;
            while ((result = program.advance()) == null) handlePausing();
            return result;
        } finally {
            program.discard();
        }
    }

    List<InputTemplate> collectValidTemplates(Iterable<InputTemplate> templates) {
        ObjectArrayList<InputTemplate> collected = null;
        for (var template : templates) {
            if (collected == null) collected = new ObjectArrayList<>(1);
            collected.add(template);
        }
        return collected == null ? List.of() : collected;
    }

    /**
     * Executes one already planned compatibility unit after its graph boundaries have been produced.
     */
    public void commitLocalPattern(LocalPatternPlan plan, CraftingSimulationState inventory) {
        plan.commit(this, inventory);
    }

    public void recordLocalReplan() {
        if (++this.localReplans > MAX_LOCAL_REPLANS) {
            throw new IllegalStateException("Local crafting replan limit exceeded: " + MAX_LOCAL_REPLANS);
        }
        this.attemptMetrics.recordLocalReplan();
        recordPerformanceCount("localReplans", 1);
    }

    public CraftingAttemptMetrics getAttemptMetrics() {
        return this.attemptMetrics;
    }

    public void handlePausing() throws InterruptedException {
        if (capturedEmitters != null && Thread.currentThread() == workerThread) {
            remainingFrameBudget = remainingFrameBudget() - 1;
        }
        checkPause();
    }

    private void checkPause() throws InterruptedException {
        // Standalone graph inspection has no scheduler to issue a grant.
        if (!managed && workerThread == null) {
            if (cancelled || Thread.interrupted()) throw new InterruptedException();
            return;
        }
        if (this.limitDeadline != Long.MAX_VALUE && (++this.limitChecks & 1023) == 0
            && Thread.currentThread() == this.workerThread && workerTime() > this.limitDeadline) {
            this.limitExceeded = true;
            throw new CraftingCalculationFailure(PlayerMessages.CraftingTooLong);
        }
        if (independent) {
            if (cancelled || Thread.currentThread().isInterrupted()) throw new InterruptedException();
            return;
        }
        if (this.incTime > Math.min(CLOCK_INTERVAL, AEConfig.CRAFTING.craftingCalculationPausingInterval)) {
            this.incTime = 0;

            if (running && System.nanoTime() < tickDeadline && !cancelled && !Thread.currentThread().isInterrupted()) {
                return;
            }
            synchronized (this.monitor) {
                if (this.running && System.nanoTime() >= tickDeadline) {
                    this.running = false;
                    tickSignal.release();
                }

                if (!this.running) {
                    AELog.craftingDebug("crafting job will now sleep");

                    long pauseStart = System.nanoTime();
                    this.workerPauses++;
                    try {
                        while (!this.cancelled) {
                            if (running && System.nanoTime() < tickDeadline) break;
                            if (running) {
                                running = false;
                                tickSignal.release();
                            }
                            this.monitor.wait();
                        }
                    } finally {
                        this.workerPausedNanos += System.nanoTime() - pauseStart;
                    }

                    if (this.cancelled) {
                        throw new InterruptedException("Crafting calculation cancelled");
                    }

                    AELog.craftingDebug("crafting job now active");
                }
            }

            if (this.cancelled || Thread.interrupted()) {
                throw new InterruptedException();
            }
        }
        this.incTime++;
    }

    private void finish() {
        synchronized (this.monitor) {
            this.running = false;
            this.done = true;
            tickSignal.release();
            this.monitor.notifyAll();
        }
        if (!managed) TickHandler.instance().unregisterCraftingSimulation(this.level, this);
    }

    public void cancel() {
        Thread thread;
        synchronized (this.monitor) {
            if (this.done) {
                return;
            }
            this.cancelled = true;
            this.running = false;
            tickSignal.release();
            this.monitor.notifyAll();
            thread = this.workerThread;
        }
        if (thread != null) {
            thread.interrupt();
        }
    }

    public boolean isSimulation() {
        return this.simulate;
    }

    boolean canUseMissingItems() {
        return (this.simulate || this.allowMissing) && this.missingSuppression == 0;
    }

    String describeMissingPolicy() {
        return "simulate=" + this.simulate + ", allowMissing=" + this.allowMissing
            + ", missingSuppressionDepth=" + this.missingSuppression;
    }

    void pushMissingSuppression() {
        this.missingSuppression++;
    }

    void popMissingSuppression() {
        this.missingSuppression--;
    }

    boolean isRequesting(AEKey what) {
        Object[] requestStackElements = this.requestStack.elements();
        for (int i = 0, iLimit = this.requestStack.size(); i < iLimit; i++) {
            if (requestStackElements[i].equals(what)) {
                return true;
            }
        }
        return false;
    }

    boolean isCheckingAvailability(AEKey what) {
        Object[] availabilityStackElements = this.availabilityStack.elements();
        for (int i = 0, iLimit = this.availabilityStack.size(); i < iLimit; i++) {
            if (availabilityStackElements[i].equals(what)) {
                return true;
            }
        }
        return false;
    }

    void pushRequest(AEKey what) {
        this.requestStack.add(what);
        this.maxRequestDepth = Math.max(this.maxRequestDepth, this.requestStack.size());
    }

    void popRequest() {
        this.requestStack.removeLast();
    }

    @Nullable
    AEKey getCurrentRequestKey() {
        return this.requestStack.isEmpty() ? null : this.requestStack.getLast();
    }

    void pushAvailabilityCheck(AEKey what) {
        this.availabilityStack.add(what);
    }

    void popAvailabilityCheck() {
        this.availabilityStack.removeLast();
    }

    private Set<AEKey> capturedEmitters;
    private RecipeDefinitions capturedMaterials;

    public void bindMaterials(RecipeDefinitions materials) {
        if (capturedMaterials != null) throw new IllegalStateException("Materials already bound");
        capturedMaterials = materials;
    }

    public RecipeDefinitions materialsFor(AEKey root) {
        return capturedMaterials != null && restrictedPatterns.isEmpty() && capturedMaterials.key(0).equals(root)
            ? capturedMaterials : null;
    }
    private CraftingPlan proof;
    private boolean managed;
    private boolean independent;

    /** A sealed exact graph needs no tick grant. World callbacks still rendezvous on the owner thread. */
    void releaseSnapshotWorker() {
        if (!managed) throw new IllegalStateException("Unowned snapshot");
        independent = true;
    }

    /** Only called after the capture worker handed an unfinished snapshot back to the owner. */
    void requireTickGrant() { independent = false; }

    private WorkerTrace workerTrace;

    public WorkerTrace workerTrace() { return workerTrace; }

    public void workerPhase(WorkerTrace.Phase phase) {
        if (workerTrace != null) workerTrace.transition(phase, workerPausedNanos, callbackWaitNanos, 0);
    }

    public WorkerTrace.EdgeReads edgeReads() {
        return workerTrace == null ? null : workerTrace.edgeReads();
    }

    public void graphStage(String phase) {
        if (workerTrace != null) workerTrace.stage(phase, workerPausedNanos + callbackWaitNanos);
    }

    void startTrace(WorkerTrace trace) { workerTrace = trace; }

    void finishTrace(long operations) {
        if (workerTrace != null) workerTrace.finish(operations, workerPausedNanos, callbackWaitNanos, workerPauses);
    }

    void publishing(long operations) {
        if (workerTrace != null)
            workerTrace.transition(WorkerTrace.Phase.PUBLISH, workerPausedNanos, callbackWaitNanos, operations);
    }

    void manageByRequest() { managed = true; }

    /** Between VM slices only the tick clock is checked. The VM owns the operation budget. */
    void yieldRequest() throws InterruptedException {
        incTime = Integer.MAX_VALUE;
        checkPause();
    }

    private GraphCraftingPlanner program;
    private Repair finalRepair;
    private Settlement settlement;

    public PlanningSession.Component<AEKey, IPatternDetails> advanceComponent(
            Map<AEKey, List<IPatternDetails>> sources, Set<AEKey> emitters, long budget, long slice) {
        remainingFrameBudget = budget;
        sliceFloor = budget - slice;
        capturedEmitters = emitters;
        patternCache = sources;
        try {
            if (settlement != null) {
                var component = settlement.advance();
                if (component != null) settlement = null;
                return component;
            }
            if (finalRepair == null) {
                if (program == null) program = new GraphCraftingPlanner(this);
                var candidate = program.advance();
                if (candidate != null) {
                    workerPhase(WorkerTrace.Phase.VALIDATE);
                    finalRepair = new Repair(candidate);
                    program = null;
                }
                return null;
            }
            if (workerTrace != null) {
                workerTrace.validation++;
                workerTrace.check(switch (finalRepair.phase) {
                    case REPLAY -> WorkerTrace.Check.REPLAY;
                    case COMPACT -> WorkerTrace.Check.COMPACT;
                    case PRUNE -> WorkerTrace.Check.PRUNE;
                    default -> WorkerTrace.Check.CHECK;
                });
            }
            var completed = performanceListener.isEnabled() ? timed("repair-plan", finalRepair::advance) : finalRepair.advance();
            if (completed != null) {
                if (workerTrace != null) workerTrace.check(null);
                workerPhase(WorkerTrace.Phase.LEDGER);
                finalRepair = null;
                proof = completed;
                settlement = new Settlement();
            }
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.CancellationException();
        }
    }

    private final class Settlement {
        final List<PlanningSession.Step<IPatternDetails>> steps = new ObjectArrayList<>();
        // The graph proof already owns all counts. Only an explicit route consumes per-pattern steps.
        final Iterator<Object2LongMap.Entry<IPatternDetails>> patterns = route.choices().isEmpty()
            ? java.util.Collections.emptyIterator() : Object2LongMaps.fastIterator(proof.patternTimes());
        final Map<AEKey, Long> used = new Object2ObjectOpenHashMap<>();
        final Map<AEKey, Long> emitted = new Object2ObjectOpenHashMap<>();
        final Map<AEKey, Long> missing = new Object2ObjectOpenHashMap<>();
        final Iterator<Iterator<Object2LongMap.Entry<AEKey>>> counters = List.of(proof.usedEntries(), proof.emittedEntries(), proof.missingEntries()).iterator();
        final Iterator<Map<AEKey, Long>> destinations = List.of(used, emitted, missing).iterator();
        Iterator<Object2LongMap.Entry<AEKey>> entries;
        Map<AEKey, Long> destination;

        PlanningSession.Component<AEKey, IPatternDetails> advance() {
            if (patterns.hasNext()) {
                var entry = patterns.next();
                steps.add(new PlanningSession.Step<>(entry.getKey(), entry.getLongValue()));
            } else if (entries != null && entries.hasNext()) {
                var entry = entries.next();
                destination.put(entry.getKey(), entry.getLongValue());
            } else if (counters.hasNext()) {
                entries = counters.next();
                destination = destinations.next();
            } else return new PlanningSession.Component<>(used, emitted, missing, steps,
                proof.finalOutput().amount(), proof.multiplePaths());
            return null;
        }
    }

    CraftingPlan proof() { return proof; }

    ICraftingPlan run() throws InterruptedException {
        return runScheduled(this::solveGraph);
    }

    private ICraftingPlan solveGraph() throws InterruptedException {
        var plan = timed("compute-plan", this::computePlan);
        if (plan instanceof CraftingPlan candidate) {
            var repair = new Repair(candidate);
            return timed("repair-plan", () -> {
                CraftingPlan result;
                while ((result = repair.advance()) == null) handlePausing();
                return result;
            });
        }
        validateAmounts(plan);
        return plan;
    }

    ICraftingPlan runScheduled(InterruptibleSupplier<ICraftingPlan> request) throws InterruptedException {
        this.workerThread = Thread.currentThread();
        ACTIVE_CALCULATION.set(this);
        long limit = calculationLimitNanos();
        if (limit > 0) {
            this.limitDeadline = LongMath.saturatedAdd(workerTime(), limit);
        }
        long calculationStart = System.nanoTime();
        try {
            startPerformanceListener();
            if (!managed && !TickHandler.instance().registerCraftingSimulation(this.level, this, this.craftingSessionEpoch)) {
                throw new InterruptedException("Crafting calculation session is closed");
            }
            this.handlePausing();
            if (workerTrace != null) workerTrace.initialWait = workerPausedNanos;
            ICraftingPlan plan;
            long planningNanos;
            long performanceLoggingNanos;
            try {
                plan = request.get();
            } finally {
                // Include the final repair in the summary, while keeping the actual log write outside it.
                planningNanos = System.nanoTime() - calculationStart;
                recordPerformanceStage("worker-paused", this.workerPausedNanos);
                recordPerformanceCount("workerPauses", this.workerPauses);
                long loggingStart = System.nanoTime();
                finishPerformanceListener(planningNanos);
                performanceLoggingNanos = System.nanoTime() - loggingStart;
            }
            this.logCraftingJob(plan);
            if (this.usedCraftingTreeTestPattern) {
                long elapsedNanos = System.nanoTime() - calculationStart;
                AELog.info(
                    "Crafting tree test completed output=%s requested=%d time=%d ms (%d us) "
                        + "planning=%d us performanceLogging=%d us workerPaused=%d us pauses=%d "
                        + "treeDepth=%d treeNodeCount=%d patternNodeCount=%d maxRequestDepth=%d",
                    this.output,
                    this.requestedAmount,
                    TimeUnit.NANOSECONDS.toMillis(elapsedNanos),
                    TimeUnit.NANOSECONDS.toMicros(elapsedNanos),
                    TimeUnit.NANOSECONDS.toMicros(planningNanos),
                    TimeUnit.NANOSECONDS.toMicros(performanceLoggingNanos),
                    TimeUnit.NANOSECONDS.toMicros(this.workerPausedNanos),
                    this.workerPauses,
                    this.getTreeDepth(),
                    this.getTreeNodeCount(),
                    this.getPatternNodeCount(),
                    this.getMaxRequestDepth());
            }
            return plan;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw ex;
        } catch (CraftingRequests.BudgetExceeded exhausted) {
            if (limitDeadline == Long.MAX_VALUE) throw exhausted;
            limitExceeded = true;
            throw new CraftingCalculationFailure(PlayerMessages.CraftingTooLong);
        } catch (AmountOverflowException overflow) {
            AELog.error("Crafting quantity overflow: output=%s requested=%d material=%s amount=%s limit=%d",
                this.output, this.requestedAmount, overflow.getKey(), overflow.getAmount(), Long.MAX_VALUE);
            throw new CraftingAmountOverflow(overflow);
        } catch (CraftingCalculationFailure ex) {
            // An expected outcome the player is told about, not worth a stack trace in the log
            throw ex;
        } catch (Exception ex) {
            AELog.info(ex, "Exception during crafting calculation.");
            throw new RuntimeException(ex);
        } finally {
            if (program != null) program.discard();
            program = null;
            finalRepair = null;
            settlement = null;
            ACTIVE_CALCULATION.remove();
            this.finish();
            this.workerThread = null;
        }
    }

    /** The same repair program verifies graph probes, alternative branches and the published result. */
    final class Repair {
        enum Phase { STOCK, COPY_USED, COPY_MISSING, VALIDATE, REASONS, RINGS, REPLAY, SELECT, CONVERT,
                     COMPACT, VERIFY, PRUNE }

        private CraftingPlan plan;
        private Phase phase = Phase.STOCK;
        private Iterator<Object2LongMap.Entry<AEKey>> entries, copy;
        private KeyCounter used, missing;
        private CraftingPlan.Revision revision;
        private Validation validation;
        private CraftingCpuReplay.Proof replay;
        private int component;
        private CraftingStockConversion conversion;
        private CraftingPlanCompactor.Repair compactor;
        private CraftingPlanPruner.Cursor pruning;

        Repair(CraftingPlan plan) {
            this.plan = plan;
            entries = plan.usedEntries();
        }

        CraftingPlan advance() throws InterruptedException {
            switch (phase) {
                case STOCK -> {
                    if (!entries.hasNext()) {
                        if (used != null) {
                            if (revision == null) revision = plan.new Revision(used, null, missing, plan.patternTimes(),
                                CraftingCalculation.this);
                            var repaired = revision.advance();
                            if (repaired == null) break;
                            plan = repaired;
                        }
                        validation = new Validation(plan, managed && this == finalRepair
                            && plansKnownToRun.contains(plan) && plan.hasBoundCounts());
                        phase = Phase.VALIDATE;
                        break;
                    }
                    var entry = entries.next();
                    long available = getNetworkAmount(entry.getKey());
                    if (entry.getLongValue() <= available) break;
                    if (used == null) {
                        used = KeyCounter.checked();
                        missing = KeyCounter.checked();
                        copy = plan.usedEntries();
                        phase = Phase.COPY_USED;
                    }
                    used.set(entry.getKey(), available);
                    missing.add(entry.getKey(), entry.getLongValue() - available);
                }
                case COPY_USED, COPY_MISSING -> {
                    if (copy.hasNext()) {
                        var entry = copy.next();
                        if (phase == Phase.COPY_MISSING) missing.add(entry.getKey(), entry.getLongValue());
                        else if (missing.get(entry.getKey()) == 0) used.add(entry.getKey(), entry.getLongValue());
                    } else if (phase == Phase.COPY_USED) {
                        phase = Phase.COPY_MISSING;
                        copy = plan.missingEntries();
                    } else phase = Phase.STOCK;
                }
                case VALIDATE -> {
                    if (!validation.advance()) break;
                    validation = null;
                    entries = plan.missingEntries();
                    phase = plansKnownToRun.contains(plan) ? Phase.SELECT : Phase.REASONS;
                }
                case REASONS -> {
                    if (unavailableReasons == null || !entries.hasNext()) phase = Phase.RINGS;
                    else if (unavailableReasons.containsKey(entries.next().getKey())) phase = Phase.REPLAY;
                }
                case RINGS -> {
                    if (!plan.hasGraph() || graph == null || !graph.getTopology().isCondensed()
                        || component >= graph.getTopology().getComponents().size()) phase = Phase.SELECT;
                    else {
                        var part = graph.getTopology().getComponents().get(component++);
                        var scc = part.cyclic() ? graph.getSccPlan(part.id()) : null;
                        if (scc != null && scc.ring()) phase = Phase.REPLAY;
                    }
                }
                case REPLAY -> {
                    if (replay == null) replay = new CraftingCpuReplay.Proof(plan, CraftingCalculation.this);
                    var runs = replay.advance();
                    if (runs == null) break;
                    replay = null;
                    if (runs) plansKnownToRun.add(plan);
                    phase = Phase.SELECT;
                }
                case SELECT -> {
                    if (!plansKnownToRun.contains(plan)) phase = Phase.COMPACT;
                    else if (!plan.hasMissing()) phase = Phase.PRUNE;
                    else {
                        conversion = CraftingStockConversion.start(plan, CraftingCalculation.this, false);
                        phase = Phase.CONVERT;
                    }
                }
                case CONVERT -> {
                    if (!conversion.advance()) break;
                    if (conversion.result() != null) plan = conversion.result();
                    conversion = null;
                    phase = plansKnownToRun.contains(plan) ? Phase.PRUNE : Phase.COMPACT;
                }
                case COMPACT -> {
                    if (compactor == null) compactor = new CraftingPlanCompactor.Repair(plan, CraftingCalculation.this);
                    var repaired = compactor.advance();
                    if (repaired == null) break;
                    compactor = null;
                    plan = repaired;
                    validation = new Validation(plan, false);
                    phase = Phase.VERIFY;
                }
                case VERIFY -> {
                    if (!validation.advance()) break;
                    if (!plan.hasMissing()) plansKnownToRun.add(plan);
                    validation = null;
                    phase = Phase.PRUNE;
                }
                case PRUNE -> {
                    if (tryingAlternatives) return plan;
                    if (pruning == null) pruning = new CraftingPlanPruner.Cursor(plan, CraftingCalculation.this);
                    var improved = timed("prune-plan", pruning::advance);
                    if (improved != null && improved != plan) plansKnownToRun.add(improved);
                    return improved;
                }
            }
            return null;
        }
    }

    /**
     * Required stock at the end of a conversion search, using the same policy as reserve planning.
     */
    KeyCounter recursiveReserveTargets() {
        var targets = KeyCounter.checked();
        if (this.recursiveIngredientReserveAmount > 0) {
            this.recursiveReserveCandidates.forEach((key, amount) -> targets.add(key,
                Math.min(getNetworkAmount(key), LongMath.saturatedMultiply(this.recursiveIngredientReserveAmount, amount))));
        }
        return targets;
    }

    CraftingCalculationFailure reported(CraftBranchFailure failure) {
        CraftingCalculationFailure reported;
        if (!failure.hasExplicitMessageKey()) {
            var reason = failure.getDiagnosticReason();
            reported = reason == null
                ? CraftingCalculationFailure.withDetails(PlayerMessages.CraftingMissingIngredient,
                    failure.getWhat(), Long.toString(failure.getMissingAmount()))
                : CraftingCalculationFailure.withDetails(PlayerMessages.CraftingBranchFailed,
                    failure.getWhat(), Long.toString(failure.getMissingAmount()),
                    reason);
        } else {
            reported = new CraftingCalculationFailure(failure.getLocalizedMessageKey(), failure.getCycle());
        }
        reported.initCause(failure);
        return reported;
    }

    public long getExpandedPatternNetOutput(IPatternDetails pattern, AEKey what) {
        var outputsByKey = this.expandedPatternNetOutputCache.computeIfAbsent(pattern,
            ignored -> new AEKey2LongMap.OpenHashMap());
        return outputsByKey.computeIfAbsent(what, key -> computeExpandedPatternNetOutput(pattern, (AEKey) key));
    }

    private long computeExpandedPatternNetOutput(IPatternDetails pattern, AEKey what) {
        long directOutput = getPatternOutputCount(pattern, what);
        if (directOutput <= 0) {
            return 0;
        }

        var netByKey = KeyCounter.checked();
        var includedPatterns = new ObjectOpenHashSet<IPatternDetails>();
        includedPatterns.add(pattern);
        accumulatePatternNet(netByKey, pattern);
        expandRecursiveNetClosure(netByKey, null, includedPatterns);

        return netByKey.get(what);
    }

    /**
     * Whether the fully expanded recursive closure of the pattern has any positive net output for any key. A closure
     * without any positive net can never grow the simulated inventory by crafting, so the SCC can be served natively
     * from seed inventory without falling back to a legacy transaction.
     */
    public boolean hasPositiveRecursiveNet(IPatternDetails pattern) {
        return this.positiveRecursiveNetCache.computeIfAbsent(pattern,
            this::computeHasPositiveRecursiveNet);
    }

    private boolean computeHasPositiveRecursiveNet(IPatternDetails pattern) {
        var netByKey = KeyCounter.checked();
        var includedPatterns = new ObjectOpenHashSet<IPatternDetails>();
        includedPatterns.add(pattern);
        accumulatePatternNet(netByKey, pattern);
        expandRecursiveNetClosure(netByKey, null, includedPatterns);
        for (var entry : netByKey) {
            if (entry.getLongValue() > 0) {
                return true;
            }
        }
        return false;
    }

    public RecursivePatternBatch getRecursivePatternBatch(IPatternDetails pattern, AEKey what) {
        var batchesByKey = this.recursivePatternBatchCache.computeIfAbsent(pattern,
            ignored -> new Object2ObjectOpenHashMap<>());
        return batchesByKey.computeIfAbsent(what, key -> computeRecursivePatternBatch(pattern, key));
    }

    private RecursivePatternBatch computeRecursivePatternBatch(IPatternDetails pattern, AEKey what) {
        long directOutput = getPatternOutputCount(pattern, what);
        if (directOutput <= 0) {
            return new RecursivePatternBatch(1, 0);
        }

        // Only the single-root pass is needed for SCC eligibility: a cycle that only turns positive after multiple
        // root crafts can never be native (rootTimes must be 1), so scanning further is wasted work whose result is
        // ignored by the local fallback anyway.
        boolean rootConsumesTarget = getPatternInputCount(pattern, what) > 0;
        var netByKey = KeyCounter.checked();
        var recursiveUse = new RecursiveUse(rootConsumesTarget);
        accumulatePatternNet(netByKey, pattern, 1);
        boolean expanded;
        try {
            expanded = expandRecursiveBatchNet(netByKey, what, recursiveUse);
        } catch (AmountOverflowException unavailableNativeBatch) {
            // This is a topology probe, not requested production. A losing cycle can grow its hypothetical
            // deficit without bound. Let the local planner determine the actual demand and report any overflow there.
            expanded = false;
        }
        if (!expanded) {
            return new RecursivePatternBatch(1, directOutput);
        }

        if (!recursiveUse.get()) {
            return new RecursivePatternBatch(1, directOutput);
        }

        long netOutput = netByKey.get(what);
        return new RecursivePatternBatch(1, netOutput > 0 ? netOutput : directOutput);
    }

    private void addRecursiveMissingSeed(AEKey what, long amount) {
        if (hasRealSeededRecursiveRequestFor(what)) {
            clearRecursiveMissingSeed(what);
            return;
        }
        if (this.realRecursiveSeeds.contains(what)) {
            clearRecursiveMissingSeed(what);
            return;
        }
        long existing = this.recursiveMissingSeeds.get(what);
        if (existing >= amount) {
            return;
        }

        long delta = amount - existing;
        this.recursiveMissingSeeds.add(what, delta);
    }

    /**
     * Records a seed cut resolved by the graph executor in the shared recursive bookkeeping.
     */
    public void recordGraphRecursiveSeed(AEKey recursiveRoot, AEKey what, long required, long allocated,
                                         long missing, long reserve) {
        if (missing > 0) {
            addRecursiveMissingSeed(what, missing);
        } else if (required > 0 && allocated >= required) {
            clearRecursiveMissingSeed(what);
            this.realSeededRecursiveRequests.add(recursiveRoot);
            this.realRecursiveSeeds.add(what);
            this.realSeededRecursiveKeys.add(what);
        }
        if (reserve > 0) {
            long existing = this.recursiveReserveCandidates.get(what);
            if (existing < reserve) {
                this.recursiveReserveCandidates.add(what, reserve - existing);
            }
        }
    }

    /**
     * Try another producer only for the bootstrap material, retaining the growing recipe for bulk production.
     */
    public interface Production {
        @Nullable Boolean advance() throws InterruptedException;
    }

    public Production startBootstrap(AEKey what, long amount, IPatternDetails growingPattern, CraftingSimulationState inventory) {
        return localPlanner.new Production(what, amount, growingPattern, inventory);
    }

    private void clearRecursiveMissingSeed(AEKey what) {
        this.recursiveMissingSeeds.remove(what);
        this.missing.remove(what);
    }

    private <T> T handOff(Supplier<T> action) {
        try {
            this.incTime = Integer.MAX_VALUE;
            handlePausing();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Crafting calculation cancelled");
        }
        var task = new MainThreadTask<>(action);
        boolean interrupted = false;
        synchronized (this.monitor) {
            if (this.cancelled) throw new CancellationException("Crafting calculation cancelled");
            long callbackStart = System.nanoTime();
            this.mainThreadTask = task;
            if (!independent) tickSignal.release();
            try {
                while (!task.completed) {
                    if (this.cancelled && !task.started) {
                        this.mainThreadTask = null;
                        throw new CancellationException("Crafting calculation cancelled");
                    }
                    try {
                        this.monitor.wait();
                    } catch (InterruptedException e) {
                        interrupted = true;
                        this.cancelled = true;
                        this.running = false;
                        tickSignal.release();
                        this.monitor.notifyAll();
                        // An already running callback must finish before the worker can unwind shared state.
                    }
                }
                if (this.cancelled) throw new CancellationException("Crafting calculation cancelled");
                if (task.failure instanceof RuntimeException e) throw e;
                if (task.failure instanceof Error e) throw e;
                return task.result;
            } finally {
                callbackWaitNanos += System.nanoTime() - callbackStart;
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    /** Only the active reserve instruction binds the protected seed ledger to the calculation. */
    final class Reserve {
        final CraftingSimulationState inv;
        final KeyCounter protectedSeeds = getRecursiveMissingSeedsMarker();
        final Iterator<Object2LongMap.Entry<AEKey>> entries = recursiveReserveCandidates.iterator();
        Production production;
        AEKey what;
        long deficit;

        Reserve(CraftingSimulationState inv) { this.inv = inv; }

        boolean advance() throws InterruptedException {
            if (recursiveIngredientReserveAmount <= 0) return true;
            reserveProtectedMissingSeeds = protectedSeeds;
            applyingRecursiveIngredientReserve = true;
            try {
                if (production != null) {
                    var produced = production.advance();
                    if (produced != null) {
                        if (!produced) missing.add(what, deficit);
                        production = null;
                    }
                    return false;
                }
                if (!entries.hasNext()) {
                    restoreProtectedRecursiveMissingSeeds(protectedSeeds);
                    return true;
                }
                var entry = entries.next();
                what = entry.getKey();
                if (protectedSeeds.get(what) > 0 || entry.getLongValue() <= 0) return false;
                long target = Math.min(LongMath.saturatedMultiply(recursiveIngredientReserveAmount,
                    entry.getLongValue()), inv.getOriginalAmount(what));
                if (target <= 0) return false;
                deficit = target - inv.getAvailableAmount(what);
                if (deficit <= 0) return false;
                if (getCraftingFor(what).isEmpty()) {
                    long returned = inv.returnExtractedForReserve(what, deficit);
                    if (returned > 0) missing.add(what, returned);
                } else production = localPlanner.new Production(what, deficit, null, inv);
                return false;
            } finally {
                applyingRecursiveIngredientReserve = false;
                reserveProtectedMissingSeeds = null;
            }
        }
    }

    public void mergeCalculationDelta(CalculationDelta delta) {
        this.missing.addAll(delta.missingItems());
        mergeCounterMaximum(this.recursiveMissingSeeds, delta.recursiveMissingSeeds());
        this.realSeededRecursiveRequests.addAll(delta.realSeededRecursiveRequests());
        this.realRecursiveSeeds.addAll(delta.realRecursiveSeeds());
        this.realSeededRecursiveKeys.addAll(delta.realSeededRecursiveKeys());
        this.recursiveFinalOutputInputs.addAll(delta.recursiveFinalOutputInputs());
        mergeCounterMaximum(this.recursiveReserveCandidates, delta.recursiveReserveCandidates());
        addIntermediateFinalOutput(delta.intermediateFinalOutputAmount());
    }

    public void restoreCalculationMarker(CalculationMarker marker) {
        restoreMissingItemsMarker(marker.missingItems());
        restoreRecursiveMissingSeedsMarker(marker.recursiveMissingSeeds());
        restoreRealSeededRecursiveRequestsMarker(marker.realSeededRecursiveRequests());
        restoreRealRecursiveSeedsMarker(marker.realRecursiveSeeds());
        restoreRealSeededRecursiveKeysMarker(marker.realSeededRecursiveKeys());
        this.recursiveFinalOutputInputs.clear();
        this.recursiveFinalOutputInputs.addAll(marker.recursiveFinalOutputInputs());
        this.recursiveReserveCandidates.clear();
        this.recursiveReserveCandidates.addAll(marker.recursiveReserveCandidates());
        restoreIntermediateFinalOutputMarker(marker.intermediateFinalOutputAmount());
        if (marker.reserveProtectedMissingSeeds() == null) {
            this.reserveProtectedMissingSeeds = null;
        } else {
            this.reserveProtectedMissingSeeds = KeyCounter.checked();
            this.reserveProtectedMissingSeeds.addAll(marker.reserveProtectedMissingSeeds());
        }
        this.missingSuppression = marker.missingSuppression();
        this.recursiveMissingSeedSuppression = marker.recursiveMissingSeedSuppression();
        this.applyingRecursiveIngredientReserve = marker.applyingRecursiveIngredientReserve();
    }

    /**
     * Captures calculation-global state which is not part of a {@link ChildCraftingSimulationState} diff.
     */
    public CalculationMarker createCalculationMarker() {
        var recursiveFinalOutputInputs = snapshotSet(this.recursiveFinalOutputInputs);
        var recursiveReserveCandidates = KeyCounter.checked();
        recursiveReserveCandidates.addAll(this.recursiveReserveCandidates);
        KeyCounter reserveProtectedMissingSeeds = null;
        if (this.reserveProtectedMissingSeeds != null) {
            reserveProtectedMissingSeeds = KeyCounter.checked();
            reserveProtectedMissingSeeds.addAll(this.reserveProtectedMissingSeeds);
        }
        return new CalculationMarker(
            getMissingItemsMarker(),
            getRecursiveMissingSeedsMarker(),
            getRealSeededRecursiveRequestsMarker(),
            getRealRecursiveSeedsMarker(),
            getRealSeededRecursiveKeysMarker(),
            recursiveFinalOutputInputs,
            recursiveReserveCandidates,
            getIntermediateFinalOutputMarker(),
            reserveProtectedMissingSeeds,
            this.missingSuppression,
            this.recursiveMissingSeedSuppression,
            this.applyingRecursiveIngredientReserve);
    }

    public CalculationDelta createCalculationDelta(CalculationMarker before) {
        return new CalculationDelta(
            positiveCounterDelta(before.missingItems(), this.missing),
            increasedCounterTargets(before.recursiveMissingSeeds(), this.recursiveMissingSeeds),
            setDelta(before.realSeededRecursiveRequests(), this.realSeededRecursiveRequests),
            setDelta(before.realRecursiveSeeds(), this.realRecursiveSeeds),
            setDelta(before.realSeededRecursiveKeys(), this.realSeededRecursiveKeys),
            setDelta(before.recursiveFinalOutputInputs(), this.recursiveFinalOutputInputs),
            increasedCounterTargets(before.recursiveReserveCandidates(), this.recursiveReserveCandidates),
            Math.max(0, this.intermediateFinalOutputAmount - before.intermediateFinalOutputAmount()));
    }

    private void restoreProtectedRecursiveMissingSeeds(KeyCounter protectedSeeds) {
        protectedSeeds.forEach((entryKey, entryAmount) -> {
            long current = this.recursiveMissingSeeds.get(entryKey);
            if (current < entryAmount) {
                this.recursiveMissingSeeds.add(entryKey, entryAmount - current);
            }
        });
    }

    void addRecursiveMissingSeedsToPlan() {
        this.recursiveMissingSeeds.forEach((entryKey, entryAmount) -> {
            if (hasRealSeededRecursiveRequestFor(entryKey) || this.realRecursiveSeeds.contains(entryKey)
                || this.realSeededRecursiveKeys.contains(entryKey)
                || this.missing.get(entryKey) >= entryAmount) {
                return;
            }
            this.missing.add(entryKey, entryAmount);
        });
    }

    void clearResolvedRecursiveMissingItems(CraftingSimulationState inv) {
        var keys = new ObjectArrayList<AEKey>();
        this.missing.forEach((entryKey, entryAmount) -> {
            if (this.realSeededRecursiveKeys.contains(entryKey) || this.realRecursiveSeeds.contains(entryKey)
                || hasRealSeededRecursiveRequestFor(entryKey)
                || (this.recursiveMissingSeeds.get(entryKey) <= 0
                && inv.getNetCraftedAmount(entryKey) >= entryAmount)) {
                keys.add(entryKey);
            }
        });
        for (int i = 0, iLimit = keys.size(); i < iLimit; i++) {
            this.missing.remove(keys.get(i));
        }
    }

    private void addRealSeededRecursiveKeys(KeyCounter netByKey) {
        netByKey.forEach((entryKey, entryAmount) -> {
            if (entryAmount >= 0) {
                if (isReserveProtectedMissingSeed(entryKey)) {
                    return;
                }
                this.realSeededRecursiveKeys.add(entryKey);
                clearRecursiveMissingSeed(entryKey);
            }
        });
    }

    private boolean hasRealSeededRecursiveRequestFor(AEKey seed) {
        if (isReserveProtectedMissingSeed(seed)) {
            return false;
        }
        return realSeededRecursiveKeys.contains(seed);
    }

    private boolean isReserveProtectedMissingSeed(AEKey what) {
        return this.reserveProtectedMissingSeeds != null && this.reserveProtectedMissingSeeds.get(what) > 0;
    }

    private void expandRecursiveNetClosure(KeyCounter netByKey, @Nullable Collection<AEKey> inputKeys,
                                           Set<IPatternDetails> includedPatterns) {
        // Collect all currently negative keys once, then expand each until it turns positive or has no new pattern.
        // Newly negative keys introduced by an expansion are appended to the queue, so the whole net table is only
        // scanned once instead of on every closure round.
        var pending = new ObjectArrayFIFOQueue<AEKey>();
        var queued = new ObjectOpenHashSet<AEKey>();
        netByKey.forEach((entryKey, entryAmount) -> {
            if (entryAmount < 0 && queued.add(entryKey)) {
                pending.enqueue(entryKey);
            }
        });

        while (!pending.isEmpty()) {
            var key = pending.dequeue();
            while (netByKey.get(key) < 0) {
                var patterns = this.getCraftingFor(key);
                IPatternDetails selected = null;
                for (int j = 0, size = patterns.size(); j < size; j++) {
                    var pattern = patterns.get(j);
                    if (includedPatterns.add(pattern)) {
                        selected = pattern;
                        break;
                    }
                }
                if (selected == null) {
                    break;
                }
                accumulatePatternNet(netByKey, inputKeys, selected, 1);
                netByKey.forEach((entryKey, entryAmount) -> {
                    if (entryAmount < 0 && queued.add(entryKey)) {
                        pending.enqueue(entryKey);
                    }
                });
            }
        }
    }

    private boolean expandRecursiveBatchNet(KeyCounter netByKey, AEKey target, RecursiveUse recursiveUse) {
        for (int guard = 0; guard < 128; guard++) {
            AEKey missingKey = null;
            long missingAmount = 0;
            for (var entry : netByKey) {
                if (entry.getLongValue() < 0) {
                    missingKey = entry.getKey();
                    missingAmount = LongMath.saturatedSubtract(0, entry.getLongValue());
                    break;
                }
            }

            if (missingKey == null) {
                return true;
            }

            IPatternDetails selectedPattern = null;
            long outputAmount = 0;
            var candidates = this.getCraftingFor(missingKey);
            for (int i = 0, size = candidates.size(); i < size; i++) {
                var candidate = candidates.get(i);
                outputAmount = getPatternOutputCount(candidate, missingKey);
                if (outputAmount > 0) {
                    selectedPattern = candidate;
                    break;
                }
            }

            if (selectedPattern == null) {
                return recursiveUse.get() && netByKey.get(target) > 0;
            }

            if (getPatternInputCount(selectedPattern, target) > 0) {
                recursiveUse.set();
            }
            long times = divideCeil(missingAmount, outputAmount);
            accumulatePatternNet(netByKey, selectedPattern, times);
        }

        return false;
    }

    public AEKey getOutput() {
        return output;
    }

    public KeyCounter getMissingItems() {
        return missing;
    }

    public List<ICraftingProvider> getTemporaryProviders() {
        return temporaryProviders;
    }

    public long getIntermediateFinalOutputAmount() {
        return intermediateFinalOutputAmount;
    }

    /**
     * How much of a crafting graph's crafted final output its crafts take back.
     */
    public void addGraphIntermediateFinalOutput(long amount) {
        addIntermediateFinalOutput(amount);
    }

    /**
     * How much of each recursive ingredient taken from storage the plan should leave there, in crafts of what takes it.
     */
    public long getRecursiveIngredientReserveAmount() {
        return this.recursiveIngredientReserveAmount;
    }

    void addIntermediateFinalOutput(long amount) {
        this.intermediateFinalOutputAmount = KeyAmounts.add(this.output, this.intermediateFinalOutputAmount, amount);
    }

    void addRecursiveIntermediateFinalOutput(long amount) {
        this.intermediateFinalOutputAmount = KeyAmounts.add(this.output, this.intermediateFinalOutputAmount, amount);
    }

    void addRecursiveFinalOutputInput(AEKey what) {
        this.recursiveFinalOutputInputs.add(what);
    }

    KeyCounter getAddedRecursiveMissingSeeds(KeyCounter marker) {
        return positiveCounterDelta(marker, this.recursiveMissingSeeds);
    }

    KeyCounter getClearedRecursiveMissingSeeds(KeyCounter marker) {
        return positiveCounterDelta(this.recursiveMissingSeeds, marker);
    }

    boolean isRecursiveFinalOutputInput(AEKey what) {
        return this.recursiveFinalOutputInputs.contains(what);
    }

    void addIntermediateFinalOutputInput(AEKey what, long amount) {
        if (what.equals(this.output)) {
            addIntermediateFinalOutput(amount);
        }
    }

    long getIntermediateFinalOutputMarker() {
        return this.intermediateFinalOutputAmount;
    }

    void restoreIntermediateFinalOutputMarker(long marker) {
        this.intermediateFinalOutputAmount = marker;
    }

    KeyCounter getRecursiveMissingSeedsMarker() {
        var marker = KeyCounter.checked();
        marker.addAll(this.recursiveMissingSeeds);
        return marker;
    }

    Set<AEKey> getRealSeededRecursiveRequestsMarker() {
        return snapshotSet(this.realSeededRecursiveRequests);
    }

    Set<AEKey> getRealSeededRecursiveRequestsDelta(Set<AEKey> marker) {
        return setDelta(marker, this.realSeededRecursiveRequests);
    }

    void restoreRecursiveMissingSeedsMarker(KeyCounter marker) {
        this.recursiveMissingSeeds.clear();
        this.recursiveMissingSeeds.addAll(marker);
    }

    Set<AEKey> getRealRecursiveSeedsMarker() {
        return snapshotSet(this.realRecursiveSeeds);
    }

    Set<AEKey> getRealRecursiveSeedsDelta(Set<AEKey> marker) {
        return setDelta(marker, this.realRecursiveSeeds);
    }

    void restoreRealSeededRecursiveRequestsMarker(Set<AEKey> marker) {
        this.realSeededRecursiveRequests.clear();
        this.realSeededRecursiveRequests.addAll(marker);
    }

    void addRealSeededRecursiveRequests(Collection<AEKey> requests) {
        this.realSeededRecursiveRequests.addAll(requests);
    }

    Set<AEKey> getRealSeededRecursiveKeysMarker() {
        return snapshotSet(this.realSeededRecursiveKeys);
    }

    Set<AEKey> getRealSeededRecursiveKeysDelta(Set<AEKey> marker) {
        return setDelta(marker, this.realSeededRecursiveKeys);
    }

    void restoreRealRecursiveSeedsMarker(Set<AEKey> marker) {
        this.realRecursiveSeeds.clear();
        this.realRecursiveSeeds.addAll(marker);
    }

    void addRealRecursiveSeeds(Collection<AEKey> seeds) {
        for (AEKey seed : seeds) {
            if (!isReserveProtectedMissingSeed(seed)) {
                this.realRecursiveSeeds.add(seed);
            }
        }
    }

    @Override
    public boolean advanceUntil(long deadline) {
        if (independent) {
            MainThreadTask<?> task;
            synchronized (monitor) {
                if (done || cancelled) return false;
                if (mainThreadTask == null || System.nanoTime() >= deadline) return true;
                task = mainThreadTask;
                mainThreadTask = null;
                task.started = true;
            }
            completeCallback(task);
            return !cancelled;
        }
        if (grantUntil(deadline)) return awaitGrant();
        synchronized (monitor) { return !done && !cancelled; }
    }

    /** Publish the absolute deadline before dispatch so a fast worker never waits for a second notification. */
    boolean grantUntil(long deadline) {
        synchronized (this.monitor) {
            if (this.done || this.cancelled) {
                return false;
            }

            if (deadline <= System.nanoTime()) return false;
            tickSignal.drainPermits();
            tickDeadline = deadline;
            this.running = true;

            AELog.craftingDebug("main thread is now going to sleep");

            this.monitor.notifyAll();
            return true;
        }
    }

    boolean awaitGrant() {
        while (true) {
            MainThreadTask<?> task;
            synchronized (this.monitor) {
                if (!this.running || this.cancelled) {
                    AELog.craftingDebug("main thread is now active");
                    return !this.done && !this.cancelled;
                }
                long remaining = tickDeadline - System.nanoTime();
                if (remaining <= 0) {
                    // Only the worker owns speculative state. Pending callbacks remain queued for the next tick.
                    running = false;
                    return true;
                }
                task = this.mainThreadTask;
                if (task != null) {
                    this.mainThreadTask = null;
                    task.started = true;
                }
            }
            if (task == null) {
                try {
                    tickSignal.tryAcquire(tickDeadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    cancel();
                    Thread.currentThread().interrupt();
                    return false;
                }
                continue;
            }
            completeCallback(task);
        }
    }

    /** External code runs without the monitor. Cancellation cannot unwind a started callback. */
    private void completeCallback(MainThreadTask<?> task) {
        task.execute();
        synchronized (monitor) {
            task.completed = true;
            monitor.notifyAll();
        }
    }

    void applyRecursiveMissingSeedPreview(KeyCounter clearedSeeds, KeyCounter addedSeeds) {
        clearedSeeds.forEach((entryKey, entryAmount) -> {
            if (!isReserveProtectedMissingSeed(entryKey)) {
                clearRecursiveMissingSeed(entryKey);
            }
        });
        this.recursiveMissingSeeds.addAll(addedSeeds);
    }

    void restoreRealSeededRecursiveKeysMarker(Set<AEKey> marker) {
        this.realSeededRecursiveKeys.clear();
        this.realSeededRecursiveKeys.addAll(marker);
    }

    void addRealSeededRecursiveKeys(Collection<AEKey> keys) {
        for (AEKey key : keys) {
            if (!isReserveProtectedMissingSeed(key)) {
                this.realSeededRecursiveKeys.add(key);
            }
        }
    }

    KeyCounter getMissingItemsMarker() {
        var marker = KeyCounter.checked();
        marker.addAll(this.missing);
        return marker;
    }

    void restoreMissingItemsMarker(KeyCounter marker) {
        this.missing.clear();
        this.missing.addAll(marker);
    }

    /**
     * How much of the key the network held when the calculation started.
     */
    long getNetworkAmount(AEKey what) {
        return this.networkInv.getAvailableAmount(what);
    }

    World getLevel() {
        return this.level;
    }

    void putMemoResult(MemoKey key, @Nullable MemoResult result) {
        // Only complete, independent inventory transactions reach here; side effects are checked before freezing.
        if (isMemoRecording() && result != null) this.memoCache.put(key, result);
    }

    private void logCraftingJob(ICraftingPlan plan) {
        if (AELog.isCraftingLogEnabled()) {
            StringBuilder message = new StringBuilder();
            message.append("CraftingCalculation issued by %s requesting [%dx%s] breakdown:\n".formatted(
                getActionSourceName(), this.requestedAmount, this.output));
            for (int i = 0, iLimit = this.attempts.size(); i < iLimit; i++) {
                var attempt = this.attempts.get(i);
                message.append(" - %s in %d ms\n".formatted(
                    attempt.description(), attempt.stopwatch().elapsed(TimeUnit.MILLISECONDS)));
            }
            message.append(" - final plan: %d (%d bytes)".formatted(plan.finalOutput().amount(), plan.bytes()));
            if (unavailableReasons != null) {
                for (var entry : plan.missingItems()) {
                    var reason = unavailableReason(entry.getKey());
                    if (reason != null) message.append("\n - unavailable: ").append(reason.getMessage());
                }
            }

            AELog.crafting(message.toString());
        }
    }

    private String getActionSourceName() {
        var actionSource = this.simRequester.getActionSource();
        if (actionSource != null && actionSource.player().isPresent()) {
            var player = actionSource.player().get();
            return player.toString();
        }
        if (actionSource != null && actionSource.machine().isPresent()) {
            var machineSource = actionSource.machine().get();
            var actionableNode = machineSource.getActionableNode();
            return actionableNode != null ? actionableNode.toString() : machineSource.toString();
        }
        return "[unknown source]";
    }

    public boolean hasMultiplePaths() {
        var graph = this.graph;
        return graph != null && graph.hasMultiplePaths();
    }

    int getTreeDepth() {
        return getMaxRequestDepth();
    }

    long getTreeNodeCount() {
        var graph = this.graph;
        return graph == null ? 0 : graph.getNodeCount();
    }

    long getPatternNodeCount() {
        var graph = this.graph;
        return graph == null ? 0 : graph.getPatternNodeCount();
    }

    int getMaxRequestDepth() {
        return this.maxRequestDepth;
    }

    @Nullable CraftingExecutionCache executionCache() {
        if (!this.memoCacheEnabled || !this.temporaryProviders.isEmpty()) return null;
        return (CraftingExecutionCache) this.memoCache.asMap().computeIfAbsent(
            CraftingExecutionCache.CACHE_KEY, ignored -> new CraftingExecutionCache());
    }

    long executionSession() {
        return this.craftingSessionEpoch;
    }

    public boolean isPerformanceTrackingEnabled() {
        return this.performanceListener.isEnabled();
    }

    public void recordPerformanceStage(String name, long nanos) {
        if (this.performanceListener.isEnabled()) {
            this.performanceListener.stage(name, nanos);
        }
    }

    void recordPerformanceSelfStage(String name, long nanos) {
        if (this.performanceListener.isEnabled()) {
            this.performanceListener.selfStage(name, nanos);
        }
    }

    public void recordPerformanceCount(String name, long amount) {
        if (this.performanceListener.isEnabled()) {
            this.performanceListener.count(name, amount);
        }
    }

    private void finishPerformanceListener(long nanos) {
        if (this.performanceListener.isEnabled()) {
            this.performanceListener.finish(nanos, this);
        }
    }

    <T> T timed(String name, InterruptibleSupplier<T> supplier) throws InterruptedException {
        if (!this.performanceListener.isEnabled()) {
            return supplier.get();
        }
        long start = System.nanoTime();
        this.timingStack.add(new TimingFrame());
        try {
            return supplier.get();
        } finally {
            long total = System.nanoTime() - start;
            var frame = this.timingStack.removeLast();
            if (!this.timingStack.isEmpty()) {
                this.timingStack.getLast().childNanos += total;
            }
            recordPerformanceStage(name, total);
            recordPerformanceSelfStage(name, Math.max(0, total - frame.childNanos));
        }
    }

    void runTimedCrafting(String name, CraftingRunnable runnable)
        throws InterruptedException, CraftBranchFailure {
        if (!this.performanceListener.isEnabled()) {
            runnable.run();
            return;
        }
        long start = System.nanoTime();
        this.timingStack.add(new TimingFrame());
        try {
            runnable.run();
        } finally {
            long total = System.nanoTime() - start;
            var frame = this.timingStack.removeLast();
            if (!this.timingStack.isEmpty()) {
                this.timingStack.getLast().childNanos += total;
            }
            recordPerformanceStage(name, total);
            recordPerformanceSelfStage(name, Math.max(0, total - frame.childNanos));
        }
    }

    /**
     * Whether results are kept and replayed right now. Recording one is not free, so the tree skips it otherwise.
     */
    boolean isMemoRecording() {
        return this.memoReplayEnabled && this.memoCacheEnabled;
    }

    @Nullable
    MemoResult getMemoResult(MemoKey key) {
        return isMemoRecording() ? (MemoResult) this.memoCache.getIfPresent(key) : null;
    }

    @FunctionalInterface
    interface InterruptibleSupplier<T> {
        T get() throws InterruptedException;
    }

    @FunctionalInterface
    interface CraftingRunnable {
        void run() throws InterruptedException, CraftBranchFailure;
    }

    private record CraftAttempt(String description, Stopwatch stopwatch) {
    }

    public record CalculationMarker(KeyCounter missingItems,
                                    KeyCounter recursiveMissingSeeds,
                                    Set<AEKey> realSeededRecursiveRequests,
                                    Set<AEKey> realRecursiveSeeds,
                                    Set<AEKey> realSeededRecursiveKeys,
                                    Set<AEKey> recursiveFinalOutputInputs,
                                    KeyCounter recursiveReserveCandidates,
                                    long intermediateFinalOutputAmount,
                                    @Nullable KeyCounter reserveProtectedMissingSeeds,
                                    int missingSuppression,
                                    int recursiveMissingSeedSuppression,
                                    boolean applyingRecursiveIngredientReserve) {
    }

    public record CalculationDelta(KeyCounter missingItems,
                                   KeyCounter recursiveMissingSeeds,
                                   Set<AEKey> realSeededRecursiveRequests,
                                   Set<AEKey> realRecursiveSeeds,
                                   Set<AEKey> realSeededRecursiveKeys,
                                   Set<AEKey> recursiveFinalOutputInputs,
                                   KeyCounter recursiveReserveCandidates,
                                   long intermediateFinalOutputAmount) {
    }


    public record RecursivePatternBatch(long rootTimes, long netOutput) {
    }

    private static final class RecursiveUse {
        private boolean aBoolean;

        private RecursiveUse(boolean aBoolean) {
            this.aBoolean = aBoolean;
        }

        private boolean get() {
            return this.aBoolean;
        }

        private void set() {
            this.aBoolean = true;
        }
    }

    private static final class TimingFrame {
        private long childNanos;
    }

    private static final class MainThreadTask<T> {
        private final Supplier<T> action;
        private T result;
        private Throwable failure;
        private boolean started;
        private boolean completed;

        private MainThreadTask(Supplier<T> action) {
            this.action = action;
        }

        private void execute() {
            try {
                this.result = this.action.get();
            } catch (Throwable e) {
                this.failure = e;
            }
        }
    }

    static final class MemoKey {
        private final AEKey what;
        private final @Nullable IPatternDetails.IInput input;
        private final long templateAmount;
        private final int fingerprint;
        private final int hashCode;

        private MemoKey(AEKey what, @Nullable IPatternDetails.IInput input, long templateAmount, int fingerprint) {
            this.what = what;
            this.input = input;
            this.templateAmount = templateAmount;
            this.fingerprint = fingerprint;
            this.hashCode = 31 * (31 * (31 * (31 + what.hashCode()) + System.identityHashCode(input))
                + Long.hashCode(templateAmount)) + fingerprint;
        }

        static MemoKey create(AEKey what, @Nullable IPatternDetails.IInput input, long templateAmount, CraftingCalculation job) {
            int fp = computeFingerprint(what, job);
            return new MemoKey(what, input, templateAmount, fp);
        }

        private static int computeFingerprint(AEKey what, CraftingCalculation job) {
            int fp = 0;

            var patterns = job.getCraftingFor(what);
            fp = hashCombine(fp, patterns.size());

            for (int i = 0, size = patterns.size(); i < size; i++) {
                var pattern = patterns.get(i);
                fp = hashCombine(fp, pattern.hashCode());

                var inputs = pattern.getInputs();
                fp = hashCombine(fp, inputs.length);
                for (var input : inputs) {
                    var possibleInputs = input.possibleInputs();
                    fp = hashCombine(fp, possibleInputs.length);
                    for (GenericStack possible : possibleInputs) {
                        AEKey depKey = possible.what();
                        fp = hashCombine(fp, depKey.hashCode());

                        var subPatterns = job.getCraftingFor(depKey);
                        fp = hashCombine(fp, subPatterns.isEmpty() ? 0 : 1);
                    }
                }
            }
            return fp;
        }

        private static int hashCombine(int hash, int value) {
            return 31 * hash + value;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof MemoKey other)) return false;
            return fingerprint == other.fingerprint && what.equals(other.what)
                && input == other.input && templateAmount == other.templateAmount;
        }

        @Override
        public int hashCode() {
            return hashCode;
        }
    }

    record MemoResult(CraftingSimulationDiff diff, CraftingSimulationState.InventorySnapshot inventory,
                      @Nullable KeyCounter containerItems, long baseTimes) {

        boolean isApplicable(CraftingSimulationState inv, long requestedAmount) {
            // Even an integer multiple is not linear when a dependency leaves batch surplus or returns a seed.
            return requestedAmount > 0 && requestedAmount == this.baseTimes && this.inventory.matches(inv);
        }
    }

    static final class ObjectPool<T> {
        private final ObjectArrayList<T> pool = new ObjectArrayList<>();
        private final Supplier<T> factory;
        private final int maxRetained;

        ObjectPool(Supplier<T> factory, int maxRetained) {
            this.factory = factory;
            this.maxRetained = maxRetained;
        }

        T acquire() {
            if (!pool.isEmpty()) {
                return pool.removeLast();
            }
            return factory.get();
        }

        void release(T obj) {
            if (pool.size() < this.maxRetained) pool.add(obj);
        }
    }

}
