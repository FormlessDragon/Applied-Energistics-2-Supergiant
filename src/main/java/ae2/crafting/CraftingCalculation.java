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

import ae2.api.config.Actionable;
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
import ae2.crafting.execution.CraftingSupplierLocation;
import ae2.crafting.execution.CraftingSupplierLocator;
import ae2.crafting.execution.InputTemplate;
import ae2.crafting.graph.CraftingGraph;
import ae2.crafting.graph.CraftingGraphNode;
import ae2.crafting.graph.DemandPropagation;
import ae2.crafting.graph.GraphBuilder;
import ae2.crafting.graph.GraphExecutor;
import ae2.crafting.graph.LocalBoundaryChanged;
import ae2.crafting.graph.LocalComponentPlan;
import ae2.crafting.graph.LocalDisplayFragment;
import ae2.crafting.graph.LocalPatternPlan;
import ae2.crafting.graph.SccPlan;
import ae2.crafting.inv.ChildCraftingSimulationState;
import ae2.crafting.inv.CraftingSimulationDiff;
import ae2.crafting.inv.CraftingSimulationState;
import ae2.crafting.inv.NetworkCraftingSimulationState;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.debug.TileCraftingTreeTest;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.hooks.ticking.TickHandler;
import ae2.me.service.CraftingService;
import ae2.util.CollectionLoops;

import com.google.common.base.Stopwatch;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayFIFOQueue;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2LongMap;
import it.unimi.dsi.fastutil.objects.Reference2LongMaps;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.item.ItemStack;
import net.minecraft.world.World;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.ObjLongConsumer;
import java.util.function.Supplier;

public class CraftingCalculation {
    private static final ThreadLocal<CraftingCalculation> ACTIVE_CALCULATION = new ThreadLocal<>();
    private static final int MAX_LOCAL_REPLANS = 1_000_000;
    private static final int MAX_GRAPH_REPLANS = 256;
    private static final int ALTERNATIVE_ROUNDS = 4;
    private static final int PARTIAL_ALTERNATIVE_ATTEMPTS = 16;
    /**
     * How many root crafts of a cycle are tried before falling back to the batch in which every craft divides evenly,
     * see {@link #getCycleBatchRuns}.
     */
    private static final long MAX_CYCLE_BATCH_SEARCH = 1024;
    final ICraftingService craftingService;
    private final @Nullable BatchCraftingRequest batchRequest;
    private final @Nullable String actionSourceName;
    private final NetworkCraftingSimulationState networkInv;
    private final @Nullable AEKey2LongMap batchStock;
    private final World level;
    private final Set<CraftingPlan> plansKnownToRun = new ReferenceOpenHashSet<>();
    private final KeyCounter recursiveMissingSeeds = KeyCounter.checked();
    private final Object monitor = new Object();
    private final CraftingPerformanceListener performanceListener;
    private final CraftingAttemptMetrics attemptMetrics = new CraftingAttemptMetrics();
    private final Reference2ObjectOpenHashMap<IPatternDetails, CraftingPatternStructure> patternStructures = new Reference2ObjectOpenHashMap<>();
    private final Stopwatch watch = Stopwatch.createUnstarted();
    private final AEKey output;
    private final ObjectArrayList<AEKey> requestStack = new ObjectArrayList<>();
    private final ObjectArrayList<AEKey> availabilityStack = new ObjectArrayList<>();
    private final ObjectArrayList<CraftingTreeProcess> processStack = new ObjectArrayList<>();
    private final IntArrayList processHashPrefixes = new IntArrayList();
    private final IntArrayList processHashPowers = new IntArrayList();
    private final List<TimingFrame> timingStack = new ObjectArrayList<>();
    private final Map<AEKey, ObjectList<IPatternDetails>> patternCache = new Object2ObjectOpenHashMap<>();
    private @Nullable Object2ObjectOpenHashMap<AEKey, CraftBranchFailure> unavailableReasons;
    private final Map<IPatternDetails, AEKey2LongMap> expandedPatternNetOutputCache = new Reference2ObjectOpenHashMap<>();
    private final Map<IPatternDetails, AEKey2LongMap> patternOutputCountCache = new Reference2ObjectOpenHashMap<>();
    private final Map<IPatternDetails, AEKey2LongMap> patternInputCountCache = new Reference2ObjectOpenHashMap<>();
    private final Map<IPatternDetails, Map<AEKey, RecursivePatternBatch>> recursivePatternBatchCache =
        new Reference2ObjectOpenHashMap<>();
    private final Reference2BooleanOpenHashMap<IPatternDetails> positiveRecursiveNetCache =
        new Reference2BooleanOpenHashMap<>();
    private final Map<RecursiveNetKey, RecursiveNet> recursiveNetCache = new Object2ObjectOpenHashMap<>();
    private final RecursiveNetKey recursiveNetLookup = RecursiveNetKey.mutableProbe();
    private final ObjectPool<RecursiveNetKey> recursiveNetKeyPool = new ObjectPool<>(
        RecursiveNetKey::new,
        100
    );
    private final Set<AEKey> realSeededRecursiveRequests = new ObjectOpenHashSet<>();
    private final Set<AEKey> realRecursiveSeeds = new ObjectOpenHashSet<>();
    private final Set<AEKey> realSeededRecursiveKeys = new ObjectOpenHashSet<>();
    private final Cache<Object, Object> memoCache;
    // Whether the memo cache can hold anything at all: recording a result copies the whole simulation state
    private final boolean memoCacheEnabled;
    private final Set<AEKey> recursiveFinalOutputInputs = new ObjectOpenHashSet<>();
    private final KeyCounter recursiveReserveCandidates = KeyCounter.checked();
    private final Reference2LongOpenHashMap<CraftingTreeNode> recursiveDisplayRequests = new Reference2LongOpenHashMap<>();
    private final List<ICraftingProvider> temporaryProviders;
    private final long recursiveIngredientReserveAmount;
    // The initially requested amount of "output", may be reduced depending on the strategy used
    private final long requestedAmount;
    private final CalculationStrategy strategy;
    private final long craftingSessionEpoch;
    private final List<CraftAttempt> attempts = AELog.isCraftingLogEnabled() ? new ObjectArrayList<>() : null;
    private final Map<IAssemblerPattern, CraftingAssemblerSimulation> assemblerSimulations = new Reference2ObjectOpenHashMap<>(0);
    private final Map<IPatternDetails, List<ItemStack>> defaultRemainders = new Reference2ObjectOpenHashMap<>();
    private final AEKey2LongMap boundaryCapacities = new AEKey2LongMap.OpenHashMap();
    private long localOperations;
    private long localOperationLimit;
    private @Nullable AEKey stalledMaterial;
    private KeyCounter missing = KeyCounter.checked();
    private long limitDeadline = Long.MAX_VALUE;
    private int limitChecks;
    private boolean limitExceeded;
    private boolean tryingAlternatives;
    // Published under monitor. The worker stays parked until the tick thread finishes this callback.
    private @Nullable MainThreadTask<?> mainThreadTask;
    private int localReplans;
    private @Nullable CraftingTreeNode tree;
    private Reference2LongOpenHashMap<IPatternDetails> minimumPatternCrafts = new Reference2LongOpenHashMap<>();
    private final Map<AEKey, List<IPatternDetails>> additionalPatternsByOutput;
    private @Nullable Reference2ObjectOpenHashMap<IPatternDetails, CraftingTreeProcess.MachineInfo> machineInfoCache;
    private @Nullable Reference2ObjectOpenHashMap<ICraftingProvider, CraftingSupplierLocation> machineLocationCache;
    private @Nullable IGrid machineLocationCacheGrid;
    private boolean memoReplayEnabled = true;
    private @Nullable CraftingGraph graph;
    private boolean simulate = false;
    private boolean allowMissing = false;
    private int missingSuppression = 0;
    private boolean running = false;
    private boolean done = false;
    private boolean cancelled = false;
    @Nullable
    private Thread workerThread;
    private int time = 5;
    private int incTime = Integer.MAX_VALUE;
    private long workerPausedNanos;
    private long workerPauses;
    private long mainThreadHandoffs;
    private int maxRequestDepth = 0;
    private long intermediateFinalOutputAmount = 0;
    private int recursiveMissingSeedSuppression = 0;
    @Nullable
    private KeyCounter reserveProtectedMissingSeeds = null;
    private boolean applyingRecursiveIngredientReserve = false;
    private boolean recursiveReserveBlockedByMissingSeed = false;
    private boolean localUnitMode = false;
    private @Nullable AEKey localProducedOutput;
    private @Nullable Set<AEKey> localUnitScope;
    private @Nullable KeyCounter localBoundaryDemands;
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
            TickHandler.instance().getCraftingSessionEpoch());
    }

    public CraftingCalculation(World level, IGrid grid, ICraftingSimulationRequester simRequester,
                               GenericStack output, CalculationStrategy strategy,
                               @Nullable Object sharedMemoCache, long craftingSessionEpoch) {
        this(level, grid, simRequester, output, strategy, createPerformanceListener(), sharedMemoCache,
            craftingSessionEpoch);
    }

    private CraftingCalculation(World level, IGrid grid, ICraftingSimulationRequester simRequester,
                                GenericStack output, CalculationStrategy strategy,
                                CraftingPerformanceListener performanceListener,
                                @Nullable Object sharedMemoCache, long craftingSessionEpoch) {
        this.level = level;
        this.output = output.what();
        this.requestedAmount = output.amount();
        this.strategy = strategy;
        this.craftingSessionEpoch = craftingSessionEpoch;
        // Requesters can be backed by a live terminal. Read their context before dispatching the worker.
        this.batchRequest = simRequester instanceof BatchCraftingRequest batch ? batch : null;
        this.actionSourceName = AELog.isCraftingLogEnabled() ? getActionSourceName(simRequester) : null;
        this.additionalPatternsByOutput = indexAdditionalPatterns(simRequester.getAdditionalPatterns());
        this.performanceListener = performanceListener;
        this.temporaryProviders = List.copyOf(simRequester.getAdditionalProviders());

        if (sharedMemoCache instanceof Cache) {
            @SuppressWarnings("unchecked")
            Cache<Object, Object> cache = (Cache<Object, Object>) sharedMemoCache;
            this.memoCache = cache;
        } else {
            this.memoCache = CacheBuilder.newBuilder().maximumSize(0).build();
        }
        this.memoCacheEnabled = sharedMemoCache instanceof Cache && AEConfig.instance().getMemoizationCacheSize() > 0;

        var storage = grid.getStorageService();
        var craftingService = grid.getCraftingService();
        this.craftingService = craftingService;
        this.batchStock = batchRequest != null && batchRequest.mode() == BatchCraftingRequest.Mode.PRODUCE
            ? new AEKey2LongMap.OpenHashMap(batchRequest.targets().size()) : null;
        this.networkInv = createNetworkInventory(storage, simRequester);
        this.recursiveIngredientReserveAmount = Math.max(0, craftingService.getRecursiveIngredientReserveAmount());
        this.processHashPrefixes.add(0);
        this.processHashPowers.add(1);

    }

    private static Map<AEKey, List<IPatternDetails>> indexAdditionalPatterns(List<IPatternDetails> additionalPatterns) {
        if (additionalPatterns.isEmpty()) return Map.of();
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
        return AEConfig.instance().isCraftingPerformanceLogEnabled()
            ? new LoggingCraftingPerformanceListener() : CraftingPerformanceListener.NOOP;
    }

    private static long computePatternOutputCount(IPatternDetails pattern, AEKey what) {
        long total = 0;
        var outputs = pattern.getOutputs();
        if (outputs instanceof RandomAccess) {
            for (int i = 0, size = outputs.size(); i < size; i++) {
                var output = outputs.get(i);
                if (what.matches(output)) {
                    total = KeyAmounts.add(what, total, output.amount());
                }
            }
        } else {
            for (var output : outputs) {
                if (what.matches(output)) {
                    total = KeyAmounts.add(what, total, output.amount());
                }
            }
        }
        return total;
    }

    private static long computePatternInputCount(IPatternDetails pattern, AEKey what) {
        long total = 0;
        for (var input : pattern.getInputs()) {
            var possibleInputs = input.possibleInputs();
            for (var possibleInput : possibleInputs) {
                if (what.matches(possibleInput)) {
                    total = KeyAmounts.add(what, total,
                        KeyAmounts.multiply(what, possibleInput.amount(), input.getMultiplier()));
                    break;
                }
            }
        }
        return total;
    }

    private static void accumulatePatternNet(KeyCounter netByKey, IPatternDetails pattern) {
        accumulatePatternNet(netByKey, pattern, 1);
    }

    private static void accumulatePatternNet(KeyCounter netByKey, IPatternDetails pattern, long times) {
        accumulatePatternNet(netByKey, null, pattern, times);
    }

    private static void accumulatePatternNet(KeyCounter netByKey, @Nullable Collection<AEKey> inputKeys,
                                             IPatternDetails pattern, long times) {
        var outputs = pattern.getOutputs();
        if (outputs instanceof RandomAccess) {
            for (int i = 0, size = outputs.size(); i < size; i++) {
                var output = outputs.get(i);
                netByKey.add(output.what(), KeyAmounts.multiply(output.what(), output.amount(), times));
            }
        } else {
            for (var output : outputs) {
                netByKey.add(output.what(), KeyAmounts.multiply(output.what(), output.amount(), times));
            }
        }

        for (var input : pattern.getInputs()) {
            var possibleInputs = input.possibleInputs();
            if (possibleInputs.length == 0) {
                continue;
            }
            var primaryInput = possibleInputs[0];
            var inputKey = primaryInput.what();
            long inputAmount = KeyAmounts.multiply(inputKey, primaryInput.amount(),
                KeyAmounts.multiply(inputKey, input.getMultiplier(), times));
            netByKey.add(inputKey, KeyAmounts.subtract(inputKey, 0, inputAmount));
            if (inputKeys != null) {
                inputKeys.add(inputKey);
            }
        }
    }

    private static long divideCeil(long dividend, long divisor) {
        long quotient = dividend / divisor;
        if (dividend % divisor == 0) {
            return quotient;
        }
        return quotient + 1;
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
     * server executor and waiting from the worker would deadlock: that tick is itself waiting in simulateFor().
     * Outside a calculation (including inside the callback on the tick thread), execution is immediate.
     */
    public static <T> T runOnMainThread(Supplier<T> action) {
        var calculation = ACTIVE_CALCULATION.get();
        return calculation == null ? action.get() : calculation.handOff(action);
    }

    private static Set<AEKey> keysOf(KeyCounter counter) {
        var result = new ObjectOpenHashSet<AEKey>();
        counter.forEach((entryKey, entryAmount) -> result.add(entryKey));
        return result;
    }

    private static <T> Set<T> snapshotSet(Set<T> source) {
        // Backtracking mutates the source. Non-empty markers must remain detached; empty ones need no allocation.
        return source.isEmpty() ? Set.of() : Collections.unmodifiableSet(new ObjectOpenHashSet<>(source));
    }

    private static <T> Set<T> setDelta(Set<T> before, Set<T> after) {
        Set<T> result = null;
        for (var key : after) {
            if (!before.contains(key)) {
                if (result == null) result = new ObjectOpenHashSet<>(Math.min(4, after.size()));
                result.add(key);
            }
        }
        return result == null ? Set.of() : Collections.unmodifiableSet(result);
    }

    private static KeyCounter positiveCounterDelta(KeyCounter before, KeyCounter after) {
        var result = KeyCounter.checked();
        after.forEach((entryKey, entryAmount) -> {
            long delta = entryAmount - before.get(entryKey);
            if (delta > 0) {
                result.add(entryKey, delta);
            }
        });
        return result;
    }

    private static KeyCounter increasedCounterTargets(KeyCounter before, KeyCounter after) {
        var result = KeyCounter.checked();
        after.forEach((entryKey, entryAmount) -> {
            if (entryAmount > before.get(entryKey)) {
                result.add(entryKey, entryAmount);
            }
        });
        return result;
    }

    private static void mergeCounterMaximum(KeyCounter target, KeyCounter additions) {
        additions.forEach((entryKey, entryAmount) -> {
            long current = target.get(entryKey);
            if (entryAmount > current) {
                target.add(entryKey, entryAmount - current);
            }
        });
    }

    private static long workerTime() {
        var threads = ManagementFactory.getThreadMXBean();
        return threads.isCurrentThreadCpuTimeSupported() ? threads.getCurrentThreadCpuTime() : System.nanoTime();
    }

    /**
     * Check final per-material totals too: separate producers may each fit while their combined output does not.
     */
    @SuppressWarnings("MismatchedQueryAndUpdateOfCollection")
    static void validateAmounts(ICraftingPlan plan) {
        var required = new AEKey2LongMap.CheckedOpenHashMap();
        plan.usedItems().forEach(required::addTo);
        plan.missingItems().forEach(required::addTo);
        plan.emittedItems().forEach(required::addTo);
        KeyAmounts.add(plan.finalOutput().what(), plan.finalOutput().amount(), plan.intermediateFinalOutputAmount());
        if (plan instanceof CraftingPlan concrete && concrete.hasVerifiedOutputAmounts()) return;
        var crafted = new AEKey2LongMap.CheckedOpenHashMap();
        plan.patternTimes().forEach((pattern, times) -> CollectionLoops.forEach(pattern.getOutputs(), output ->
            crafted.addTo(output.what(), KeyAmounts.multiply(output.what(), output.amount(), times))));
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

    private static boolean hasNativeRing(CraftingGraph graph) {
        var topology = graph.getTopology();
        if (!topology.isCondensed()) return false;
        for (var component : topology.getComponents()) {
            var sccPlan = component.cyclic() ? graph.getSccPlan(component.id()) : null;
            if (sccPlan != null && sccPlan.ring()) return true;
        }
        return false;
    }

    private static void extractLocalBoundaries(KeyCounter boundaries,
                                               ChildCraftingSimulationState transaction)
        throws CraftBranchFailure {
        for (var boundary : boundaries) {
            long extracted = transaction.extract(boundary.getKey(), boundary.getLongValue(), Actionable.MODULATE);
            if (extracted < boundary.getLongValue()) {
                throw CraftBranchFailure.diagnosed(boundary.getKey(), boundary.getLongValue() - extracted,
                    PlayerMessages.CraftingBoundaryExtractionFailed,
                    "required=" + boundary.getLongValue() + ", extracted=" + extracted + ", key=" + boundary.getKey().toTag());
            }
            transaction.addStackBytes(boundary.getKey(), extracted, 1);
        }
    }

    public long minimumCrafts(IPatternDetails pattern) {
        return minimumPatternCrafts.getLong(pattern);
    }

    private long getPatternOutputCount(IPatternDetails pattern, AEKey what) {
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

    boolean requestedOutputHadNoPattern() {
        return graph != null && graph.getRootNode() != null && graph.getRootNode().isExternalLeaf();
    }

    public void addMissing(AEKey what, long amount) {
        if (this.realSeededRecursiveKeys.contains(what) || this.realRecursiveSeeds.contains(what)
            || hasRealSeededRecursiveRequestFor(what)) {
            return;
        }
        missing.add(what, amount);
    }

    /**
     * Snapshots the network inventory on the server thread before the job runs.
     *
     * <p>The snapshot only holds keys the request can consume, so it never costs more than copying the whole
     * inventory. A requester that already knows the material closure supplies it directly; otherwise small networks
     * are copied in full (cheap), and large networks reuse the cached graph structure of the requested output. Fuzzy
     * groups are only expanded for the legacy tree, which substitutes ingredients: the graph executor extracts keys
     * exactly, and an exact ingredient never consumes a variant.</p>
     */
    private NetworkCraftingSimulationState createNetworkInventory(IStorageService storage,
                                                                   ICraftingSimulationRequester simRequester) {
        // Fetch the cached network inventory exactly once: fetching may trigger an expensive full rebuild when the
        // cache is dirty, so it must not happen once per snapshot branch.
        var cached = storage.getCachedInventory();

        if (this.batchStock != null && batchRequest != null) {
            // The caller has already counted existing products. Protect them in every planner, including
            // alternative selection and CPU repair. Outputs made during this attempt stay available to siblings.
            var targets = batchRequest.targets();
            for (int i = 0, size = targets.size(); i < size; i++) {
                var key = targets.get(i).what();
                this.batchStock.put(key, Math.max(0, cached.get(key)));
            }
            var snapshot = new NetworkCraftingSimulationState(cached, this.batchStock.keySet());
            recordPerformanceCount("inventorySnapshotKeys", snapshot.getSnapshotEntryCount());
            return snapshot;
        }

        var service = graphCacheService();
        var closure = service == null ? null : service.peekSimulationClosure(this.output);

        var requestedSubset = simRequester.getSimulationSubset(this.output);
        if (requestedSubset != null && !requestedSubset.isEmpty() && requestedSubset.size() < cached.size()) {
            // Without a remembered closure the substitution behavior is unknown, so keep the whole group of each key.
            var fuzzyKeys = closure != null ? closure.fuzzyKeysOf(requestedSubset) : Set.copyOf(requestedSubset);
            var state = new NetworkCraftingSimulationState(cached, requestedSubset, fuzzyKeys);
            recordPerformanceCount("inventorySnapshotKeys", state.getSnapshotEntryCount());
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
                    recordPerformanceCount("inventorySnapshotKeys", subset.getSnapshotEntryCount());
                    return subset;
                }
            }
        }
        var snapshot = new NetworkCraftingSimulationState(cached);
        recordPerformanceCount("inventorySnapshotKeys", snapshot.getSnapshotEntryCount());
        return snapshot;
    }

    // Tree branches, local previews and CPU replays share deterministic recipe work, but never inventory state.
    // Identity keys keep distinct pattern adapters separate, and each calculation owns its own cache.
    CraftingAssemblerSimulation assemblerSimulation(IAssemblerPattern pattern) {
        return this.assemblerSimulations.computeIfAbsent(pattern, p -> new CraftingAssemblerSimulation(p, this.level));
    }

    /**
     * Candidate discovery only. The compactor accounts for actual amounts and the CPU verifies the final schedule.
     */
    ChildCraftingSimulationState repairCandidates(CraftingPlan plan) {
        var candidates = new ChildCraftingSimulationState(networkInv);
        // Boundary-only entries do not participate in fuzzy lookup. Insert into a private child,
        // saturating gross production because intermediates can exceed the final net amount.
        ObjLongConsumer<AEKey> supply = (key, amount) -> candidates.insert(key,
            Math.min(amount, Long.MAX_VALUE - candidates.getAvailableAmount(key)), Actionable.MODULATE);
        plan.emittedItems().forEach(supply);
        plan.missingItems().forEach(supply);
        for (var it = Object2LongMaps.fastIterator(plan.patternTimes()); it.hasNext(); ) {
            var entry = it.next();
            var pattern = entry.getKey();
            if (PseudoPatternDetails.isPseudo(pattern)) continue;
            long times = entry.getLongValue();
            CollectionLoops.forEach(pattern.getOutputs(), output ->
                supply.accept(output.what(), LongMath.saturatedMultiply(output.amount(), times)));
        }
        for (var returned : plan.remainderAllocations().values()) returned.forEach(supply);
        return candidates;
    }

    public boolean canEmitFor(AEKey what) {
        return this.craftingService.canEmitFor(what);
    }

    @Nullable
    public AEKey getFuzzyCraftable(AEKey what) {
        return getFuzzyCraftable(what, AEKeyFilter.none());
    }

    @Nullable
    public AEKey getFuzzyCraftable(AEKey what, AEKeyFilter filter) {
        return this.craftingService.getFuzzyCraftable(what, filter);
    }

    public CraftingTreeProcess.MachineInfo getMachineInfo(IPatternDetails pattern) {
        return getMachineInfo(this.craftingService, pattern);
    }

    public boolean hasFixedAssemblerResult(IPatternDetails pattern) {
        if (!(pattern instanceof IAssemblerPattern assembler)) return true;
        var simulation = assemblerSimulation(assembler);
        if (assembler.canSubstitute() || assembler.canSubstituteFluids()) {
            // Only our own decoder resolves a fluid-only slot to a single, fixed template. A single item
            // template can still discover other metadata/NBT variants in storage or from a producer.
            if (pattern.getClass() != AECraftingPattern.class) return false;
            if (assembler.canSubstitute() && simulation.hasAlternative(this, networkInv)) return false;
        }
        if (pattern.getClass() != AECraftingPattern.class) return simulation.hasFixedResultWithoutRemainders();
        var returned = simulation.defaultRemainders();
        return returned != null && returned.isEmpty();
    }

    public boolean hasFixedFlow(IPatternDetails pattern) {
        if (patternStructure(pattern) != null) return true;
        if (PseudoPatternDetails.isPseudo(pattern) || !hasFixedAssemblerResult(pattern)) return false;
        for (var input : pattern.getInputs()) {
            if (input.possibleInputs().length == 0) return false;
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

    private void addLocalInputs(Set<AEKey> scope, IPatternDetails pattern) {
        for (var input : pattern.getInputs()) {
            for (var possible : input.possibleInputs()) scope.add(possible.what());
        }
        for (var output : pattern.getOutputs()) scope.add(output.what());
        if (pattern instanceof IAssemblerPattern assembler) {
            var returned = assemblerSimulation(assembler).defaultRemainders();
            if (returned != null) for (var entry : returned) scope.add(entry.getKey());
        }
    }

    public LocalPatternPlan previewLocalPattern(AEKey what, IPatternDetails pattern, long craftTimes,
                                                Set<AEKey> scope, CraftingSimulationState parent)
        throws InterruptedException, CraftBranchFailure {
        return previewLocalUnit(what, List.of(pattern),
            KeyAmounts.multiply(what, craftTimes, getPatternOutputCount(pattern, what)), scope, parent);
    }

    boolean isLocalProducedOutput(AEKey what) {
        return what.equals(this.localProducedOutput);
    }

    public LocalPatternPlan previewLocalUnit(AEKey what, List<IPatternDetails> candidates, long requestedAmount,
                                             Set<AEKey> scope, CraftingSimulationState parent)
        throws InterruptedException, CraftBranchFailure {
        if (candidates.isEmpty()) throw CraftBranchFailure.diagnosed(what, requestedAmount,
            PlayerMessages.CraftingNoPatternCandidates, "stage=previewLocalUnit, key=" + what.toTag());
        var fixed = previewFixedAlternatives(what, candidates, requestedAmount, parent);
        if (fixed != null) return fixed;
        var pattern = candidates.getFirst();
        var localInventory = new ChildCraftingSimulationState(parent);
        var localRoot = new CraftingTreeNode(this.craftingService, this, what, 1, null, -1);
        var previousPatterns = this.patternCache.put(what, new ObjectArrayList<>(candidates));
        var previousOutput = this.localProducedOutput;
        this.localProducedOutput = what;
        var localScope = new ObjectOpenHashSet<>(scope);
        for (var candidate : candidates) addLocalInputs(localScope, candidate);
        try (var context = enterLocalUnit(localScope)) {
            localRoot.request(localInventory, requestedAmount, null);
            localInventory.insert(what, requestedAmount, Actionable.MODULATE);
            var boundaryDemands = localInventory.getBoundaryDemands();
            var displayFragment = LocalDisplayFragment.capture(localRoot, requestedAmount, keysOf(boundaryDemands),
                new LocalDisplayFragment.CaptureContext(context.missingDelta()));
            var calculationDelta = context.calculationDelta();
            var outputs = KeyCounter.checked();
            for (var craftIterator = Object2LongMaps.fastIterator(localInventory.getCrafts()); craftIterator.hasNext(); ) {
                var craft = craftIterator.next();
                for (var output : craft.getKey().getOutputs())
                    outputs.add(output.what(),
                        KeyAmounts.multiply(output.what(), output.amount(), craft.getLongValue()));
            }
            context.rollback();
            this.attemptMetrics.recordLocalPatternPlan();
            return new LocalPatternPlan(pattern, localInventory.getCrafts().getLong(pattern), requestedAmount, outputs,
                boundaryDemands, localInventory.freezeDiff(), calculationDelta, displayFragment);
        } finally {
            this.localProducedOutput = previousOutput;
            if (previousPatterns == null) this.patternCache.remove(what);
            else this.patternCache.put(what, previousPatterns);
        }
    }

    /**
     * Fixed alternative producers only need a priority allocation and graph boundary counters.
     */
    private @Nullable LocalPatternPlan previewFixedAlternatives(AEKey what, List<IPatternDetails> candidates,
                                                                long requested, CraftingSimulationState parent)
        throws InterruptedException {
        int candidateCount = candidates.size();
        if (candidateCount == 0 || candidateCount == 1 && !candidates.getFirst().supportsStaticExecution()) return null;
        if (this.graph != null) {
            var node = this.graph.getNodeFor(what);
            if (node != null && this.graph.getTopology().isCyclic(node)) return null;
        }
        var extraOutputs = new ObjectOpenHashSet<AEKey>();
        for (var pattern : candidates) {
            if (!hasFixedFlow(pattern) || pattern instanceof IAssemblerPattern) return null;
            for (var output : pattern.getOutputs()) if (!output.what().equals(what)) extraOutputs.add(output.what());
        }
        for (var pattern : candidates)
            for (var input : pattern.getInputs()) {
                var options = input.possibleInputs();
                if (options.length != 1 || options[0].what().equals(what) || extraOutputs.contains(options[0].what()))
                    return null;
            }
        var marker = createCalculationMarker();
        var inventory = new ChildCraftingSimulationState(parent);
        var used = KeyCounter.checked();
        var outputs = KeyCounter.checked();
        var processes = new ObjectArrayList<LocalDisplayFragment.Process>();
        long remaining = requested;
        for (int index = 0; index <= candidateCount && remaining > 0; index++) {
            handlePausing();
            var pattern = candidates.get(index == candidateCount ? 0 : index);
            long made = getPatternOutputCount(pattern, what);
            long crafts = divideCeil(remaining, made);
            var inputs = KeyCounter.checked();
            for (var input : pattern.getInputs()) {
                var stack = input.possibleInputs()[0];
                inputs.add(stack.what(), KeyAmounts.multiply(stack.what(), stack.amount(), input.getMultiplier()));
            }
            if (index == 0) {
                // Preserve the requested preferred branch's quantity checks before allocating
                // available stock among alternatives. A fallback must not hide its overflow.
                for (var entry : inputs) KeyAmounts.multiply(entry.getKey(), entry.getLongValue(), crafts);
                for (var output : pattern.getOutputs()) KeyAmounts.multiply(output.what(), output.amount(), crafts);
            }
            if (index < candidateCount) for (var entry : inputs) {
                long capacity = Math.max(parent.getAvailableAmount(entry.getKey()),
                    boundaryCapacity(entry.getKey(), null));
                crafts = Math.min(crafts, Math.max(0, capacity - used.get(entry.getKey())) / entry.getLongValue());
            }
            if (crafts <= 0) continue;
            for (var entry : inputs) {
                long needed = KeyAmounts.multiply(entry.getKey(), entry.getLongValue(), crafts);
                used.add(entry.getKey(), needed);
                inventory.recordBoundaryRequest(entry.getKey(), needed);
            }
            for (var output : pattern.getOutputs()) {
                long amount = KeyAmounts.multiply(output.what(), output.amount(), crafts);
                inventory.insert(output.what(), amount, Actionable.MODULATE);
                outputs.add(output.what(), amount);
            }
            inventory.addCrafting(pattern, crafts);
            inventory.addBytes(crafts);
            processes.add(new LocalDisplayFragment.Process(crafts, pattern, List.of(), Map.of(), List.of()));
            long produced = KeyAmounts.multiply(what, crafts, made);
            remaining = Math.max(0, remaining - Math.min(remaining, produced));
        }
        inventory.addStackBytes(what, 1, requested);
        var result = new LocalPatternPlan(candidates.getFirst(), inventory.getCrafts().getLong(candidates.getFirst()),
            requested, outputs, inventory.getBoundaryDemands(), inventory.freezeDiff(), createCalculationDelta(marker),
            new LocalDisplayFragment(what, requested, 0, processes));
        this.attemptMetrics.recordLocalPatternPlan();
        return result;
    }

    public LocalComponentPlan previewLocalComponent(List<CraftingGraphNode> nodes,
                                                    CraftingSimulationState parent)
        throws InterruptedException, CraftBranchFailure {
        return previewLocalComponent(nodes, null, 0, parent);
    }

    private LocalComponentPlan previewLocalComponent(List<CraftingGraphNode> nodes,
                                                     @Nullable CraftingGraphNode requestedNode,
                                                     long requestedAmount,
                                                     CraftingSimulationState parent)
        throws InterruptedException, CraftBranchFailure {
        var scope = new ObjectOpenHashSet<AEKey>();
        for (var node : nodes) {
            scope.add(node.getWhat());
            if (!node.isLocalUnit()) continue;
            for (var pattern : node.getPatternCandidates()) {
                addLocalInputs(scope, pattern);
            }
        }

        var localInventory = new ChildCraftingSimulationState(parent);
        var roots = new Reference2ObjectOpenHashMap<CraftingGraphNode, CraftingTreeNode>();
        var previousPatterns = new Object2ObjectOpenHashMap<AEKey, ObjectList<IPatternDetails>>();
        for (var node : nodes) {
            if (node.getPattern() != null) previousPatterns.put(node.getWhat(),
                this.patternCache.put(node.getWhat(), new ObjectArrayList<>(node.getPatternCandidates())));
        }
        try (var context = enterLocalUnit(scope)) {
            for (int nodeIndex = 0, nodeIndexLimit = nodes.size(); nodeIndex < nodeIndexLimit; nodeIndex++) {
                var node = nodes.get(nodeIndex);
                long nodeDemand = requestedNode == null ? node.getDemandAmount()
                    : node == requestedNode ? requestedAmount : 0;
                if (nodeDemand <= 0 || node.getPattern() == null) continue;
                var root = new CraftingTreeNode(this.craftingService, this, node.getWhat(), 1, null, -1);
                roots.put(node, root);
                root.request(localInventory, nodeDemand, null);
            }
            // All component requests share one transaction. Restore their externally allocated
            // outputs only after every request has been consumed, so later requests cannot steal them.
            for (var node : roots.keySet()) {
                long demand = requestedNode == null ? node.getDemandAmount()
                    : node == requestedNode ? requestedAmount : 0;
                localInventory.insert(node.getWhat(), demand, Actionable.MODULATE);
            }
            var boundaryDemands = localInventory.getBoundaryDemands();
            var fragmentBoundaries = keysOf(boundaryDemands);
            var entries = new ObjectArrayList<LocalComponentPlan.Entry>();
            var remainingCrafts = new Reference2LongOpenHashMap<IPatternDetails>();
            remainingCrafts.putAll(localInventory.getCrafts());
            var displayContext = new LocalDisplayFragment.CaptureContext(context.missingDelta());
            for (int nodeIndex = 0, nodeIndexLimit = nodes.size(); nodeIndex < nodeIndexLimit; nodeIndex++) {
                var node = nodes.get(nodeIndex);
                IPatternDetails selected = null;
                long times = 0;
                for (var candidate : node.getPatternCandidates()) {
                    long candidateTimes = remainingCrafts.getLong(candidate);
                    if (candidateTimes > 0) {
                        selected = candidate;
                        times = candidateTimes;
                        remainingCrafts.removeLong(candidate);
                        break;
                    }
                }
                var root = roots.get(node);
                if (selected == null && root == null) continue;
                long nodeDemand = requestedNode == null ? node.getDemandAmount()
                    : node == requestedNode ? requestedAmount : 0;
                var display = root == null
                    ? new LocalDisplayFragment(node.getWhat(), nodeDemand, 0, List.of())
                    : LocalDisplayFragment.capture(root, nodeDemand, fragmentBoundaries, displayContext);
                entries.add(new LocalComponentPlan.Entry(nodeIndex, selected, times, display));
            }
            var calculationDelta = context.calculationDelta();
            var result = new LocalComponentPlan(entries, boundaryDemands, localInventory.freezeDiff(), calculationDelta);
            if (requestedNode == null && this.graph != null && !nodes.isEmpty()) {
                int componentId = this.graph.getTopology().getComponentId(nodes.getFirst());
                if (componentId >= 0) {
                    // A replay against actual stock may discover a larger boundary than the initial preview.
                    // Keep that upper bound for propagation, but only commit the observed transaction.
                    var demands = result.boundaryDemands();
                    var previous = nodes.getFirst().getPlannedBoundaryDemands();
                    if (previous != null)
                        previous.forEach((key, amount) -> demands.set(key, Math.max(demands.get(key), amount)));
                    this.graph.setSccPlan(componentId, SccPlan.localPlan(
                        componentId, nodes, demands, calculationDelta));
                }
            }
            context.rollback();
            this.attemptMetrics.recordLocalComponentPlan();
            return result;
        } finally {
            previousPatterns.forEach((key, patterns) -> {
                if (patterns == null) this.patternCache.remove(key);
                else this.patternCache.put(key, patterns);
            });
        }
    }

    private void updateMachineLocationCacheGrid(@Nullable IGrid grid) {
        if (this.machineLocationCacheGrid != grid) {
            invalidateMachineLocationCaches();
            this.machineLocationCacheGrid = grid;
        }
    }

    public ObjectList<IPatternDetails> getCraftingFor(AEKey what) {
        return this.patternCache.computeIfAbsent(what, key -> {
            var networkPatterns = this.craftingService.getCraftingFor(key);
            var additionalPatterns = this.additionalPatternsByOutput.get(key);
            ObjectList<IPatternDetails> patterns;
            // Registered lists are immutable snapshots. Sorting after a provider update publishes a new list.
            if (additionalPatterns == null && this.craftingService instanceof CraftingService
                && networkPatterns instanceof ObjectList<IPatternDetails> sorted && sorted instanceof RandomAccess) {
                patterns = sorted;
            } else {
                patterns = new ObjectArrayList<>(networkPatterns.size()
                    + (additionalPatterns == null ? 0 : additionalPatterns.size()));
                patterns.addAll(networkPatterns);
                if (additionalPatterns != null) patterns.addAll(additionalPatterns);
            }
            if (!this.usedCraftingTreeTestPattern)
                this.usedCraftingTreeTestPattern = CollectionLoops.anyMatch(patterns, TileCraftingTreeTest::isCraftingTreeTestPattern);
            return patterns;
        });
    }

    Set<IPatternDetails> getMissingProducers(KeyCounter missing) {
        var result = new ObjectOpenHashSet<IPatternDetails>();
        for (var entry : missing) {
            if (entry.getLongValue() > 0) result.addAll(getCraftingFor(entry.getKey()));
        }
        // A cached graph does not repeat the builder's recipe lookups. Its secondary outputs and
        // remainders must remain discoverable even when this calculation's pattern cache is empty.
        var known = new ObjectOpenHashSet<IPatternDetails>();
        for (var patterns : this.patternCache.values()) known.addAll(patterns);
        if (this.graph != null) for (var node : this.graph.getAllNodes()) known.addAll(node.getPatternCandidates());
        for (var pattern : known) {
            for (var output : pattern.getOutputs()) {
                if (missing.get(output.what()) > 0) {
                    result.add(pattern);
                    break;
                }
            }
            if (!result.contains(pattern) && pattern instanceof IAssemblerPattern assembler) {
                var returned = assemblerSimulation(assembler).defaultRemainders();
                if (returned != null) for (var output : returned) {
                    if (missing.get(output.getKey()) > 0) {
                        result.add(pattern);
                        break;
                    }
                }
            }
        }
        return result;
    }

    CraftingTreeProcess.MachineInfo getMachineInfo(ICraftingService craftingService, IPatternDetails pattern) {
        var grid = craftingService instanceof CraftingService service ? service.getGrid() : null;
        updateMachineLocationCacheGrid(grid);

        if (this.machineInfoCache == null) this.machineInfoCache = new Reference2ObjectOpenHashMap<>(1);
        var machineInfo = this.machineInfoCache.get(pattern);
        if (machineInfo == null) {
            machineInfo = CraftingTreeProcess.collectMachineInfo(this, craftingService, pattern);
            this.machineInfoCache.put(pattern, machineInfo);
        }
        return machineInfo;
    }

    @Nullable
    CraftingSupplierLocation resolveMachineLocation(IGrid grid, ICraftingProvider provider) {
        updateMachineLocationCacheGrid(grid);

        if (this.machineLocationCache == null) this.machineLocationCache = new Reference2ObjectOpenHashMap<>(1);
        var location = this.machineLocationCache.get(provider);
        if (location != null || this.machineLocationCache.containsKey(provider)) {
            return location;
        }

        location = CraftingSupplierLocator.resolveLocation(grid, provider);
        this.machineLocationCache.put(provider, location);
        return location;
    }

    private void startPerformanceListener() {
        if (this.performanceListener.isEnabled()) {
            this.performanceListener.start(this.output, this.requestedAmount);
        }
    }

    private ICraftingPlan computePlan() throws InterruptedException {
        return computePlanUnmeasured();
    }

    private ICraftingPlan computePlanUnmeasured() throws InterruptedException {
        if (strategy == CalculationStrategy.CRAFT_LESS) {
            this.memoReplayEnabled = false;
            // Even with one producer per material, stock conversions can require another execution order.
            // A greedy availability probe is only a lower bound; validate exact requests before declaring a maximum.
            return maximizeAlternativeCrafts();
        }

        return runGraphBasedAttempt(requestedAmount);
    }

    private CraftingPlan maximizeAlternativeCrafts() throws InterruptedException {
        long lower = 0;
        long upper = requestedAmount;
        CraftingPlan best = null;
        // Priority-ordered extraction gives a feasible lower bound, not a maximum when producers share raw materials.
        // Exact requests re-evaluate alternative recipes. The midpoint arithmetic is safe even at Long.MAX_VALUE.
        while (lower < upper) {
            long amount = lower + (upper - lower) / 2 + 1;
            resetAttemptState();
            CraftingPlan candidate;
            try {
                candidate = repairPlan(runGraphBasedAttempt(amount));
            } catch (AmountOverflowException overflow) {
                candidate = null;
            }
            if (candidate != null && candidate.missingItems().isEmpty()) {
                lower = amount;
                best = candidate;
            } else {
                upper = amount - 1;
            }
        }
        // Rebuild the winning amount after exploratory attempts so its inventory belongs to that attempt.
        resetAttemptState();
        if (best != null) {
            var result = runGraphBasedAttempt(lower);
            if (result != null) result = repairPlan(result);
            if (result != null && result.missingItems().isEmpty()) return result;
            throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingPlanRebuildFailed,
                this.output.getDisplayName().createCopy(), Long.toString(lower));
        }
        return runGraphBasedAttempt(requestedAmount);
    }

    /**
     * Starts an attempt over. The missing items are a new counter: a plan of an earlier attempt keeps its own.
     */
    private void resetAttemptState() {
        this.stalledMaterial = null;
        this.simulate = false;
        this.allowMissing = true;
        this.missing = KeyCounter.checked();
        this.recursiveMissingSeeds.clear();
        for (var key : this.recursiveNetCache.keySet()) {
            this.recursiveNetKeyPool.release(key);
        }
        this.recursiveNetCache.clear();
        this.intermediateFinalOutputAmount = 0;
        this.recursiveMissingSeedSuppression = 0;
        this.realSeededRecursiveRequests.clear();
        this.realRecursiveSeeds.clear();
        this.realSeededRecursiveKeys.clear();
        this.recursiveFinalOutputInputs.clear();
        this.recursiveReserveCandidates.clear();
        this.recursiveDisplayRequests.clear();
        this.graph = null;
    }

    @Nullable
    private CraftingService graphCacheService() {
        // A request-local producer is not part of the network revision. Neither its graph nor the inventory
        // subset derived from that graph can be shared with another request for the same key.
        return this.temporaryProviders.isEmpty() && this.additionalPatternsByOutput.isEmpty()
            && this.craftingService instanceof CraftingService cs ? cs : null;
    }

    private CraftingPlan runGraphBasedAttempt(long productionAmount) throws InterruptedException {
        long graphCalculationStart = System.nanoTime();
        this.simulate = false;
        this.allowMissing = true;

        var service = graphCacheService();
        long graphRevision = service == null ? Long.MIN_VALUE : service.getGraphCacheRevision();
        var graph = service == null ? null : service.takeCachedGraph(this.output);
        if (graph == null || !graph.assemblerChoicesStillValid(this)) {
            var graphBuilder = new GraphBuilder(this);
            graph = timed("buildGraph", () -> graphBuilder.buildGraph(this.output, productionAmount));
            if (service != null) {
                graph.setCacheRevision(graphRevision);
            }
        } else {
            // Structural reuse: clear all per-attempt planning state, then re-anchor the root demand.
            graph.resetForReuse();
            var cachedRoot = graph.getRootNode();
            if (cachedRoot == null) {
                throw new IllegalStateException("Cached graph has no root node");
            }
            cachedRoot.setDemandAmount(productionAmount);
            recordPerformanceCount("graphCacheHit", 1);
        }
        this.graph = graph;
        try {
            return runGraphBasedAttemptBody(graph, productionAmount, graphCalculationStart);
        } finally {
            if (service != null) {
                service.putCachedGraph(this.output, graph);
            }
        }
    }

    private CraftingPlan runGraphBasedAttemptBody(CraftingGraph graph, long productionAmount,
                                                  long graphCalculationStart) throws InterruptedException {
        CraftingPlan graphPlan;
        try {
            graphPlan = planGraph(graph, productionAmount, graphCalculationStart);
        } catch (AmountOverflowException overflow) {
            var alternative = tryAcyclicAlternative(graph, productionAmount);
            if (alternative != null) return alternative;
            throw overflow;
        } catch (CraftingCalculationFailure failure) {
            if (failure.getMessageKey() != PlayerMessages.CraftingNoNetOutput
                && failure.getMessageKey() != PlayerMessages.CraftingLocalPlanningLimit) throw failure;
            return recoverUnavailablePath(graph, productionAmount);
        }
        if (graphPlan == null) throw new IllegalStateException("Graph planner did not produce a plan");
        if (graphPlan.missingItems().get(this.output) > 0 && graph.hasAlternatives()) {
            var alternative = tryAcyclicAlternative(graph, productionAmount);
            if (alternative != null) return alternative;
        }
        if (graph.hasAlternatives() && !graphPlan.missingItems().isEmpty() && !this.tryingAlternatives) {
            return tryAlternatives(graphPlan, productionAmount);
        }
        return graphPlan;
    }

    private CraftingPlan recoverUnavailablePath(CraftingGraph original, long amount) throws InterruptedException {
        var stalled = this.stalledMaterial;
        var alternative = tryAcyclicAlternative(original, amount);
        if (alternative != null) return alternative;

        if (stalled != null && !stalled.equals(this.output)) {
            var isolated = new Object2ObjectOpenHashMap<AEKey, ObjectList<IPatternDetails>>(1);
            isolated.put(stalled, ObjectList.of());
            var partial = tryRestrictedGraph(original, amount, isolated);
            if (partial != null) return partial;
        }

        // A losing feedback path may still have usable intermediate stock or an independent supplier.
        // Remove producers requiring the final product only for this attempt, keeping all other choices.
        var filtered = new Object2ObjectOpenHashMap<AEKey, ObjectList<IPatternDetails>>();
        var nodes = original.getAllNodes();
        for (int i = 0, size = nodes.size(); i < size; i++) {
            var node = nodes.get(i);
            var candidates = node.getPatternCandidates();
            ObjectArrayList<IPatternDetails> keep = null;
            for (int j = 0, count = candidates.size(); j < count; j++) {
                var candidate = candidates.get(j);
                if (CollectionLoops.anyMatch(candidate.getInputs(), input ->
                    input.possibleInputs().length > 0 && CollectionLoops.allMatch(input.possibleInputs(),
                        option -> option.what().equals(this.output)))) {
                    if (keep == null) keep = new ObjectArrayList<>(candidates);
                    keep.remove(candidate);
                }
            }
            if (keep != null) filtered.put(node.getWhat(), keep);
        }
        if (!filtered.isEmpty()) {
            var partial = tryRestrictedGraph(original, amount, filtered);
            if (partial != null) return partial;
        }
        resetAttemptState();
        var previous = this.patternCache.put(this.output, ObjectList.of());
        CraftingPlan candidate;
        try {
            this.graph = new GraphBuilder(this).buildGraph(this.output, amount);
            candidate = planGraph(this.graph, amount, System.nanoTime());
        } finally {
            if (previous == null) this.patternCache.remove(this.output);
            else this.patternCache.put(this.output, previous);
        }
        var converted = CraftingStockConversion.tryPartialPlan(candidate, this);
        return converted != null ? converted : candidate;
    }

    /**
     * A producer that feeds back into the request can prevent the first plan from reaching tryAlternatives.
     * Make one bounded attempt using producers whose inputs already have a route from external materials.
     * Never turn an unresolved dependency into an external shortage just to break a cycle.
     */
    private @Nullable CraftingPlan tryAcyclicAlternative(CraftingGraph original, long amount)
        throws InterruptedException {
        if (!original.hasAlternatives() || !original.getTopology().isCondensed()) return null;
        var components = original.getTopology().getComponents();
        var ready = new boolean[original.getNodeCount()];
        var choices = new Object2ObjectOpenHashMap<AEKey, ObjectList<IPatternDetails>>();
        // External dependencies have already been visited. Only members of the same cycle may
        // become ready on a subsequent pass. Large unrelated subgraphs need just one visit.
        for (int i = components.size() - 1; i >= 0; i--) {
            var component = components.get(i);
            var nodes = component.nodes();
            int count = nodes.size();
            boolean changed;
            do {
                changed = false;
                for (int j = count - 1; j >= 0; j--) {
                    var node = nodes.get(j);
                    if (node.getPattern() == null || ready[node.getOrdinal()]) continue;
                    handlePausing();
                    var candidates = node.getPatternCandidates();
                    for (int k = 0, size = candidates.size(); k < size; k++) {
                        var candidate = candidates.get(k);
                        if (!inputsReady(original, candidate, ready)) continue;
                        ready[node.getOrdinal()] = true;
                        if (size > 1) choices.put(node.getWhat(), ObjectList.of(candidate));
                        changed = true;
                        break;
                    }
                }
            } while (component.cyclic() && changed);
        }
        if (!ready[original.getRootNode().getOrdinal()]) return null;
        return tryRestrictedGraph(original, amount, choices);
    }

    private @Nullable CraftingPlan tryRestrictedGraph(CraftingGraph original, long amount,
                                                      Object2ObjectOpenHashMap<AEKey, ObjectList<IPatternDetails>> choices)
        throws InterruptedException {
        var marker = createCalculationMarker();
        var saved = new Object2ObjectOpenHashMap<AEKey, ObjectList<IPatternDetails>>(choices.size());
        try {
            for (var it = Object2ObjectMaps.fastIterator(choices); it.hasNext(); ) {
                var entry = it.next();
                saved.put(entry.getKey(), this.patternCache.put(entry.getKey(), entry.getValue()));
            }
            this.boundaryCapacities.clear();
            resetAttemptState();
            this.graph = new GraphBuilder(this).buildGraph(this.output, amount);
            var plan = planGraph(this.graph, amount, System.nanoTime());
            boolean runs = CraftingCpuReplay.runs(plan, this);
            if (!runs) {
                plan = repairPlan(plan);
                runs = CraftingCpuReplay.runs(plan, this);
            }
            if (runs && plan.missingItems().get(this.output) == 0) return plan;
        } catch (CraftingCalculationFailure | AmountOverflowException failure) {
            if (this.limitExceeded) throw failure;
        } finally {
            this.boundaryCapacities.clear();
            for (var it = Object2ObjectMaps.fastIterator(saved); it.hasNext(); ) {
                var entry = it.next();
                if (entry.getValue() == null) this.patternCache.remove(entry.getKey());
                else this.patternCache.put(entry.getKey(), entry.getValue());
            }
        }
        resetAttemptState();
        restoreCalculationMarker(marker);
        this.graph = original;
        return null;
    }

    private static boolean inputsReady(CraftingGraph graph, IPatternDetails pattern, boolean[] ready) {
        for (var input : pattern.getInputs()) {
            var options = input.possibleInputs();
            if (options.length == 0) return false;
            for (var option : options) {
                var dependency = graph.getNodeFor(option.what());
                if (dependency != null && dependency.getPattern() != null && !ready[dependency.getOrdinal()]) return false;
            }
        }
        return true;
    }

    private void invalidateMachineLocationCaches() {
        if (this.machineInfoCache != null) this.machineInfoCache.clear();
        if (this.machineLocationCache != null) this.machineLocationCache.clear();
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
        if (this.localUnitMode && this.limitDeadline == Long.MAX_VALUE && ++this.localOperations > this.localOperationLimit) {
            this.stalledMaterial = getCurrentRequestKey();
            throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingLocalPlanningLimit,
                this.output.getDisplayName().createCopy(), Long.toString(this.requestedAmount),
                Long.toString(this.localOperationLimit));
        }
        if (this.limitDeadline != Long.MAX_VALUE && (++this.limitChecks & 1023) == 0
            && Thread.currentThread() == this.workerThread && workerTime() > this.limitDeadline) {
            this.limitExceeded = true;
            throw new CraftingCalculationFailure(PlayerMessages.CraftingTooLong);
        }
        if (this.incTime > AEConfig.CRAFTING.craftingCalculationPausingInterval) {
            this.incTime = 0;

            synchronized (this.monitor) {
                if (this.watch.elapsed(TimeUnit.MICROSECONDS) > this.time) {
                    this.running = false;
                    this.watch.stop();
                    this.monitor.notify();
                }

                if (!this.running) {
                    AELog.craftingDebug("crafting job will now sleep");

                    long pauseStart = System.nanoTime();
                    this.workerPauses++;
                    try {
                        while (!this.running && !this.cancelled) {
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
            this.monitor.notifyAll();
        }
        TickHandler.instance().unregisterCraftingSimulation(this.level, this);
    }

    public void cancel() {
        Thread thread;
        synchronized (this.monitor) {
            if (this.done) {
                return;
            }
            this.cancelled = true;
            this.running = false;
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

    void pushProcess(CraftingTreeProcess process) {
        this.processStack.add(process);
        int previousHash = this.processHashPrefixes.getInt(this.processHashPrefixes.size() - 1);
        this.processHashPrefixes.add(31 * previousHash + System.identityHashCode(process));
        int previousPower = this.processHashPowers.getInt(this.processHashPowers.size() - 1);
        this.processHashPowers.add(31 * previousPower);
    }

    void popProcess() {
        this.processStack.removeLast();
        this.processHashPrefixes.removeInt(this.processHashPrefixes.size() - 1);
        this.processHashPowers.removeInt(this.processHashPowers.size() - 1);
    }

    public ICraftingPlan run() throws InterruptedException {
        this.workerThread = Thread.currentThread();
        ACTIVE_CALCULATION.set(this);
        long limit = AEConfig.instance().getCraftingCalculationLimitNanos();
        if (limit > 0) {
            this.limitDeadline = LongMath.saturatedAdd(workerTime(), limit);
        }
        long calculationStart = System.nanoTime();
        try {
            startPerformanceListener();
            if (!TickHandler.instance().registerCraftingSimulation(this.level, this, this.craftingSessionEpoch)) {
                throw new InterruptedException("Crafting calculation session is closed");
            }
            this.handlePausing();

            ICraftingPlan plan;
            long planningNanos;
            long performanceLoggingNanos;
            try {
                if (isPerformanceTrackingEnabled()) {
                    plan = timed("compute-plan", this::computePlan);
                } else {
                    plan = computePlan();
                }
                if (plan instanceof CraftingPlan craftingPlan) {
                    var repaired = timed("repair-plan", () -> repairPlan(craftingPlan));
                    plan = batchRequest != null ? batchRequest.finish(repaired) : repaired;
                } else {
                    validateAmounts(plan);
                }
            } finally {
                // Include the final repair in the summary, while keeping the actual log write outside it.
                planningNanos = System.nanoTime() - calculationStart;
                recordPerformanceStage("worker-paused", this.workerPausedNanos);
                recordPerformanceCount("workerPauses", this.workerPauses);
                recordPerformanceCount("mainThreadHandoffs", this.mainThreadHandoffs);
                long loggingStart = System.nanoTime();
                if (isPerformanceTrackingEnabled()) {
                    for (var simulation : assemblerSimulations.values()) simulation.recordSearchCosts(this);
                }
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
            ACTIVE_CALCULATION.remove();
            this.finish();
            this.workerThread = null;
        }
    }

    public boolean isBatchProductionTarget(AEKey key) {
        return this.batchStock != null && this.batchStock.containsKey(key);
    }

    private CraftingPlan supplyBatchSeeds(CraftingPlan plan) throws InterruptedException {
        if (this.batchStock == null || plan.missingItems().isEmpty() || plan.patternTimes().size() <= 1) return plan;
        var candidates = KeyCounter.checked();
        plan.missingItems().forEach((key, amount) -> {
            long available = Math.min(amount, this.batchStock.getLong(key));
            if (available > 0) candidates.add(key, available);
        });
        if (candidates.isEmpty()) return plan;

        // A target may itself start a growing recipe. Only borrow units left over after the virtual
        // delivery consumed all targets. Reclassifying those units leaves the CPU's starting inventory intact.
        var returned = CraftingCpuReplay.returnedStock(plan, this, candidates);
        if (returned.isEmpty()) return plan;
        var used = KeyCounter.checked();
        used.addAll(plan.usedItems());
        used.addAll(returned);
        var missing = KeyCounter.checked();
        missing.addAll(plan.missingItems());
        missing.removeAll(returned);
        missing.removeZeros();
        var supplied = plan.withContents(used, plan.emittedItems(), missing, plan.patternTimes(), this);
        supplied.recordDispatchOrder(plan.dispatchOrder());
        this.plansKnownToRun.add(supplied);
        return supplied;
    }

    private CraftingPlan repairPlan(CraftingPlan plan) throws InterruptedException {
        KeyCounter used = null;
        KeyCounter missing = null;
        for (var entry : plan.usedItems()) {
            long available = getNetworkAmount(entry.getKey());
            if (entry.getLongValue() <= available) continue;
            if (used == null) {
                used = KeyCounter.checked();
                used.addAll(plan.usedItems());
                missing = KeyCounter.checked();
                missing.addAll(plan.missingItems());
            }
            used.set(entry.getKey(), available);
            missing.add(entry.getKey(), entry.getLongValue() - available);
        }
        if (used != null) plan = plan.withContents(used, plan.emittedItems(), missing, plan.patternTimes(), this);
        validateAmounts(plan);
        plan = supplyBatchSeeds(plan);
        // The compactor may otherwise put a rejected producer back into an already executable
        // partial plan, moving the shortage around a losing cycle and adding redundant crafts.
        if (unavailableReasons != null && !plan.missingItems().isEmpty()
            && CollectionLoops.anyMatch(plan.missingItems().keySet(), unavailableReasons::containsKey)
            && CraftingCpuReplay.runs(plan, this)) this.plansKnownToRun.add(plan);
        if (!this.plansKnownToRun.contains(plan) && plan.graphDisplayBuilder() != null && this.graph != null
            && hasNativeRing(this.graph) && CraftingCpuReplay.runs(plan, this)) this.plansKnownToRun.add(plan);
        if (this.plansKnownToRun.contains(plan) && !plan.missingItems().isEmpty()) {
            var converted = CraftingStockConversion.tryPlan(plan, this);
            if (converted != null) plan = converted;
        }
        if (!this.plansKnownToRun.contains(plan)) {
            plan = CraftingPlanCompactor.repair(plan, this);
            validateAmounts(plan);
            if (plan.missingItems().isEmpty()) this.plansKnownToRun.add(plan);
        }
        if (!this.tryingAlternatives) {
            var pruningPlan = plan;
            var improved = timed("prune-plan", () -> CraftingPlanPruner.optimize(pruningPlan, this));
            if (improved != plan) this.plansKnownToRun.add(improved);
            plan = improved;
        }
        return plan;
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

    // The failure the player is told about, with where the machines of a cycle without net output are
    private CraftingCalculationFailure reported(CraftBranchFailure failure) {
        CraftingCalculationFailure reported;
        if (!failure.hasExplicitMessageKey()) {
            var reason = failure.getDiagnosticReason();
            reported = reason == null
                ? CraftingCalculationFailure.withDetails(PlayerMessages.CraftingMissingIngredient,
                    failure.getWhat().getDisplayName().createCopy(), Long.toString(failure.getMissingAmount()))
                : CraftingCalculationFailure.withDetails(PlayerMessages.CraftingBranchFailed,
                    failure.getWhat().getDisplayName().createCopy(), Long.toString(failure.getMissingAmount()),
                    reason.text());
        } else {
            var cycle = failure.getCycle();
            reported = new CraftingCalculationFailure(failure.getLocalizedMessageKey(),
                cycle == null ? null : runOnMainThread(() -> cycle.locate(this::getMachineInfo)));
        }
        reported.initCause(failure);
        return reported;
    }

    public boolean cycleHasNetOutput(AEKey what) {
        if (getCycleNetOutput(what) > 0) {
            return true;
        }
        int requestIndex = findRecursiveRequestIndex(what);
        return requestIndex >= 0 && getCycleBatchRuns(what, requestIndex) != null;
    }

    long getCycleNetOutput(AEKey what) {
        int requestIndex = findRecursiveRequestIndex(what);
        if (requestIndex < 0) {
            return 0;
        }

        long netOutput = 0;
        Object[] processStackElements = this.processStack.elements();
        for (int i = requestIndex, iLimit = this.processStack.size(); i < iLimit; i++) {
            var process = ((CraftingTreeProcess) processStackElements[i]);
            netOutput = KeyAmounts.add(what, netOutput, process.getOutputCount(what));
            netOutput = KeyAmounts.subtract(what, netOutput, process.getInputCount(what));
        }
        return netOutput;
    }

    boolean resolveRecursiveRequest(AEKey what, CraftingSimulationState inv, long amount) {
        var resolution = getRecursiveResolution(what, inv);
        if (resolution == null) {
            return false;
        }

        if (resolution.seed() != null) {
            if (resolution.missingSeed() != null) {
                clearRecursiveMissingSeed(resolution.missingSeed().what());
            }
            clearRecursiveMissingSeed(resolution.seed().what());
            inv.extract(resolution.seed().what(), resolution.seed().amount(), Actionable.MODULATE);
            inv.insert(what, amount, Actionable.MODULATE);
            return true;
        }

        if (resolution.missingSeeds()) {
            this.recursiveMissingSeedSuppression++;
            try {
                inv.insert(what, amount, Actionable.MODULATE);
                return true;
            } finally {
                this.recursiveMissingSeedSuppression--;
            }
        }

        return false;
    }

    boolean canResolveRecursiveRequest(AEKey what, CraftingSimulationState inv, long locallyExtractedAmount) {
        return getRecursiveResolution(what, inv, locallyExtractedAmount) != null;
    }

    private RecursiveResolution getRecursiveResolution(AEKey what, CraftingSimulationState inv) {
        return getRecursiveResolution(what, inv, 0);
    }

    private RecursiveResolution getRecursiveResolution(AEKey what, CraftingSimulationState inv,
                                                       long locallyExtractedAmount) {
        var recursiveNet = getRecursiveNet(what);
        if (recursiveNet == null || !recursiveNet.canResolve()) {
            return null;
        }

        var seed = getRecursiveSeed(inv, recursiveNet, what, locallyExtractedAmount);
        if (seed != null) {
            this.realSeededRecursiveRequests.add(getRecursiveRootKey(recursiveNet.requestIndex()));
            this.realRecursiveSeeds.add(seed.what());
            addRecursiveReserveCandidates(recursiveNet);
            addRealSeededRecursiveKeys(recursiveNet.netByKey());
            var missingSeed = getMissingRecursiveSeed(recursiveNet, what);
            if (missingSeed != null && recursiveNet.netByKey().get(missingSeed.what()) >= 0) {
                clearRecursiveMissingSeed(missingSeed.what());
            }
            return new RecursiveResolution(seed, false, missingSeed);
        }

        AEKey recursiveRoot = getRecursiveRootKey(recursiveNet.requestIndex());
        if (canUseMissingItems() && this.recursiveMissingSeedSuppression == 0) {
            var missingSeed = getMissingRecursiveSeed(recursiveNet, what);
            if (missingSeed == null) {
                return null;
            }
            if (this.applyingRecursiveIngredientReserve && isReserveProtectedMissingSeed(missingSeed.what())) {
                this.recursiveReserveBlockedByMissingSeed = true;
                return null;
            }
            if (!this.realSeededRecursiveRequests.contains(recursiveRoot)) {
                addRecursiveMissingSeed(missingSeed.what(), missingSeed.amount());
            }
            addRecursiveReserveCandidates(recursiveNet);
            return new RecursiveResolution(null, true, missingSeed);
        }

        return null;
    }

    private AEKey getRecursiveRootKey(int requestIndex) {
        return this.requestStack.get(requestIndex);
    }

    private RecursiveNet getRecursiveNet(AEKey what) {
        int requestIndex = findRecursiveRequestIndex(what);
        if (requestIndex < 0) {
            return null;
        }

        int processCount = this.processStack.size() - requestIndex;
        int processHash = getProcessSuffixHash(requestIndex, processCount);
        this.recursiveNetLookup.reset(what, requestIndex, this.processStack, requestIndex, processCount, processHash);

        var cached = this.recursiveNetCache.get(this.recursiveNetLookup);
        if (cached != null) {
            return cached;
        }

        var frozenKey = this.recursiveNetLookup.freeze(this.recursiveNetKeyPool);
        var computed = computeRecursiveNet(frozenKey, null);
        if (!computed.canResolve() && computed.netByKey().get(what) < 0) {
            // The batch only depends on the processes, which the cache key holds.
            long[] runs = getCycleBatchRuns(what, requestIndex);
            if (runs != null && runs[0] > 1) {
                computed = computeRecursiveNet(frozenKey, runs);
            }
        }
        this.recursiveNetCache.put(frozenKey, computed);
        return computed;
    }

    /**
     * One craft of each process around a cycle can take more of the requested key than it makes although the cycle
     * multiplies it: with 4 stone -> 5 bricks and 1 brick -> 2 stone, one craft each takes 4 stone to make 2. Crafting
     * in the ratio the processes feed each other shows the gain: 5 brick crafts make 10 stone from the 5 bricks that
     * one stone craft makes from 4 stone.
     * <p/>
     * Returns how often each process from {@code requestIndex} up the process stack runs in the smallest batch, by root
     * crafts, that makes at least as much of {@code what} as it takes, or null if the cycle can never net produce it.
     */
    private long[] getCycleBatchRuns(AEKey what, int requestIndex) {
        int count = this.processStack.size() - requestIndex;
        if (count <= 0 || !what.equals(this.processStack.get(requestIndex).getRequestedKey())) {
            return null;
        }

        // Process I crafts for its node from what process i + 1 crafts; the last one takes what itself. The keys come
        // from the processes: not every request in between is on the request stack.
        long[] made = new long[count];
        long[] taken = new long[count];
        var madeProduct = BigInteger.ONE;
        var takenProduct = BigInteger.ONE;
        for (int i = 0; i < count; i++) {
            var process = this.processStack.get(requestIndex + i);
            var input = i + 1 < count ? this.processStack.get(requestIndex + i + 1).getRequestedKey() : what;
            var output = process.getRequestedKey();
            if (input == null || output == null) {
                return null;
            }
            made[i] = process.getOutputCount(output);
            taken[i] = process.getInputCount(input);
            if (made[i] <= 0 || taken[i] <= 0) {
                return null;
            }
            madeProduct = madeProduct.multiply(BigInteger.valueOf(made[i]));
            takenProduct = takenProduct.multiply(BigInteger.valueOf(taken[i]));
        }
        if (madeProduct.compareTo(takenProduct) <= 0) {
            return null;
        }

        // With this many root crafts every process divides evenly into the next, so the gain is exact.
        long evenRootRuns = 1;
        for (int i = 1; i < count; i++) {
            evenRootRuns = LongMath.saturatedMultiply(evenRootRuns, made[i]);
        }
        long[] runs = new long[count];
        long searched = Math.min(evenRootRuns, MAX_CYCLE_BATCH_SEARCH);
        for (long rootRuns = 1; rootRuns <= searched; rootRuns++) {
            if (fillCycleBatchRuns(what, requestIndex, made, taken, rootRuns, runs)) {
                return runs;
            }
        }
        if (evenRootRuns > searched && evenRootRuns < Long.MAX_VALUE
            && fillCycleBatchRuns(what, requestIndex, made, taken, evenRootRuns, runs)) {
            return runs;
        }
        return null;
    }

    private boolean fillCycleBatchRuns(AEKey what, int requestIndex, long[] made, long[] taken, long rootRuns,
                                       long[] runs) {
        runs[0] = rootRuns;
        for (int i = 1; i < runs.length; i++) {
            long needed = LongMath.saturatedMultiply(runs[i - 1], taken[i - 1]);
            runs[i] = LongMath.divide(needed, made[i], RoundingMode.CEILING);
        }

        long net = 0;
        for (int i = 0; i < runs.length; i++) {
            if (runs[i] == Long.MAX_VALUE) {
                return false;
            }
            var process = this.processStack.get(requestIndex + i);
            net = LongMath.saturatedAdd(net, LongMath.saturatedMultiply(runs[i], process.getOutputCount(what)));
            net = LongMath.saturatedSubtract(net, LongMath.saturatedMultiply(runs[i], process.getInputCount(what)));
        }
        return net >= 0;
    }

    private int getProcessSuffixHash(int offset, int length) {
        int endHash = this.processHashPrefixes.getInt(offset + length);
        int startHash = this.processHashPrefixes.getInt(offset);
        return endHash - startHash * this.processHashPowers.getInt(length);
    }

    private int findRecursiveRequestIndex(AEKey what) {
        Object[] requestStackElements = this.requestStack.elements();
        for (int i = this.requestStack.size() - 1; i >= 0; i--) {
            if (requestStackElements[i].equals(what)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * @param runs how often each process runs, see {@link #getCycleBatchRuns}, or null for once each
     */
    private RecursiveNet computeRecursiveNet(RecursiveNetKey key, long[] runs) {
        recordPerformanceCount("recursive-net-analysis", 1);
        var netByKey = KeyCounter.checked();
        var inputKeys = new ObjectOpenHashSet<AEKey>();
        var includedPatterns = new ObjectOpenHashSet<IPatternDetails>();
        for (int i = 0; i < key.processCount(); i++) {
            var process = key.processAt(i);
            process.accumulateNet(netByKey, runs == null ? 1 : runs[i]);
            process.accumulateInputKeys(inputKeys);
            includedPatterns.add(process.details);
        }

        expandRecursiveNetClosure(netByKey, inputKeys, includedPatterns);

        boolean hasPositiveNet = false;
        for (var entry : netByKey) {
            if (entry.getLongValue() > 0) {
                hasPositiveNet = true;
                break;
            }
        }

        return new RecursiveNet(key.requestIndex(), netByKey, inputKeys,
            hasPositiveNet && netByKey.get(key.what()) >= 0);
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

    private RecursiveSeed getRecursiveSeed(CraftingSimulationState inv, RecursiveNet recursiveNet, AEKey what,
                                           long locallyExtractedAmount) {
        for (AEKey seed : recursiveNet.inputKeys()) {
            if (recursiveNet.netByKey().get(seed) < 0 || isReserveProtectedMissingSeed(seed)) {
                continue;
            }
            long amount = getRecursiveSeedAmount(seed, recursiveNet.requestIndex());
            if (hasRecursiveSeedAvailability(this.networkInv, inv, seed, amount, locallyExtractedAmount,
                seed.equals(what))) {
                return new RecursiveSeed(seed, amount);
            }
        }
        return null;
    }

    private long getRecursiveSeedAmount(AEKey seed, int requestIndex) {
        int processCount = this.processStack.size();
        if (requestIndex >= 0 && requestIndex < processCount) {
            Object[] processStackElements = this.processStack.elements();
            for (int i = requestIndex; i < processCount; i++) {
                var process = ((CraftingTreeProcess) processStackElements[i]);
                long amount = process.getInputCount(seed);
                if (amount > 0) {
                    return amount;
                }
            }
        }
        return 1;
    }

    private RecursiveSeed getMissingRecursiveSeed(RecursiveNet recursiveNet, AEKey what) {
        int requestIndex = recursiveNet.requestIndex();
        if (requestIndex >= 0 && requestIndex < this.processStack.size()) {
            for (AEKey seed : recursiveNet.inputKeys()) {
                if (seed.equals(what) || recursiveNet.netByKey().get(seed) < 0 || isReserveProtectedMissingSeed(seed)) {
                    continue;
                }
                return new RecursiveSeed(seed, getRecursiveSeedAmount(seed, requestIndex));
            }
        }
        return null;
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
    public void craftGraphSeed(AEKey what, long amount, IPatternDetails growingPattern, CraftingSimulationState inventory)
        throws InterruptedException {
        for (var pattern : getCraftingFor(what)) {
            if (pattern == growingPattern || CraftingTreeProcess.emptyInputSlot(pattern) >= 0) continue;
            long output = getPatternOutputCount(pattern, what);
            if (output <= 0) continue;
            var marker = createCalculationMarker();
            var child = new ChildCraftingSimulationState(inventory);
            var root = new CraftingTreeNode(this.craftingService, this, what, 1, null, -1);
            var process = new CraftingTreeProcess(this.craftingService, this, pattern, root);
            try {
                process.request(child, divideCeil(amount, output));
                boolean addedMissing = false;
                for (var entry : this.missing) {
                    if (entry.getLongValue() > marker.missingItems().get(entry.getKey())) addedMissing = true;
                }
                for (var entry : this.recursiveMissingSeeds) {
                    if (entry.getLongValue() > marker.recursiveMissingSeeds().get(entry.getKey())) addedMissing = true;
                }
                if (!addedMissing && child.getAvailableAmount(what) >= amount) {
                    child.applyDiff(inventory);
                    return;
                }
            } catch (CraftBranchFailure ignored) {
                // This candidate cannot provide a real seed; try the next without changing the plan.
            }
            restoreCalculationMarker(marker);
        }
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
            this.mainThreadHandoffs++;
            this.mainThreadTask = task;
            this.monitor.notifyAll();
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
                        this.monitor.notifyAll();
                        // An already running callback must finish before the worker can unwind shared state.
                    }
                }
                if (this.cancelled) throw new CancellationException("Crafting calculation cancelled");
                if (task.failure instanceof RuntimeException e) throw e;
                if (task.failure instanceof Error e) throw e;
                return task.result;
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    private void reserveLocalBranch(AEKey what, long deficit, ChildCraftingSimulationState branchInv)
        throws InterruptedException, CraftBranchFailure {
        var graph = this.graph;
        var node = graph == null ? null : graph.getNodeFor(what);
        if (node != null && !node.isLocalUnit() && node.getLocalComponentId() < 0) {
            var feedback = CollectionLoops.findFirst(node.getInputs(), edge -> edge.producer() == node).orElse(null);
            long gain = feedback == null ? 0 : node.getOutputPerCraft() - feedback.amountPerCraft();
            if (gain > 0 && this.realSeededRecursiveKeys.contains(what)) {
                long times = divideCeil(deficit, gain);
                // The main plan already bootstrapped this loop. Plan its extra net production directly;
                // a local compatibility transaction would try to acquire the same seed a second time.
                for (var edge : node.getInputs()) {
                    if (edge == feedback) continue;
                    long needed = KeyAmounts.multiply(edge.inputKey(), edge.amountPerCraft(), times);
                    var input = new CraftingTreeNode(this.craftingService, this, edge.inputKey(), 1, null, -1);
                    input.request(branchInv, needed, null);
                }
                branchInv.insert(what, KeyAmounts.multiply(what, gain, times), Actionable.MODULATE);
                branchInv.addCrafting(node.getPattern(), times);
                branchInv.addStackBytes(what, feedback.amountPerCraft(), times);
                branchInv.addBytes(times);
                return;
            }
        }
        if (node != null && node.getLocalComponentId() >= 0) {
            var component = graph.getTopology().getComponents().get(node.getLocalComponentId());
            recordLocalReplan();
            var componentPlan = previewLocalComponent(component.nodes(), node, deficit, branchInv);
            commitLocalPlanWithBoundaries(componentPlan, branchInv);
            return;
        }
        if (node != null && node.isLocalUnit()) {
            var unitPlan = previewLocalUnit(what, node.getPatternCandidates(), deficit,
                Set.of(what), branchInv);
            commitLocalPlanWithBoundaries(unitPlan, branchInv);
            return;
        }

        var patterns = getCraftingFor(what);
        var unitPlan = previewLocalUnit(what, patterns, deficit, Set.of(what), branchInv);
        commitLocalPlanWithBoundaries(unitPlan, branchInv);
    }

    private RecursiveReserveBranchMarker createRecursiveReserveBranchMarker() {
        return new RecursiveReserveBranchMarker(createCalculationMarker());
    }

    private void restoreRecursiveReserveBranchMarker(RecursiveReserveBranchMarker marker) {
        restoreCalculationMarker(marker.calculationMarker());
    }

    /** A conversion can use spare inventory even if manufacturing its input would lead back to itself. */
    public boolean canSupplyFromSurplus(CraftingGraphNode node, IPatternDetails candidate, long made, CraftingPlan plan) {
        long demand = node.getDemandAmount();
        if (!node.getWhat().equals(output)) demand -= plan.usedItems().get(node.getWhat());
        if (demand <= 0 || plan.patternTimes().getLong(node.getPattern()) == 0
            || candidate instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(candidate)) return false;
        long crafts = divideCeil(demand, made);
        var structure = patternStructure(candidate);
        if (structure != null) {
            return !structure.inputs.anyMatch((key, perCraft) -> key.equals(node.getWhat())
                || (getNetworkAmount(key) - plan.usedItems().get(key)) / crafts < perCraft);
        }
        // Several slots may draw on the same key. Bound the sum before multiplying so that
        // an oversized speculative conversion never rejects the original valid plan.
        var inputs = candidate.getInputs();
        var reserved = new AEKey2LongMap.OpenHashMap(inputs.length);
        for (var input : inputs) {
            var options = input.possibleInputs();
            if (options.length != 1 || options[0].amount() <= 0 || input.getMultiplier() <= 0) return false;
            var key = options[0].what();
            if (key.equals(node.getWhat()) || input.getRemainingKey(key) != null) return false;
            long available = (getNetworkAmount(key) - plan.usedItems().get(key)) / crafts - reserved.getLong(key);
            if (available / input.getMultiplier() < options[0].amount()) return false;
            reserved.addTo(key, options[0].amount() * input.getMultiplier());
        }
        return true;
    }

    /**
     * A complete alternative may resolve contention even across different priorities. For a partial plan
     * keep the preferred producers unless a tied choice reduces a shortage without increasing any other.
     */
    private CraftingPlan tryAlternatives(CraftingPlan original, long productionAmount) throws InterruptedException {
        var priorityGraph = this.graph;
        var search = new AlternativeSearch(original, productionAmount);
        var scarcity = new Object2DoubleOpenHashMap<AEKey>();
        var pricing = new GraphBuilder(this);
        var plan = original;
        this.tryingAlternatives = true;
        try {
            for (int round = 0; round < ALTERNATIVE_ROUNDS; round++) {
                plan.missingItems().forEach((key, amount) -> scarcity.addTo(key, 1));
                var choices = timed("choosePatterns", () -> pricing.choosePatterns(priorityGraph, scarcity, original));
                if (choices.isEmpty()) break;
                if (round == 0 && choices.size() > 1) {
                    // First keep switches that do not introduce another scarce input. Aggregate prices
                    // alone can trade away one missing material for a larger shortage of another.
                    var focused = new Object2ObjectLinkedOpenHashMap<AEKey, IPatternDetails>();
                    for (var it = Object2ObjectMaps.fastIterator(choices); it.hasNext(); ) {
                        var entry = it.next();
                        var node = priorityGraph.getNodeFor(entry.getKey());
                        var candidate = entry.getValue();
                        if (!introducesShortage(node, candidate, original.missingItems())) {
                            focused.put(entry.getKey(), candidate);
                        }
                    }
                    if (!focused.isEmpty() && focused.size() < choices.size()) {
                        search.attempt(focused);
                        if (search.best.missingItems().isEmpty()) return search.best;
                    }
                }
                if (choices.size() > 1) {
                    for (var it = Object2ObjectMaps.fastIterator(choices); it.hasNext(); ) {
                        var entry = it.next();
                        search.queue(entry.getKey(), entry.getValue());
                    }
                }
                var alternative = search.attempt(choices);
                if (search.best.missingItems().isEmpty()) return search.best;
                if (alternative != null) plan = alternative;
            }
            search.tryIndividualChoices(priorityGraph);
            if (!search.best.missingItems().isEmpty() && !priorityGraph.hasRecursion()) {
                var joint = CraftingStockAssignment.propose(this, priorityGraph, original);
                if (joint != null) search.attempt(joint);
            }
            return search.best;
        } finally {
            this.tryingAlternatives = false;
            search.restoreBest();
        }
    }

    private boolean introducesShortage(CraftingGraphNode node, IPatternDetails candidate, KeyCounter missing) {
        for (var input : candidate.getInputs()) {
            var options = input.possibleInputs();
            if (options.length != 1) continue;
            var key = options[0].what();
            if (missing.get(key) > 0 && getPatternInputCount(node.getPattern(), key) == 0) return true;
        }
        return false;
    }

    private static boolean reducesShortages(KeyCounter missing, KeyCounter previous) {
        return !missing.anyMatch((key, count) -> count > previous.get(key))
            && previous.anyMatch((key, count) -> count > missing.get(key));
    }

    private final class AlternativeSearch {
        private final long amount;
        private final ObjectOpenHashSet<Object2ObjectMap<AEKey, IPatternDetails>> tried = new ObjectOpenHashSet<>();
        private final ObjectArrayList<Object2ObjectMap<AEKey, IPatternDetails>> pending = new ObjectArrayList<>();
        private final CraftingPlan originalPlan;
        private CraftingPlan best;
        private Object2ObjectMap<AEKey, IPatternDetails> bestChoices = Object2ObjectMaps.emptyMap();
        private CraftingGraph bestGraph = graph;
        private CraftingTreeNode bestTree = tree;
        private Object2ObjectOpenHashMap<AEKey, CraftBranchFailure> bestReasons = unavailableReasons;
        private CalculationMarker bestState;

        AlternativeSearch(CraftingPlan original, long amount) {
            this.originalPlan = original;
            this.best = original;
            this.amount = amount;
        }

        void queue(AEKey key, IPatternDetails candidate) {
            if (pending.size() >= PARTIAL_ALTERNATIVE_ATTEMPTS) return;
            var choice = Object2ObjectMaps.singleton(key, candidate);
            if (!pending.contains(choice)) pending.add(choice);
        }

        void tryIndividualChoices(CraftingGraph original) throws InterruptedException {
            // A wholesale switch can exhaust the substitute. Bound the number of producer trials, not the
            // number of unrelated single-producer nodes through which the request happened to pass.
            if (best == originalPlan) {
                var nodes = original.getAllNodes();
                for (int i = 0, size = nodes.size(); i < size && pending.size() < PARTIAL_ALTERNATIVE_ATTEMPTS; i++) {
                    var node = nodes.get(i);
                    var candidates = node.getPatternCandidates();
                    if (candidates.size() < 2 || node.getDemandAmount() == 0) continue;
                    // If prices tie, try producers that actually touch the shortage first.
                    var missing = originalPlan.missingItems();
                    if (missing.get(node.getWhat()) == 0
                        && CollectionLoops.noneMatch(node.getInputs(), edge -> missing.get(edge.inputKey()) > 0)) continue;
                    for (int j = 1, count = candidates.size(); j < count && pending.size() < PARTIAL_ALTERNATIVE_ATTEMPTS; j++)
                        queue(node.getWhat(), candidates.get(j));
                }
            }
            Object[] elements = pending.elements();
            for (int i = 0, size = pending.size(); i < size && !best.missingItems().isEmpty(); i++) {
                @SuppressWarnings("unchecked")
                var choice = (Object2ObjectMap<AEKey, IPatternDetails>) elements[i];
                if (bestChoices.isEmpty()) {
                    attempt(choice);
                } else {
                    // Preserve independent gains when the entire set competed for one substitute.
                    var combined = new Object2ObjectLinkedOpenHashMap<>(bestChoices);
                    combined.putAll(choice);
                    attempt(combined);
                }
            }
        }

        @Nullable
        CraftingPlan attempt(Object2ObjectMap<AEKey, IPatternDetails> choices) throws InterruptedException {
            if (!tried.add(choices)) return null;
            if (graph == bestGraph) bestState = createCalculationMarker();
            resetAttemptState();
            tree = null;
            unavailableReasons = null;
            try {
                graph = timed("buildAlternativeGraph",
                    () -> new GraphBuilder(CraftingCalculation.this, choices).buildGraph(output, amount));
                var plan = planGraph(graph, amount, System.nanoTime());
                if (best != originalPlan && cannotImprove(plan)) return plan;
                plan = repairPlan(plan);
                if (plan.missingItems().isEmpty() || improves(plan, choices)) {
                    best = plan;
                    bestChoices = choices;
                    bestGraph = graph;
                    bestTree = tree;
                    bestReasons = unavailableReasons;
                }
                return plan;
            } catch (CraftingCalculationFailure | AmountOverflowException | GraphBuilder.InvalidPatternException failure) {
                if (limitExceeded) throw failure;
                return null;
            }
        }

        private boolean cannotImprove(CraftingPlan plan) {
            // Only reject before replay if the candidate's fixed inputs exceed even the current
            // shortage allowance plus all unused stock, with no producer for the deficit.
            if (!plan.missingItems().anyMatch((key, count) -> count > best.missingItems().get(key))) return false;
            var deficits = CraftingCpuReplay.materialDeficits(plan, best.missingItems());
            return deficits != null && deficits.anyMatch((key, amount) ->
                amount > getNetworkAmount(key) - plan.usedItems().get(key)) && getMissingProducers(deficits).isEmpty();
        }

        private boolean improves(CraftingPlan candidate, Object2ObjectMap<AEKey, IPatternDetails> choices)
            throws InterruptedException {
            if (!reducesShortages(candidate.missingItems(), best.missingItems())) return false;
            if (!(craftingService instanceof CraftingService service)) return false;
            for (var it = Object2ObjectMaps.fastIterator(choices); it.hasNext(); ) {
                var entry = it.next();
                if (!service.hasTopPriority(entry.getKey(), entry.getValue())) return false;
            }
            if (plansKnownToRun.contains(candidate)) return true;
            if (!CraftingCpuReplay.runs(candidate, CraftingCalculation.this)) return false;
            plansKnownToRun.add(candidate);
            return true;
        }

        void restoreBest() {
            if (graph == bestGraph) return;
            resetAttemptState();
            restoreCalculationMarker(bestState);
            graph = bestGraph;
            tree = bestTree;
            unavailableReasons = bestReasons;
        }
    }

    /**
     * Plans native nodes and component-local compatibility transactions without restarting the request as a tree.
     */
    private @NotNull CraftingPlan planGraph(CraftingGraph graph, long productionAmount,
                                            long graphCalculationStart) throws InterruptedException {
        var previousMinimums = this.minimumPatternCrafts;
        this.minimumPatternCrafts = new Reference2LongOpenHashMap<>();
        var boundaryOverrides = new Reference2ObjectOpenHashMap<CraftingGraphNode, KeyCounter>();
        CraftingPlan beforeIncrease = null;
        KeyCounter previousDeficits = null;
        try {
            for (int pass = 0; pass < MAX_GRAPH_REPLANS; pass++) {
                if (pass > 0) {
                    resetAttemptState();
                    graph.resetForReuse();
                    graph.getRootNode().setDemandAmount(productionAmount);
                    this.graph = graph;
                }
                boundaryOverrides.forEach(CraftingGraphNode::setPlannedBoundaryDemands);
                CraftingPlan plan;
                try {
                    plan = planGraphOnce(graph, productionAmount, graphCalculationStart);
                } catch (LocalBoundaryChanged changed) {
                    boolean progressed = false;
                    for (var it = Object2ObjectMaps.fastIterator(changed.changes()); it.hasNext(); ) {
                        var change = it.next();
                        var consumer = change.getKey();
                        var demands = boundaryOverrides.computeIfAbsent(consumer, node -> KeyCounter.checked());
                        for (var entry : change.getValue()) {
                            var key = entry.getKey();
                            long amount = entry.getLongValue();
                            long previous = demands.get(key);
                            progressed |= amount > previous;
                            demands.set(key, Math.max(previous, amount));
                            if (CollectionLoops.noneMatch(consumer.getInputs(), edge -> edge.inputKey().equals(key))) {
                                new GraphBuilder(this).addBoundary(graph, consumer, key, amount);
                                progressed = true;
                            }
                        }
                    }
                    if (!progressed) {
                        this.stalledMaterial = Object2ObjectMaps.fastIterator(changed.changes()).next().getKey().getWhat();
                        // Repeating the same allocation against the same snapshot cannot change the outcome.
                        // Let the bounded conversion solver or another graph choice handle this branch now.
                        throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingLocalPlanningLimit,
                            this.output.getDisplayName().createCopy(), Long.toString(productionAmount), Integer.toString(pass + 1));
                    }
                    recordLocalReplan();
                    continue;
                }
                // planGraphOnce proves exact native acyclic plans, including their single-output resource flow.
                // Local transactions, secondary outputs and cycles still require the full material ledger.
                if (this.plansKnownToRun.contains(plan)) {
                    recordPerformanceCount("materialDeficitProofReused", 1);
                    return plan;
                }
                var deficits = timed("verify-material-deficits", () -> CraftingCpuReplay.materialDeficits(plan));
                if (deficits == null || deficits.isEmpty()) return plan;
                // A secondary output can cost more of the same material upstream than it returns.
                // Repeating a non-improving allocation can also grow several deficits at once.
                if (beforeIncrease != null && coversMissing(deficits, previousDeficits)
                    && coversMissing(plan.missingItems(), beforeIncrease.missingItems()))
                    return withMaterialDeficits(beforeIncrease, previousDeficits);
                beforeIncrease = plan;
                previousDeficits = deficits;
                boolean changed = false;
                for (var deficit : deficits) {
                    for (var node : graph.getAllNodes()) {
                        var pattern = node.getPattern();
                        if (pattern == null || (node.isLocalUnit() && !"alternative-producers".equals(node.getLocalReason()))
                            || node.getWhat().equals(deficit.getKey())) continue;
                        long net = getPatternOutputCount(pattern, deficit.getKey());
                        for (var input : pattern.getInputs()) {
                            var options = input.possibleInputs();
                            if (options.length != 1) {
                                net = 0;
                                break;
                            }
                            var first = options[0];
                            if (first.what().equals(deficit.getKey()))
                                net = LongMath.saturatedSubtract(net, KeyAmounts.multiply(first.what(), first.amount(), input.getMultiplier()));
                        }
                        if (net <= 0) continue;
                        long required = KeyAmounts.add(deficit.getKey(), plan.patternTimes().getLong(pattern),
                            divideCeil(deficit.getLongValue(), net));
                        if (required <= minimumPatternCrafts.getLong(pattern)) continue;
                        minimumPatternCrafts.put(pattern, required);
                        changed = true;
                        break;
                    }
                }
                if (changed) continue;
                // A non-productive conversion component can only consume a finite real seed. Its residual
                // material deficit is an external shortage, not a reason to restart the request as a tree.
                return withMaterialDeficits(plan, deficits);
            }
            throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingLocalPlanningLimit,
                this.output.getDisplayName().createCopy(), Long.toString(productionAmount), Integer.toString(MAX_GRAPH_REPLANS));
        } finally {
            this.minimumPatternCrafts = previousMinimums;
        }
    }

    private static boolean coversMissing(KeyCounter current, KeyCounter previous) {
        for (var entry : previous)
            if (current.get(entry.getKey()) < entry.getLongValue()) return false;
        return true;
    }

    private CraftingPlan withMaterialDeficits(CraftingPlan plan, KeyCounter deficits) {
        // This is a net shortfall after accounting for all supplies, including any legitimate starting seed.
        if (deficits.get(this.output) >= plan.finalOutput().amount())
            throw new CraftingCalculationFailure(PlayerMessages.CraftingNoNetOutput);
        var missing = KeyCounter.checked();
        missing.addAll(plan.missingItems());
        missing.addAll(deficits);
        return plan.withContents(plan.usedItems(), plan.emittedItems(), missing, plan.patternTimes(), this);
    }

    private CraftingPlan planGraphOnce(CraftingGraph graph, long productionAmount,
                                       long graphCalculationStart) throws InterruptedException {
        recordPerformanceCount("graphNodes", graph.getNodeCount());
        recordPerformanceCount("graphEdges", graph.getEdgeCount());
        var topology = graph.getTopology();
        var components = topology.getComponents();
        int componentCount = components.size();
        var compiled = graph.compiled();
        var indexed = compiled == null ? null : compiled.newAttemptFromSnapshot(this, this.networkInv);
        var propagation = indexed == null ? new DemandPropagation(this) : null;
        timed("propagateDemand", () -> {
            if (indexed == null) propagation.propagate(graph, new ChildCraftingSimulationState(this.networkInv));
            else indexed.propagate();
            return null;
        });
        boolean hasLocalComponents = false;
        boolean hasLocalUnits = false;
        var nodes = graph.getAllNodes();
        int nodeCount = nodes.size();
        Int2ObjectOpenHashMap<long[]> componentRequests = null;
        for (int round = 0; indexed == null && round < MAX_GRAPH_REPLANS; round++) {
            boolean discovered = false;
            var changedBoundaries = new Object2ObjectLinkedOpenHashMap<CraftingGraphNode, KeyCounter>();
            for (int i = 0; i < componentCount; i++) {
                var component = components.get(i);
                if (!component.cyclic() || component.nodes().getFirst().getLocalComponentId() < 0) continue;
                // Membership and order are fixed for this topology. Reuse one primitive snapshot per local SCC.
                var members = component.nodes();
                if (componentRequests == null) componentRequests = new Int2ObjectOpenHashMap<>();
                var requests = componentRequests.get(component.id());
                boolean changed = requests == null;
                int memberCount = members.size();
                if (changed) {
                    requests = new long[memberCount];
                    componentRequests.put(component.id(), requests);
                }
                for (int j = 0; j < memberCount; j++) {
                    long amount = members.get(j).getDemandAmount();
                    changed |= requests[j] != amount;
                    requests[j] = amount;
                }
                if (!changed) continue;
                try {
                    var plan = previewLocalComponent(component.nodes(), this.networkInv);
                    graph.setLocalComponentPlan(component.id(), plan);
                    for (var entry : plan.boundaryDemands()) {
                        boolean connected = CollectionLoops.anyMatch(component.nodes(), node -> CollectionLoops.anyMatch(node.getInputs(),
                            edge -> edge.inputKey().equals(entry.getKey())));
                        if (!connected)
                            changedBoundaries.computeIfAbsent(component.nodes().getFirst(), node -> KeyCounter.checked())
                                             .set(entry.getKey(), entry.getLongValue());
                    }
                    hasLocalComponents = true;
                    discovered = true;
                } catch (CraftBranchFailure failure) {
                    throw reported(failure);
                }
            }
            for (int i = 0; i < nodeCount; i++) {
                var node = nodes.get(i);
                if (!node.isLocalUnit() || node.getLocalComponentId() >= 0 || node.getProductionDemand() <= 0) continue;
                if (topology.isCyclic(node)) {
                    var scc = graph.getSccPlan(topology.getComponentId(node));
                    if (scc != null && !scc.local()) continue;
                }
                var old = graph.getLocalUnitPlan(node);
                if (old != null && old.requestedAmount() == node.getProductionDemand()) continue;
                try {
                    var discovery = previewLocalUnit(node.getWhat(), node.getPatternCandidates(),
                        node.getProductionDemand(), Set.of(node.getWhat()), this.networkInv);
                    var boundaries = discovery.boundaryDemands();
                    var previous = node.getPlannedBoundaryDemands();
                    if (previous != null)
                        previous.forEach((key, amount) -> boundaries.set(key, Math.max(boundaries.get(key), amount)));
                    node.setPlannedBoundaryDemands(boundaries);
                    for (var entry : boundaries)
                        if (CollectionLoops.noneMatch(node.getInputs(), edge -> edge.inputKey().equals(entry.getKey())))
                            changedBoundaries.computeIfAbsent(node, ignored -> KeyCounter.checked()).set(entry.getKey(), entry.getLongValue());
                    graph.setLocalUnitPlan(node, discovery);
                    hasLocalUnits = true;
                    discovered = true;
                } catch (CraftBranchFailure failure) {
                    throw reported(failure);
                }
            }
            if (!changedBoundaries.isEmpty()) throw new LocalBoundaryChanged(changedBoundaries);
            if (!discovered) break;
            if (round == MAX_GRAPH_REPLANS - 1)
                throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingLocalPlanningLimit,
                    this.output.getDisplayName().createCopy(), Long.toString(productionAmount), Integer.toString(MAX_GRAPH_REPLANS));
            for (int i = 0; i < nodeCount; i++) nodes.get(i).resetPlanningAmounts();
            graph.getRootNode().setDemandAmount(productionAmount);
            propagation.propagate(graph, new ChildCraftingSimulationState(this.networkInv));
        }
        if (isPerformanceTrackingEnabled()) {
            long localUnits = indexed == null ? CollectionLoops.count(nodes, CraftingGraphNode::isLocalUnit) : 0;
            recordPerformanceCount("localUnits", localUnits);
            recordPerformanceCount("nativeUnits", nodeCount - localUnits);
        }

        int sccUnits = 0;
        for (int i = 0; i < componentCount; i++) {
            var component = components.get(i);
            if (!component.cyclic()) continue;
            sccUnits++;
            var sccPlan = graph.getSccPlan(component.id());
            if (sccPlan != null && sccPlan.local()) {
                this.attemptMetrics.recordLocalScc();
            } else {
                this.attemptMetrics.recordNativeScc();
            }
        }
        recordPerformanceCount("sccUnits", sccUnits);

        var craftingInventory = new ChildCraftingSimulationState(this.networkInv);
        var displayBuilder = timed("applyGraph", () -> indexed == null
            ? new GraphExecutor(this, graph).applyGraph(craftingInventory) : indexed.apply(graph, craftingInventory));
        if (indexed != null) recordPerformanceCount("compiledGraph", 1);
        boolean exactIndexedOutputs = indexed != null && indexed.verifiesOutputAmounts(craftingInventory.getCrafts());

        // Producers applied later can supply a byproduct consumed earlier. Reconcile the final ledger;
        // executable CPU replay below still requires a real bootstrap seed for any resulting resource cycle.
        ReferenceOpenHashSet<Object> assemblerInputs = null;
        if (!exactIndexedOutputs) for (var entry : this.missing) {
            if (entry.getLongValue() <= 0 || entry.getKey().equals(this.output)) continue;
            if (this.recursiveMissingSeeds.get(entry.getKey()) > 0) continue;
            // Primary keys are compared by identity. Index them once, only if a shortage needs reconciliation.
            if (assemblerInputs == null) {
                assemblerInputs = new ReferenceOpenHashSet<>();
                for (var it = Object2LongMaps.fastIterator(craftingInventory.getCrafts()); it.hasNext(); ) {
                    var pattern = it.next().getKey();
                    if (!(pattern instanceof IAssemblerPattern)) continue;
                    for (var input : pattern.getInputs()) {
                        for (var possible : input.possibleInputs()) assemblerInputs.add(possible.what().getPrimaryKey());
                    }
                }
            }
            if (assemblerInputs.contains(entry.getKey().getPrimaryKey())) continue;
            long supplied = craftingInventory.extract(entry.getKey(), entry.getLongValue(), Actionable.MODULATE);
            if (supplied > 0) entry.setValue(entry.getLongValue() - supplied);
        }
        this.missing.removeZeros();

        if (!exactIndexedOutputs) {
            applyRecursiveIngredientReserve(craftingInventory);
            clearResolvedRecursiveMissingItems(craftingInventory);
            addRecursiveMissingSeedsToPlan();
        }
        craftingInventory.addBytes((double) graph.getNodeCount() * 8);
        this.attemptMetrics.recordGraphCalculation(System.nanoTime() - graphCalculationStart);

        var plan = CraftingSimulationState.buildCraftingPlan(
            craftingInventory, this, productionAmount, displayBuilder);
        if (exactIndexedOutputs) plan.recordIndexedOutputAmounts(indexed);
        // The graph proves balance for native acyclic plans. Assembler callbacks can still reject their fixed inputs.
        if (!topology.isCondensed() && !hasLocalUnits && !hasLocalComponents
            && (exactIndexedOutputs || CraftingCpuReplay.validatesNativeRecipes(plan, this))) {
            this.plansKnownToRun.add(plan);
        }
        return plan;
    }

    private void applyRecursiveIngredientReserve(CraftingSimulationState inv) throws InterruptedException {
        if (this.recursiveIngredientReserveAmount <= 0 || this.recursiveReserveCandidates.isEmpty()) {
            return;
        }

        var protectedMissingSeeds = getRecursiveMissingSeedsMarker();
        this.reserveProtectedMissingSeeds = protectedMissingSeeds;
        this.applyingRecursiveIngredientReserve = true;
        try {
            var reserveCandidates = new ObjectArrayList<AEKey>();
            this.recursiveReserveCandidates.forEach((entryKey, entryAmount) -> reserveCandidates.add(entryKey));
            for (int i = 0, iLimit = reserveCandidates.size(); i < iLimit; i++) {
                var what = reserveCandidates.get(i);
                if (protectedMissingSeeds.get(what) > 0) {
                    continue;
                }

                long reservePerBatch = this.recursiveReserveCandidates.get(what);
                if (reservePerBatch <= 0) {
                    continue;
                }

                long targetReserve = Math.min(
                    LongMath.saturatedMultiply(this.recursiveIngredientReserveAmount, reservePerBatch),
                    inv.getOriginalAmount(what));
                if (targetReserve <= 0) {
                    continue;
                }

                long available = inv.getAvailableAmount(what);
                if (available >= targetReserve) {
                    continue;
                }

                long deficit = targetReserve - available;
                if (getCraftingFor(what).isEmpty()) {
                    long returned = inv.returnExtractedForReserve(what, deficit);
                    if (returned > 0) {
                        this.missing.add(what, returned);
                    }
                    continue;
                }

                var branchInv = new ChildCraftingSimulationState(inv);
                var branchMarker = createRecursiveReserveBranchMarker();
                this.recursiveReserveBlockedByMissingSeed = false;
                try {
                    reserveLocalBranch(what, deficit, branchInv);
                    if (this.recursiveReserveBlockedByMissingSeed) {
                        restoreRecursiveReserveBranchMarker(branchMarker);
                        continue;
                    }
                    branchInv.applyDiff(inv);
                    addRecursiveReserveDisplayRequest(what, deficit);
                } catch (CraftBranchFailure failure) {
                    if (this.recursiveReserveBlockedByMissingSeed) {
                        restoreRecursiveReserveBranchMarker(branchMarker);
                        continue;
                    }
                    if (failure.hasExplicitMessageKey()) {
                        throw reported(failure);
                    }
                    restoreRecursiveReserveBranchMarker(branchMarker);
                    this.missing.add(what, deficit);
                } finally {
                    this.recursiveReserveBlockedByMissingSeed = false;
                }
            }
        } finally {
            restoreProtectedRecursiveMissingSeeds(protectedMissingSeeds);
            this.applyingRecursiveIngredientReserve = false;
            this.reserveProtectedMissingSeeds = null;
            this.recursiveReserveBlockedByMissingSeed = false;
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
        for (var entryIterator = Reference2LongMaps.fastIterator(delta.recursiveDisplayRequests()); entryIterator.hasNext(); ) {
            var entry = entryIterator.next();
            addRecursiveDisplayRequest(entry.getKey(), entry.getLongValue());
        }
        addIntermediateFinalOutput(delta.intermediateFinalOutputAmount());
    }

    /**
     * The cycle the request for an item being requested further up runs around: the items requested from that request
     * down, and the patterns of the processes between them.
     */
    @Nullable
    NoNetOutputCycle describeCycle(AEKey what) {
        int requestIndex = this.requestStack.lastIndexOf(what);
        if (requestIndex < 0) {
            return null;
        }
        var items = new ObjectArrayList<>(this.requestStack.subList(requestIndex, this.requestStack.size()));
        items.add(what);
        var patterns = new ObjectArrayList<IPatternDetails>();
        Object[] processStackElements = this.processStack.elements();
        for (int i = requestIndex, iLimit = this.processStack.size(); i < iLimit; i++) {
            patterns.add(((CraftingTreeProcess) processStackElements[i]).getDetails());
        }
        return NoNetOutputCycle.of(items, patterns);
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
        restoreRecursiveDisplayRequestsMarker(marker.recursiveDisplayRequests());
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
        this.recursiveReserveBlockedByMissingSeed = marker.recursiveReserveBlockedByMissingSeed();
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
            getRecursiveDisplayRequestsMarker(),
            getIntermediateFinalOutputMarker(),
            reserveProtectedMissingSeeds,
            this.missingSuppression,
            this.recursiveMissingSeedSuppression,
            this.applyingRecursiveIngredientReserve,
            this.recursiveReserveBlockedByMissingSeed);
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
            getRecursiveDisplayRequestsDelta(before.recursiveDisplayRequests()),
            Math.max(0, this.intermediateFinalOutputAmount - before.intermediateFinalOutputAmount()));
    }

    Reference2LongMap<CraftingTreeNode> getRecursiveDisplayRequestsMarker() {
        return this.recursiveDisplayRequests.isEmpty() ? Reference2LongMaps.emptyMap()
            : Reference2LongMaps.unmodifiable(new Reference2LongOpenHashMap<>(this.recursiveDisplayRequests));
    }

    /**
     * Starts a legacy compatibility unit. Requests outside {@code scope} are exposed as graph boundary demands instead
     * of recursively expanding another legacy subtree.
     */
    public LocalUnitContext enterLocalUnit(Set<AEKey> scope) {
        if (this.localUnitMode) {
            throw new IllegalStateException("Nested local crafting units are not supported");
        }
        boolean memoReplayEnabled = this.memoReplayEnabled;
        this.localOperations = 0;
        this.localOperationLimit = Math.max(100_000L, (long) scope.size() * 4096);
        this.localUnitMode = true;
        this.localUnitScope = Set.copyOf(scope);
        this.localBoundaryDemands = KeyCounter.checked();
        this.memoReplayEnabled = false;
        return new LocalUnitContext(this, createCalculationMarker(), memoReplayEnabled);
    }

    boolean interceptLocalBoundaryRequest(AEKey what, long amount, CraftingSimulationState inventory) {
        var boundaryDemands = this.localBoundaryDemands;
        if (!this.localUnitMode || this.localUnitScope == null || boundaryDemands == null
            || inLocalScope(what)) {
            return false;
        }
        if (amount > 0) {
            inventory.recordBoundaryRequest(what, amount);
        }
        return true;
    }

    boolean interceptLocalBoundaryAvailability(AEKey what) {
        var boundaryDemands = this.localBoundaryDemands;
        return this.localUnitMode && this.localUnitScope != null && boundaryDemands != null
            && !inLocalScope(what);
    }

    long localBoundaryAvailability(AEKey key, CraftingSimulationState inventory, long wanted, long unit)
        throws InterruptedException {
        long available = Math.max(inventory.getAvailableAmount(key), boundaryCapacity(key, null));
        return Math.min(wanted, available / unit);
    }

    // A successful local request can be a promise to supply its ingredients later. Check these
    // promises before committing to one of several interchangeable producers.
    boolean canSupplyBoundaries(CraftingSimulationState trial) throws InterruptedException {
        if (!this.localUnitMode) return true;
        for (var entry : trial.getBoundaryDemands()) {
            var key = entry.getKey();
            long reserved = trial.getReservedBoundaryAmount(key);
            // Some of the original stock may already have funded an earlier grid in this trial.
            long production = Math.max(0, boundaryCapacity(key, null) - getNetworkAmount(key));
            if (LongMath.saturatedAdd(trial.getAvailableAmount(key), production) < reserved) return false;
        }
        return true;
    }

    private long boundaryCapacity(AEKey key, @Nullable Set<AEKey> visiting) throws InterruptedException {
        long cached = this.boundaryCapacities.getLong(key);
        if (cached != 0 || this.boundaryCapacities.containsKey(key)) return cached;
        handlePausing();
        long stocked = getNetworkAmount(key);
        if (visiting == null) visiting = new ObjectOpenHashSet<>();
        if (!visiting.add(key)) return stocked;
        long capacity = stocked;
        if (canEmitFor(key)) {
            capacity = Long.MAX_VALUE;
        } else {
            var patterns = getCraftingFor(key);
            Object[] elements = patterns instanceof ObjectArrayList<?> list ? list.elements() : null;
            for (int i = 0, size = patterns.size(); i < size; i++) {
                var pattern = elements == null ? patterns.get(i) : (IPatternDetails) elements[i];
                if (PseudoPatternDetails.isPseudo(pattern) || !hasFixedAssemblerResult(pattern)) {
                    capacity = Long.MAX_VALUE;
                    break;
                }
                long made = getPatternOutputCount(pattern, key);
                if (made <= 0) continue;
                long times = Long.MAX_VALUE, feedback = 0;
                var fixedInputs = KeyCounter.checked();
                for (var input : pattern.getInputs()) {
                    var options = input.possibleInputs();
                    if (options.length == 1) {
                        var option = options[0];
                        long amount = KeyAmounts.multiply(option.what(), option.amount(), input.getMultiplier());
                        if (option.what().equals(key)) feedback = KeyAmounts.add(key, feedback, amount);
                        else fixedInputs.add(option.what(), amount);
                    } else {
                        long templates = 0;
                        var seen = new ObjectOpenHashSet<AEKey>();
                        for (var option : options)
                            if (seen.add(option.what())) templates = LongMath.saturatedAdd(templates,
                                boundaryCapacity(option.what(), visiting) / option.amount());
                        times = Math.min(times, templates / input.getMultiplier());
                    }
                }
                // Multiple grid slots draw from the same raw stock, including in intermediate recipes.
                for (var input : fixedInputs) {
                    times = Math.min(times, boundaryCapacity(input.getKey(), visiting) / input.getLongValue());
                }
                if (feedback > 0) {
                    if (stocked < feedback || made <= feedback) times = 0;
                    made = Math.max(0, made - feedback);
                }
                capacity = LongMath.saturatedAdd(capacity, LongMath.saturatedMultiply(times, made));
            }
        }
        visiting.remove(key);
        this.boundaryCapacities.put(key, capacity);
        return capacity;
    }

    private boolean inLocalScope(AEKey what) {
        if (this.localUnitScope.contains(what)) return true;
        for (var key : this.localUnitScope) {
            if (key.getPrimaryKey() == what.getPrimaryKey()) return true;
        }
        return false;
    }

    boolean isLocalUnitMode() {
        return this.localUnitMode;
    }

    private void commitLocalPlanWithBoundaries(LocalPatternPlan plan,
                                               ChildCraftingSimulationState parent)
        throws CraftBranchFailure {
        var marker = createCalculationMarker();
        var transaction = new ChildCraftingSimulationState(parent);
        try {
            plan.commit(this, transaction);
            extractLocalBoundaries(plan.boundarySupply(), transaction);
            transaction.applyDiff(parent);
        } catch (RuntimeException | Error failure) {
            restoreCalculationMarker(marker);
            throw failure;
        }
    }

    private void commitLocalPlanWithBoundaries(LocalComponentPlan plan,
                                               ChildCraftingSimulationState parent)
        throws CraftBranchFailure {
        var marker = createCalculationMarker();
        var transaction = new ChildCraftingSimulationState(parent);
        try {
            plan.commit(this, transaction);
            extractLocalBoundaries(plan.boundarySupply(), transaction);
            transaction.applyDiff(parent);
        } catch (RuntimeException | Error failure) {
            restoreCalculationMarker(marker);
            throw failure;
        }
    }

    private KeyCounter exitLocalUnit() {
        if (!this.localUnitMode || this.localBoundaryDemands == null) {
            throw new IllegalStateException("No local crafting unit is active");
        }
        var result = KeyCounter.checked();
        result.addAll(this.localBoundaryDemands);
        this.localUnitMode = false;
        this.localUnitScope = null;
        this.localBoundaryDemands = null;
        return result;
    }

    private void restoreLocalUnitDefaults(boolean memoReplayEnabled) {
        this.memoReplayEnabled = memoReplayEnabled;
    }

    private void restoreProtectedRecursiveMissingSeeds(KeyCounter protectedSeeds) {
        protectedSeeds.forEach((entryKey, entryAmount) -> {
            long current = this.recursiveMissingSeeds.get(entryKey);
            if (current < entryAmount) {
                this.recursiveMissingSeeds.add(entryKey, entryAmount - current);
            }
        });
    }

    private void addRecursiveMissingSeedsToPlan() {
        this.recursiveMissingSeeds.forEach((entryKey, entryAmount) -> {
            if (hasRealSeededRecursiveRequestFor(entryKey) || this.realRecursiveSeeds.contains(entryKey)
                || this.realSeededRecursiveKeys.contains(entryKey)
                || this.missing.get(entryKey) >= entryAmount) {
                return;
            }
            this.missing.add(entryKey, entryAmount);
        });
    }

    private void addRecursiveReserveDisplayRequest(AEKey what, long amount) {
        var tree = this.tree;
        if (tree == null) {
            return;
        }
        var displayNode = tree.findDisplayNodeFor(what);
        if (displayNode != null) {
            addRecursiveDisplayRequest(displayNode, amount);
        }
    }

    private void clearResolvedRecursiveMissingItems(CraftingSimulationState inv) {
        if (this.missing.isEmpty()) return;
        var resolved = new ObjectArrayList<AEKey>();
        var net = new AEKey2LongMap.CheckedOpenHashMap(this.missing.size());
        this.missing.forEach((key, amount) -> {
            if (this.realSeededRecursiveKeys.contains(key) || this.realRecursiveSeeds.contains(key)
                || hasRealSeededRecursiveRequestFor(key)) {
                resolved.add(key);
            } else if (this.recursiveMissingSeeds.get(key) <= 0) {
                net.put(key, 0);
            }
        });
        inv.addNetCraftedAmounts(net);
        net.forEachEntry((key, amount) -> {
            if (amount >= this.missing.get(key)) resolved.add(key);
        });
        Object[] keys = resolved.elements();
        for (int i = 0, size = resolved.size(); i < size; i++) this.missing.remove((AEKey) keys[i]);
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
        for (AEKey recursiveRoot : this.realSeededRecursiveRequests) {
            var recursiveNet = getRecursiveNet(recursiveRoot);
            if (recursiveNet != null && recursiveNet.netByKey().get(seed) >= 0) {
                return true;
            }
        }
        return false;
    }

    private boolean isReserveProtectedMissingSeed(AEKey what) {
        return this.reserveProtectedMissingSeeds != null && this.reserveProtectedMissingSeeds.get(what) > 0;
    }

    private void addRecursiveReserveCandidates(RecursiveNet recursiveNet) {
        recursiveNet.netByKey().forEach((entryKey, entryAmount) -> {
            if (entryAmount < 0 || isReserveProtectedMissingSeed(entryKey)) {
                return;
            }

            long reservePerBatch = entryAmount;
            if (reservePerBatch <= 0 && recursiveNet.inputKeys().contains(entryKey)) {
                reservePerBatch = getRecursiveSeedAmount(entryKey, recursiveNet.requestIndex());
            }
            if (reservePerBatch <= 0) {
                return;
            }

            long existing = this.recursiveReserveCandidates.get(entryKey);
            if (existing < reservePerBatch) {
                this.recursiveReserveCandidates.add(entryKey, reservePerBatch - existing);
            }
        });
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

    Reference2LongMap<CraftingTreeNode> getRecursiveDisplayRequestsDelta(
        Reference2LongMap<CraftingTreeNode> marker) {
        Reference2LongOpenHashMap<CraftingTreeNode> delta = null;
        for (var entryIterator = Reference2LongMaps.fastIterator(this.recursiveDisplayRequests); entryIterator.hasNext(); ) {
            var entry = entryIterator.next();
            long valueDelta = entry.getLongValue() - marker.getOrDefault(entry.getKey(), 0L);
            if (valueDelta > 0) {
                if (delta == null)
                    delta = new Reference2LongOpenHashMap<>(Math.min(4, this.recursiveDisplayRequests.size()));
                delta.put(entry.getKey(), valueDelta);
            }
        }
        return delta == null ? Reference2LongMaps.emptyMap() : Reference2LongMaps.unmodifiable(delta);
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

    public @Nullable CraftingTreeNode getTree() {
        return tree;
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

    void addRecursiveDisplayRequest(CraftingTreeNode node, long amount) {
        this.recursiveDisplayRequests.put(node,
            KeyAmounts.add(node.getWhat(), this.recursiveDisplayRequests.getLong(node), amount));
    }

    long getRecursiveDisplayRequest(CraftingTreeNode node) {
        return this.recursiveDisplayRequests.getOrDefault(node, 0L);
    }

    void restoreRecursiveDisplayRequestsMarker(Reference2LongMap<CraftingTreeNode> marker) {
        this.recursiveDisplayRequests.clear();
        this.recursiveDisplayRequests.putAll(marker);
    }

    KeyCounter getAddedRecursiveMissingSeeds(KeyCounter marker) {
        return positiveCounterDelta(marker, this.recursiveMissingSeeds);
    }

    KeyCounter getClearedRecursiveMissingSeeds(KeyCounter marker) {
        return positiveCounterDelta(this.recursiveMissingSeeds, marker);
    }

    void addRecursiveDisplayRequests(Reference2LongMap<CraftingTreeNode> delta) {
        for (var entryIterator = Reference2LongMaps.fastIterator(delta); entryIterator.hasNext(); ) {
            var entry = entryIterator.next();
            addRecursiveDisplayRequest(entry.getKey(), entry.getLongValue());
        }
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

    /**
     * returns true if this needs more simulation.
     *
     * @param micros microseconds of simulation
     * @return true if this needs more simulation
     */
    public boolean simulateFor(int micros) {
        synchronized (this.monitor) {
            if (this.done || this.cancelled) {
                return false;
            }

            this.watch.reset();
            this.watch.start();
            this.time = micros;
            this.running = true;
            invalidateMachineLocationCaches();

            AELog.craftingDebug("main thread is now going to sleep");

            this.monitor.notifyAll();
        }
        while (true) {
            MainThreadTask<?> task;
            synchronized (this.monitor) {
                if (!this.running || this.cancelled) {
                    AELog.craftingDebug("main thread is now active");
                    return !this.done && !this.cancelled;
                }
                task = this.mainThreadTask;
                if (task == null) {
                    try {
                        this.monitor.wait();
                    } catch (InterruptedException e) {
                        cancel();
                        Thread.currentThread().interrupt();
                        return false;
                    }
                    continue;
                }
                this.mainThreadTask = null;
                task.started = true;
            }
            // Never hold the monitor across external code. The worker awaits completion even if it is canceled.
            task.execute();
            synchronized (this.monitor) {
                task.completed = true;
                this.monitor.notifyAll();
            }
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

    boolean hasMemoSideEffects(CraftingTreeNode.MemoSnapshot before) {
        if (this.intermediateFinalOutputAmount > before.snapshotIntermediateFinalOutput()
            || !before.snapshotRealSeededRecursiveRequests().containsAll(this.realSeededRecursiveRequests)
            || !before.snapshotRealRecursiveSeeds().containsAll(this.realRecursiveSeeds)
            || !before.snapshotRealSeededRecursiveKeys().containsAll(this.realSeededRecursiveKeys)) return true;
        for (var entry : this.missing) {
            if (entry.getLongValue() > before.snapshotMissing().get(entry.getKey())) return true;
        }
        // Both added and cleared recursive missing seeds invalidate independent replay.
        for (var entry : this.recursiveMissingSeeds) {
            if (entry.getLongValue() != before.snapshotRecursiveMissingSeeds().get(entry.getKey())) return true;
        }
        for (var entry : before.snapshotRecursiveMissingSeeds()) {
            if (entry.getLongValue() != this.recursiveMissingSeeds.get(entry.getKey())) return true;
        }
        for (var entryIterator = Reference2LongMaps.fastIterator(this.recursiveDisplayRequests); entryIterator.hasNext(); ) {
            var entry = entryIterator.next();
            if (entry.getLongValue() > before.snapshotRecursiveDisplayRequests().getLong(entry.getKey())) return true;
        }
        return false;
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
     * Stock available to this calculation, excluding finished goods protected by a production order.
     */
    long getNetworkAmount(AEKey what) {
        return this.networkInv.getSnapshotAmount(what);
    }

    World getLevel() {
        return this.level;
    }

    void putMemoResult(MemoKey key, @Nullable MemoResult result) {
        // Only complete, independent inventory transactions reach here; side effects are checked before freezing.
        if (isMemoRecording() && result != null) this.memoCache.put(key, result);
    }

    private void logCraftingJob(ICraftingPlan plan) {
        if (this.actionSourceName != null) {
            StringBuilder message = new StringBuilder();
            message.append("CraftingCalculation issued by %s requesting [%dx%s] breakdown:\n".formatted(
                this.actionSourceName, this.requestedAmount, this.output));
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

    private static String getActionSourceName(ICraftingSimulationRequester requester) {
        var actionSource = requester.getActionSource();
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
        var tree = this.tree;
        if (tree != null) {
            return tree.hasMultiplePaths();
        }
        var graph = this.graph;
        return graph != null && graph.hasMultiplePaths();
    }

    int getTreeDepth() {
        var tree = this.tree;
        return tree == null ? getMaxRequestDepth() : tree.getDepth();
    }

    long getTreeNodeCount() {
        var tree = this.tree;
        if (tree != null) {
            return tree.getNodeCount();
        }
        var graph = this.graph;
        return graph == null ? 0 : graph.getNodeCount();
    }

    long getPatternNodeCount() {
        var tree = this.tree;
        if (tree != null) {
            return tree.getPatternNodeCount();
        }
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
        return this.memoReplayEnabled ? (MemoResult) this.memoCache.getIfPresent(key) : null;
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

    private record RecursiveSeed(AEKey what, long amount) {
    }

    private static final class RecursiveNetKey {
        private AEKey what;
        private int requestIndex;
        private ObjectArrayList<CraftingTreeProcess> liveProcesses;
        private CraftingTreeProcess[] frozenProcesses;
        private int processOffset;
        private int processCount;
        private int hashCode;

        private RecursiveNetKey() {
        }

        private static RecursiveNetKey mutableProbe() {
            return new RecursiveNetKey();
        }

        private static int getProcessIdentityHash(CraftingTreeProcess[] processes) {
            int result = 0;
            for (CraftingTreeProcess process : processes) {
                result = 31 * result + System.identityHashCode(process);
            }
            return result;
        }

        private static int computeHashCode(AEKey what, int requestIndex, int processCount, int processHash) {
            int result = what.hashCode();
            result = 31 * result + requestIndex;
            result = 31 * result + processCount;
            return 31 * result + processHash;
        }

        private void reset(AEKey what, int requestIndex, ObjectArrayList<CraftingTreeProcess> processes,
                           int processOffset, int processCount, int processHash) {
            this.what = what;
            this.requestIndex = requestIndex;
            this.liveProcesses = processes;
            this.processOffset = processOffset;
            this.processCount = processCount;
            this.hashCode = computeHashCode(what, requestIndex, processCount, processHash);
        }

        private RecursiveNetKey freeze(ObjectPool<RecursiveNetKey> pool) {
            var processes = new CraftingTreeProcess[this.processCount];
            for (int i = 0; i < this.processCount; i++) {
                processes[i] = processAt(i);
            }
            var key = pool.acquire();
            key.what = this.what;
            key.requestIndex = this.requestIndex;
            key.frozenProcesses = processes;
            key.liveProcesses = null;
            key.processOffset = 0;
            key.processCount = processes.length;
            key.hashCode = computeHashCode(this.what, this.requestIndex, this.processCount,
                getProcessIdentityHash(processes));
            return key;
        }

        private AEKey what() {
            return this.what;
        }

        private int requestIndex() {
            return this.requestIndex;
        }

        private int processCount() {
            return this.processCount;
        }

        private CraftingTreeProcess processAt(int index) {
            if (this.frozenProcesses != null) {
                return this.frozenProcesses[index];
            }
            return this.liveProcesses.get(this.processOffset + index);
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof RecursiveNetKey other)
                || this.hashCode != other.hashCode
                || this.requestIndex != other.requestIndex
                || this.processCount != other.processCount
                || !this.what.equals(other.what)) {
                return false;
            }
            for (int i = 0; i < this.processCount; i++) {
                if (this.processAt(i) != other.processAt(i)) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public int hashCode() {
            return this.hashCode;
        }
    }

    private record RecursiveNet(int requestIndex, KeyCounter netByKey, Collection<AEKey> inputKeys,
                                boolean canResolve) {
    }

    private record RecursiveResolution(RecursiveSeed seed, boolean missingSeeds, RecursiveSeed missingSeed) {
    }

    public record CalculationMarker(KeyCounter missingItems,
                                    KeyCounter recursiveMissingSeeds,
                                    Set<AEKey> realSeededRecursiveRequests,
                                    Set<AEKey> realRecursiveSeeds,
                                    Set<AEKey> realSeededRecursiveKeys,
                                    Set<AEKey> recursiveFinalOutputInputs,
                                    KeyCounter recursiveReserveCandidates,
                                    Reference2LongMap<CraftingTreeNode> recursiveDisplayRequests,
                                    long intermediateFinalOutputAmount,
                                    @Nullable KeyCounter reserveProtectedMissingSeeds,
                                    int missingSuppression,
                                    int recursiveMissingSeedSuppression,
                                    boolean applyingRecursiveIngredientReserve,
                                    boolean recursiveReserveBlockedByMissingSeed) {
    }

    public record CalculationDelta(KeyCounter missingItems,
                                   KeyCounter recursiveMissingSeeds,
                                   Set<AEKey> realSeededRecursiveRequests,
                                   Set<AEKey> realRecursiveSeeds,
                                   Set<AEKey> realSeededRecursiveKeys,
                                   Set<AEKey> recursiveFinalOutputInputs,
                                   KeyCounter recursiveReserveCandidates,
                                   Reference2LongMap<CraftingTreeNode> recursiveDisplayRequests,
                                   long intermediateFinalOutputAmount) {
    }

    private record RecursiveReserveBranchMarker(CalculationMarker calculationMarker) {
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

    public static final class LocalUnitContext implements AutoCloseable {
        private final CraftingCalculation calculation;
        private final CalculationMarker marker;
        private final boolean memoReplayEnabled;
        private boolean closed;

        private LocalUnitContext(CraftingCalculation calculation, CalculationMarker marker,
                                 boolean memoReplayEnabled) {
            this.calculation = calculation;
            this.marker = marker;
            this.memoReplayEnabled = memoReplayEnabled;
        }

        public KeyCounter finish() {
            if (this.closed) {
                throw new IllegalStateException("Local crafting unit is already closed");
            }
            this.closed = true;
            var demands = this.calculation.exitLocalUnit();
            this.calculation.restoreLocalUnitDefaults(this.memoReplayEnabled);
            return demands;
        }

        public KeyCounter boundaryDemands() {
            if (this.closed || this.calculation.localBoundaryDemands == null) {
                throw new IllegalStateException("Local crafting unit is already closed");
            }
            var result = KeyCounter.checked();
            result.addAll(this.calculation.localBoundaryDemands);
            return result;
        }

        public KeyCounter missingDelta() {
            if (this.closed) throw new IllegalStateException("Local crafting unit is already closed");
            var result = KeyCounter.checked();
            this.calculation.missing.forEach((entryKey, entryAmount) -> {
                long delta = entryAmount - this.marker.missingItems().get(entryKey);
                if (delta > 0) result.add(entryKey, delta);
            });
            return result;
        }

        public CalculationDelta calculationDelta() {
            if (this.closed) throw new IllegalStateException("Local crafting unit is already closed");
            return this.calculation.createCalculationDelta(this.marker);
        }

        public void rollback() {
            if (this.closed) {
                throw new IllegalStateException("Local crafting unit is already closed");
            }
            this.closed = true;
            this.calculation.exitLocalUnit();
            this.calculation.restoreCalculationMarker(this.marker);
            this.calculation.restoreLocalUnitDefaults(this.memoReplayEnabled);
        }

        @Override
        public void close() {
            if (!this.closed) {
                rollback();
            }
        }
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

    private static final class ObjectPool<T> {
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
