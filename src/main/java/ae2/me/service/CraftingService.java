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

package ae2.me.service;

import ae2.crafting.planning.PlanningSlice;
import ae2.api.networking.crafting.PlanningPolicy;
import ae2.api.crafting.CraftingTaskPatterns;
import ae2.api.config.Actionable;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.GridHelper;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.networking.IGridServiceProvider;
import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.networking.crafting.CraftingJobOptions;
import ae2.api.networking.crafting.ICraftingCPU;
import ae2.api.networking.crafting.ICraftingCpuProvider;
import ae2.api.networking.crafting.ICraftingLink;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.networking.crafting.ICraftingRequester;
import ae2.api.networking.crafting.ICraftingService;
import ae2.api.networking.crafting.ICraftingSimulationRequester;
import ae2.api.networking.crafting.ICraftingSubmitResult;
import ae2.api.networking.crafting.ICraftingWatcherNode;
import ae2.api.networking.crafting.UnsuitableCpus;
import ae2.api.networking.energy.IEnergyService;
import ae2.api.networking.events.GridCraftingCpuChange;
import ae2.api.networking.security.IActionSource;
import ae2.api.networking.storage.IStorageService;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.storage.AEKeyFilter;
import ae2.core.AELog;
import ae2.crafting.CraftingRequests;
import ae2.crafting.provider.TemporaryPseudoCraftingProvider;
import ae2.crafting.link.CraftingLink;
import ae2.crafting.link.CraftingLinkNexus;
import ae2.crafting.execution.CraftingSubmitResult;
import ae2.crafting.graph.CraftingGraph;
import ae2.crafting.graph.MaterialClosure;
import ae2.hooks.ticking.TickHandler;
import ae2.me.cluster.implementations.CraftingCPUCluster;
import ae2.me.helpers.InterestManager;
import ae2.me.helpers.StackWatcher;
import ae2.me.service.helpers.CraftingServiceStorage;
import ae2.me.service.helpers.NetworkCraftingProviders;
import ae2.tile.crafting.ICraftingCPUTileEntity;
import com.google.common.collect.HashMultimap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Multimap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;
import net.minecraftforge.common.util.Constants;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.function.Supplier;

public class CraftingService implements ICraftingService, IGridServiceProvider {
    private static final String TAG_RECURSIVE_INGREDIENT_RESERVE_AMOUNT = "recursiveIngredientReserveAmount";
    private static final long DEFAULT_RECURSIVE_INGREDIENT_RESERVE_AMOUNT = 1;

    private static final Comparator<CraftingCPUCluster> FAST_FIRST_COMPARATOR = Comparator
        .comparingInt(CraftingCPUCluster::getCoProcessors)
        .reversed()
        .thenComparingLong(CraftingCPUCluster::getAvailableStorage);

    private static final Comparator<CraftingCPUCluster> FAST_LAST_COMPARATOR = Comparator
        .comparingInt(CraftingCPUCluster::getCoProcessors)
        .thenComparingLong(CraftingCPUCluster::getAvailableStorage);

    private static final ExecutorService CRAFTING_POOL;

    static {
        final ThreadFactory factory = runnable -> {
            final Thread crafting = new Thread(runnable, "AE Crafting Calculator");
            crafting.setDaemon(true);
            return crafting;
        };

        CRAFTING_POOL = Executors.newFixedThreadPool(Math.max(1, Runtime.getRuntime().availableProcessors() / 2), factory);

        GridHelper.addGridServiceEventHandler(GridCraftingCpuChange.class, ICraftingService.class,
            (service, ignoredEvent) -> ((CraftingService) service).updateList = true);
    }

    private final ReferenceOpenHashSet<CraftingCPUCluster> craftingCPUClusters = new ReferenceOpenHashSet<>();
    private final ReferenceOpenHashSet<IGridNode> craftingCpuNodes = new ReferenceOpenHashSet<>();
    private final ObjectArrayList<CraftingCPUCluster> executionOrder = new ObjectArrayList<>();
    private final Reference2ObjectMap<IGridNode, StackWatcher<ICraftingWatcherNode>> craftingWatchers =
        new Reference2ObjectOpenHashMap<>();
    private final IGrid grid;
    private final NetworkCraftingProviders craftingProviders;
    private final Object2ObjectMap<UUID, CraftingLinkNexus> craftingLinks = new Object2ObjectOpenHashMap<>();
    private final Multimap<AEKey, StackWatcher<ICraftingWatcherNode>> interests = HashMultimap.create();
    private final InterestManager<StackWatcher<ICraftingWatcherNode>> interestManager = new InterestManager<>(
        this.interests);
    private final IEnergyService energyGrid;
    private final ObjectSet<AEKey> currentlyCrafting = new ObjectOpenHashSet<>();
    private final ObjectArrayList<StackWatcher<ICraftingWatcherNode>> watcherDispatch = new ObjectArrayList<>();
    private final ObjectOpenHashSet<AEKey> currentlyCraftable = new ObjectOpenHashSet<>();
    /**
     * Reusable graph structures keyed by output. A graph is taken (removed) for the duration of one calculation so
     * concurrent attempts never share the mutable structure; it is put back when the calculation finishes.
     */
    private final ConcurrentMap<AEKey, CraftingGraph> graphCache = new ConcurrentHashMap<>();
    /**
     * Material closures keyed by output, remembered when a calculation's graph is published. Callers answer
     * {@link ICraftingSimulationRequester#getSimulationSubset} from here instead of holding caches of their own; the
     * closure stays available even while a graph for the same output is taken by a running calculation.
     */
    private final ConcurrentMap<AEKey, CachedClosure> simulationClosures = new ConcurrentHashMap<>();
    private boolean currentlyCraftingDirty = true;
    private long lastProcessedCraftingLogicChangeTick;
    private long lastProcessedCraftablesVersion;
    private long recursiveIngredientReserveAmount = DEFAULT_RECURSIVE_INGREDIENT_RESERVE_AMOUNT;
    private boolean recursiveIngredientReserveAmountRestored;
    private boolean updateList = false;
    private volatile long graphCacheRevision;
    private volatile PlanningPolicy.Limits planningLimits = PlanningPolicy.Limits.DEFAULT;

    public PlanningPolicy.Limits planningLimits() {
        return planningLimits;
    }

    public void setPlanningLimits(PlanningPolicy.Limits limits) {
        planningLimits = java.util.Objects.requireNonNull(limits);
    }

    public CraftingService(IGrid grid, IStorageService storageGrid, IEnergyService energyGrid) {
        this.grid = grid;
        this.craftingProviders = new NetworkCraftingProviders(grid);
        this.energyGrid = energyGrid;
        this.lastProcessedCraftingLogicChangeTick = TickHandler.instance().getCurrentTick();
        this.lastProcessedCraftablesVersion = this.craftingProviders.getCraftablesRevision();

        storageGrid.addGlobalStorageProvider(new CraftingServiceStorage(this));
    }

    private static <T> void addSetDifference(Set<T> output, Set<T> left, Set<T> right) {
        for (var element : left) {
            if (!right.contains(element)) {
                output.add(element);
            }
        }
    }

    private static <T> Set<T> copySet(Set<T> source) {
        return source.isEmpty() ? Set.of() : new ObjectOpenHashSet<>(source);
    }

    private static int compareCandidateCpu(CraftingCPUCluster first, CraftingCPUCluster second, boolean prioritizePower,
                                           IActionSource src) {
        var firstPreferred = first.isPreferredFor(src);
        var secondPreferred = second.isPreferredFor(src);
        if (firstPreferred != secondPreferred) {
            return Boolean.compare(secondPreferred, firstPreferred);
        }

        return prioritizePower
            ? FAST_FIRST_COMPARATOR.compare(first, second)
            : FAST_LAST_COMPARATOR.compare(first, second);
    }

    private static int compareExecutionOrder(CraftingCPUCluster first, CraftingCPUCluster second) {
        int result = Integer.compare(second.craftingLogic.getJobPriority(), first.craftingLogic.getJobPriority());
        if (result != 0) {
            return result;
        }

        var firstLevel = first.getLevel();
        var secondLevel = second.getLevel();
        result = Integer.compare(firstLevel != null ? firstLevel.provider.getDimension() : Integer.MIN_VALUE,
            secondLevel != null ? secondLevel.provider.getDimension() : Integer.MIN_VALUE);
        if (result != 0) {
            return result;
        }

        var firstCore = first.getCorePos();
        var secondCore = second.getCorePos();
        result = Integer.compare(firstCore != null ? firstCore.getX() : Integer.MIN_VALUE,
            secondCore != null ? secondCore.getX() : Integer.MIN_VALUE);
        if (result != 0) {
            return result;
        }
        result = Integer.compare(firstCore != null ? firstCore.getY() : Integer.MIN_VALUE,
            secondCore != null ? secondCore.getY() : Integer.MIN_VALUE);
        if (result != 0) {
            return result;
        }
        return Integer.compare(firstCore != null ? firstCore.getZ() : Integer.MIN_VALUE,
            secondCore != null ? secondCore.getZ() : Integer.MIN_VALUE);
    }

    /**
     * @return true if the node's owner contributes crafting CPUs, either as a single CPU multi-block or through
     * {@link ICraftingCpuProvider}.
     */
    private static boolean ownsCraftingCpus(IGridNode gridNode) {
        var owner = gridNode.getOwner();
        return owner instanceof ICraftingCPUTileEntity || owner instanceof ICraftingCpuProvider;
    }

    public static boolean deferPatternRebuild(@Nullable IGrid grid, Object owner, Runnable rebuild) {
        return grid != null && grid.getCraftingService() instanceof CraftingService service
            && service.craftingProviders.deferPatternRebuild(owner, rebuild);
    }

    @Override
    public void removeNode(IGridNode gridNode) {
        var craftingWatcher = this.craftingWatchers.remove(gridNode);
        if (craftingWatcher != null) {
            craftingWatcher.destroy();
        }

        var requester = gridNode.getService(ICraftingRequester.class);
        if (requester != null) {
            for (var requested : requester.getRequestedJobs()) {
                var nexus = this.craftingLinks.get(requested.getCraftingID());
                if (nexus != null && nexus.isRequester(requester)) {
                    nexus.removeNode();
                }
            }
        }

        this.craftingProviders.removeProvider(gridNode);

        if (ownsCraftingCpus(gridNode)) {
            this.craftingCpuNodes.remove(gridNode);
            this.updateList = true;
        }
    }

    @Override
    public void addNode(IGridNode gridNode, @Nullable NBTTagCompound savedData) {
        if (savedData != null) {
            this.restoreRecursiveIngredientReserveAmount(savedData);
        }

        this.craftingProviders.removeProvider(gridNode);
        this.craftingProviders.addProvider(gridNode);

        var watchingNode = gridNode.getService(ICraftingWatcherNode.class);
        if (watchingNode != null) {
            var watcher = new StackWatcher<>(this.interestManager, watchingNode);
            this.craftingWatchers.put(gridNode, watcher);
            watchingNode.updateWatcher(watcher);
        }

        var craftingRequester = gridNode.getService(ICraftingRequester.class);
        if (craftingRequester != null) {
            for (ICraftingLink link : craftingRequester.getRequestedJobs()) {
                if (link instanceof CraftingLink craftingLink) {
                    this.addLink(craftingLink);
                }
            }
        }

        if (ownsCraftingCpus(gridNode)) {
            this.craftingCpuNodes.add(gridNode);
            this.updateList = true;
        }
    }

    @Override
    public void saveNodeData(IGridNode gridNode, NBTTagCompound savedData) {
        savedData.setLong(TAG_RECURSIVE_INGREDIENT_RESERVE_AMOUNT, this.recursiveIngredientReserveAmount);
    }

    @Override
    public Set<AEKey> getCraftables(AEKeyFilter filter) {
        return this.craftingProviders.getCraftables(filter);
    }

    @Override
    public long getCraftablesVersion() {
        this.craftingProviders.ensureInitialized();
        return this.craftingProviders.getCraftablesRevision();
    }

    public <T> T batchPatternChanges(Supplier<T> changes) {
        return craftingProviders.batchPatternChanges(changes);
    }

    public @Nullable IPatternDetails findPatternDefinition(AEItemKey definition) {
        return craftingProviders.findPatternDefinition(definition);
    }

    public @Nullable Set<AEKey> takeStarmapChanges() {
        return craftingProviders.takeStarmapChanges();
    }

    private void updateCPUClusters() {
        this.craftingCPUClusters.clear();
        this.executionOrder.clear();

        for (var node : this.craftingCpuNodes) {
            var owner = node.getOwner();
            if (owner instanceof ICraftingCPUTileEntity tile) {
                this.registerCpuCluster(tile.getCluster());
            } else if (owner instanceof ICraftingCpuProvider provider) {
                for (var cluster : provider.getProvidedCraftingCpus()) {
                    this.registerCpuCluster(cluster);
                }
            }
        }
    }

    /**
     * Adds a CPU to the active set and execution order, ignoring destroyed CPUs and CPUs that were already added.
     * De-duplication by identity is what allows every node of a multi-block to report the same CPUs.
     */
    private void registerCpuCluster(@Nullable CraftingCPUCluster cluster) {
        if (cluster == null || cluster.isDestroyed() || !this.craftingCPUClusters.add(cluster)) {
            return;
        }

        this.executionOrder.add(cluster);

        ICraftingLink maybeLink = cluster.craftingLogic.getLastLink();
        if (maybeLink instanceof CraftingLink craftingLink) {
            this.addLink(craftingLink);
        }
    }

    public void addLink(CraftingLink link) {
        if (link.isStandalone()) {
            return;
        }

        CraftingLinkNexus nexus = this.craftingLinks.computeIfAbsent(link.getCraftingID(), CraftingLinkNexus::new);

        link.setNexus(nexus);
    }

    public long insertIntoCpus(AEKey what, long amount, Actionable type) {
        long inserted = 0;
        for (var cpu : this.craftingCPUClusters) {
            if (inserted >= amount) {
                break;
            }
            inserted += cpu.craftingLogic.insert(what, amount - inserted, type);
        }

        return inserted;
    }

    @Override
    public Collection<IPatternDetails> getCraftingFor(AEKey whatToCraft) {
        return this.craftingProviders.getCraftingFor(whatToCraft);
    }

    @Override
    public boolean isKnownPattern(AEItemKey patternDefinition) {
        return this.craftingProviders.isKnownPattern(patternDefinition);
    }

    @Override
    public void refreshNodeCraftingProvider(IGridNode node) {
        this.craftingProviders.refreshProvider(node);
    }

    @Override
    public void addGlobalCraftingProvider(ICraftingProvider provider) {
        this.craftingProviders.addProvider(provider);
    }

    @Override
    public void removeGlobalCraftingProvider(ICraftingProvider provider) {
        this.craftingProviders.removeProvider(provider);
    }

    @Override
    public void refreshGlobalCraftingProvider(ICraftingProvider provider) {
        this.craftingProviders.refreshProvider(provider);
    }

    @Nullable
    @Override
    public AEKey getFuzzyCraftable(AEKey whatToCraft, AEKeyFilter filter) {
        return this.craftingProviders.getFuzzyCraftable(whatToCraft, filter);
    }

    @Override
    public Future<ICraftingPlan> beginCraftingCalculation(World world, ICraftingSimulationRequester simRequester,
                                                          AEKey what, long amount, CalculationStrategy strategy) {
        if (world == null || simRequester == null) {
            throw new IllegalArgumentException("Invalid Crafting Job Request");
        }

        return requests.begin(world, grid, simRequester, List.of(new GenericStack(what, amount)), strategy,
            null, craftingProviders.getRevision());
    }

    private final CraftingRequests requests = new CraftingRequests(CRAFTING_POOL);

    public Future<ICraftingPlan> beginBatch(World world, ICraftingSimulationRequester requester,
                                           List<GenericStack> targets, TemporaryPseudoCraftingProvider provider) {
        return requests.begin(world, grid, requester, targets, CalculationStrategy.REPORT_MISSING_ITEMS,
            provider, craftingProviders.getRevision());
    }

    /**
     * Takes the cached graph for an output, removing it so the calling calculation owns the mutable structure until it
     * is returned via {@link #putCachedGraph(AEKey, CraftingGraph)}.
     */
    @Nullable
    public CraftingGraph takeCachedGraph(AEKey output) {
        CraftingGraph graph = this.graphCache.remove(output);
        if (graph != null) {
            graph.setCacheRevision(this.graphCacheRevision);
        }
        return graph;
    }

    /**
     * Read-only peek of the cached graph structure for an output, used by the main thread before a calculation starts.
     * The graph is only present when no calculation is currently running for that output; the returned structure is
     * never mutated while cached.
     */
    @Nullable
    public CraftingGraph peekCachedGraph(AEKey output) {
        return this.graphCache.get(output);
    }

    /**
     * Returns the material closure remembered for the given output, or null when none is remembered or the pattern
     * revision has changed since it was derived.
     */
    @Nullable
    public MaterialClosure peekSimulationClosure(AEKey output) {
        var entry = this.simulationClosures.get(output);
        return entry != null && entry.revision() == this.craftingProviders.getCraftablesRevision()
            ? entry.closure()
            : null;
    }

    public boolean prepareCandidates(AEKey key, NetworkCraftingProviders.Candidates result) {
        return craftingProviders.prepareCandidates(key, result);
    }

    public NetworkCraftingProviders.Publication publication(AEKey root) {
        return craftingProviders.publication(root);
    }

    public void prepareStableIndex(long deadline) {
        craftingProviders.prepareStable(deadline, Math.min(planningLimits.sliceOperations(),
            PlanningPolicy.DEFAULT.sliceOperations()));
    }

    public NetworkCraftingProviders.IndexCost initialIndexCost() {
        return craftingProviders.initialIndexCost();
    }

    public boolean preparePlanningIndex(PlanningSlice slice) {
        if (!craftingProviders.advanceInitialization(slice)) return false;
        refreshPlanningRevision();
        return true;
    }

    public NetworkCraftingProviders.Publication publishCompleted(java.util.concurrent.CompletableFuture<Void> writes, AEKey root) {
        var published = craftingProviders.publishCompleted(writes, root);
        if (published != null) refreshPlanningRevision();
        return published;
    }

    private synchronized void refreshPlanningRevision() {
        long revision = craftingProviders.getRevision();
        if (graphCacheRevision != revision) {
            graphCache.clear();
            simulationClosures.clear();
            graphCacheRevision = revision;
        }
    }

    public long planningRevision() { return craftingProviders.getRevision(); }

    public long getGraphCacheRevision() {
        return this.graphCacheRevision;
    }

    /**
     * Returns a graph structure for reuse. The graph is discarded if the pattern revision changed while the calculation
     * was running, if any pattern it was built from is not registered in the network, otherwise the next calculation
     * for the same output reuses it.
     * <p>
     * Patterns that a calculation injected itself, such as the pseudo pattern of a single HEI transfer, are not part
     * of the registry and must never be reused: a later calculation for the same output would otherwise be planned
     * against a structure whose inputs the network cannot supply, leaving the missing material unaccounted for.
     */
    public void putCachedGraph(AEKey output, CraftingGraph graph) {
        long currentRevision = this.craftingProviders.getRevision();
        if (graph.cacheRevision() != Long.MIN_VALUE && graph.cacheRevision() != this.graphCacheRevision) {
            return;
        }
        if (this.graphCacheRevision != currentRevision) {
            return;
        }
        if (!graph.hasVerifiedPatternDefinitions(this, currentRevision)) {
            for (var definition : graph.getPatternDefinitions()) {
                if (!this.craftingProviders.isKnownPattern(definition)) return;
            }
            // Providers may have changed while their definitions were being checked.
            if (this.craftingProviders.getRevision() != currentRevision || this.graphCacheRevision != currentRevision)
                return;
            graph.recordVerifiedPatternDefinitions(this, currentRevision);
        }
        graph.setCacheRevision(currentRevision);
        this.graphCache.put(output, graph);
        this.simulationClosures.put(output, new CachedClosure(currentRevision, MaterialClosure.of(output, graph)));
    }

    @Override
    public ICraftingSubmitResult submitJob(ICraftingPlan job, @Nullable ICraftingRequester requestingMachine,
                                           @Nullable ICraftingCPU target, boolean prioritizePower, IActionSource src) {
        return submitJob(job, requestingMachine, target, prioritizePower, src, false);
    }

    @Override
    public ICraftingSubmitResult submitJob(ICraftingPlan job, @Nullable ICraftingRequester requestingMachine,
                                           @Nullable ICraftingCPU target, boolean prioritizePower, IActionSource src,
                                           boolean forceStart) {
        return submitJob(job, requestingMachine, target, prioritizePower, src, forceStart, false);
    }

    @Override
    public ICraftingSubmitResult submitJob(ICraftingPlan job, @Nullable ICraftingRequester requestingMachine,
                                           @Nullable ICraftingCPU target, boolean prioritizePower, IActionSource src,
                                           boolean forceStart, boolean skipMerge) {
        return submitJob(job, requestingMachine, target, prioritizePower, src, forceStart, skipMerge,
            CraftingJobOptions.DEFAULT);
    }

    @Override
    public ICraftingSubmitResult submitJob(ICraftingPlan job, @Nullable ICraftingRequester requestingMachine,
                                           @Nullable ICraftingCPU target, boolean prioritizePower, IActionSource src,
                                           boolean forceStart, boolean skipMerge, CraftingJobOptions options) {
        return requests.submit(job, this, craftingProviders.getRevision(),
            () -> acquire(job, requestingMachine, target, prioritizePower, src, forceStart, skipMerge, options));
    }

    private ICraftingSubmitResult acquire(ICraftingPlan job, @Nullable ICraftingRequester requestingMachine,
                                          @Nullable ICraftingCPU target, boolean prioritizePower, IActionSource src,
                                          boolean forceStart, boolean skipMerge, CraftingJobOptions options) {
        if (job.simulation() && (!forceStart || job.missingItems().isEmpty())) {
            return CraftingSubmitResult.INCOMPLETE_PLAN;
        }
        if (!forceStart && !job.missingItems().isEmpty()) {
            return CraftingSubmitResult.INCOMPLETE_PLAN;
        }
        if (!job.missingItems().isEmpty() && job.patternTimes().isEmpty() && job.emittedItems().isEmpty()) {
            return CraftingSubmitResult.NO_CRAFTING_PATTERN;
        }

        CraftingCPUCluster cpuCluster;

        if (target instanceof CraftingCPUCluster craftingCPUCluster) {
            if (requestingMachine == null && !skipMerge && craftingCPUCluster.canMergeJob(job)) {
                return craftingCPUCluster.mergeJob(this.grid, job, src, options.priority());
            }
            cpuCluster = craftingCPUCluster;
        } else {
            var selection = this.findCraftingCPU(job, prioritizePower, src, requestingMachine == null && !skipMerge);
            if (selection.mergeCpu() != null) {
                return selection.mergeCpu().mergeJob(this.grid, job, src, options.priority());
            }
            cpuCluster = selection.suitableCpu();
            if (cpuCluster == null) {
                if (selection.unsuitableCpus() == null) {
                    return CraftingSubmitResult.NO_CPU_FOUND;
                }
                return CraftingSubmitResult.noSuitableCpu(selection.unsuitableCpus());
            }
        }

        return cpuCluster.submitJob(this.grid, job, src, requestingMachine, options);
    }

    @Override
    public boolean canMergeJob(ICraftingPlan job, IActionSource src) {
        return findMergeableCraftingCPU(job, src) != null;
    }

    @Override
    public long getCraftingCpuStateChangeTick() {
        return this.lastProcessedCraftingLogicChangeTick;
    }

    @Override
    public void onServerEndTick() {
        boolean published = this.interestManager.isEmpty() || craftingProviders.advanceInitialization(new PlanningSlice(
            Math.min(planningLimits.sliceOperations(), PlanningPolicy.DEFAULT.sliceOperations()),
            System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                ae2.core.AEConfig.instance().getCraftingCalculationTimePerTick()), () -> false));
        if (this.interestManager.isEmpty()) {
            this.currentlyCraftable.clear();
            this.lastProcessedCraftablesVersion = -1;
        }
        if (this.updateList) {
            this.updateList = false;
            this.updateCPUClusters();
            this.lastProcessedCraftingLogicChangeTick = -1;
        }

        this.craftingLinks.values().removeIf(nexus -> nexus.isDead(this.grid, this));

        var sortedCpus = this.executionOrder;
        // Priority changes (including job completion) do not require another CPU discovery or list allocation.
        for (int i = 1; i < sortedCpus.size(); i++) {
            if (compareExecutionOrder(sortedCpus.get(i - 1), sortedCpus.get(i)) > 0) {
                sortedCpus.sort(CraftingService::compareExecutionOrder);
                break;
            }
        }

        long latestChange = 0;
        for (int i = 0; i < sortedCpus.size(); i++) {
            var cpu = sortedCpus.get(i);
            cpu.craftingLogic.tickCraftingLogic(this.energyGrid, this);
            latestChange = Math.max(latestChange, cpu.craftingLogic.getLastModifiedOnTick());
        }

        if (latestChange != this.lastProcessedCraftingLogicChangeTick) {
            this.lastProcessedCraftingLogicChangeTick = latestChange;
            this.currentlyCraftingDirty = true;
            if (this.interestManager.isEmpty()) {
                this.currentlyCrafting.clear();
            }
        }

        if (!this.interestManager.isEmpty()) {
            refreshCurrentlyCrafting();
        }

        if (published && !this.interestManager.isEmpty()
            && this.lastProcessedCraftablesVersion != this.craftingProviders.getCraftablesRevision()) {
            this.lastProcessedCraftablesVersion = this.craftingProviders.getCraftablesRevision();

            var craftableKeys = this.craftingProviders.getCraftableKeys();
            var emittableKeys = this.craftingProviders.getEmittableKeys();

            if (!this.currentlyCraftable.isEmpty() || !craftableKeys.isEmpty()
                || !emittableKeys.isEmpty()) {
                boolean hasInterests = !this.interestManager.isEmpty();
                Set<AEKey> previouslyCraftable = hasInterests
                    ? copySet(this.currentlyCraftable)
                    : Set.of();
                this.currentlyCraftable.clear();
                this.currentlyCraftable.ensureCapacity(craftableKeys.size() + emittableKeys.size());
                this.currentlyCraftable.addAll(craftableKeys);
                this.currentlyCraftable.addAll(emittableKeys);

                if (hasInterests) {
                    var changedCraftable = new ObjectOpenHashSet<AEKey>();
                    addSetDifference(changedCraftable, previouslyCraftable, this.currentlyCraftable);
                    addSetDifference(changedCraftable, this.currentlyCraftable, previouslyCraftable);
                    for (var what : changedCraftable) {
                        notifyCraftingWatchers(what, true);
                    }
                }
            }
        }
    }

    private void restoreRecursiveIngredientReserveAmount(NBTTagCompound savedData) {
        if (this.recursiveIngredientReserveAmountRestored
            || !savedData.hasKey(TAG_RECURSIVE_INGREDIENT_RESERVE_AMOUNT, Constants.NBT.TAG_LONG)) {
            return;
        }

        this.recursiveIngredientReserveAmount = Math.max(
            savedData.getLong(TAG_RECURSIVE_INGREDIENT_RESERVE_AMOUNT), 0);
        this.recursiveIngredientReserveAmountRestored = true;
    }

    @Override
    public ImmutableSet<ICraftingCPU> getCpus() {
        var cpus = ImmutableSet.<ICraftingCPU>builder();
        for (var cpu : this.craftingCPUClusters) {
            if (cpu.isActive() && !cpu.isDestroyed()) {
                cpus.add(cpu);
            }
        }
        return cpus.build();
    }

    @Override
    public boolean canEmitFor(AEKey what) {
        return this.craftingProviders.canEmitFor(what);
    }

    @Override
    public boolean isRequesting(AEKey what) {
        refreshCurrentlyCrafting();
        return this.currentlyCrafting.contains(what);
    }

    private void refreshCurrentlyCrafting() {
        if (!this.currentlyCraftingDirty) {
            return;
        }
        boolean hasInterests = !this.interestManager.isEmpty();
        Set<AEKey> previous = hasInterests ? copySet(this.currentlyCrafting) : Set.of();
        this.currentlyCrafting.clear();
        for (int i = 0; i < this.executionOrder.size(); i++) {
            this.executionOrder.get(i).craftingLogic.getAllWaitingFor(this.currentlyCrafting);
        }
        this.currentlyCraftingDirty = false;
        if (hasInterests) {
            var changed = new ObjectOpenHashSet<AEKey>();
            addSetDifference(changed, previous, this.currentlyCrafting);
            addSetDifference(changed, this.currentlyCrafting, previous);
            for (var what : changed) {
                notifyCraftingWatchers(what, false);
            }
        }
    }

    void notifyCraftingWatchers(AEKey what, boolean craftable) {
        int start = this.watcherDispatch.size();
        this.watcherDispatch.addAll(this.interestManager.get(what));
        for (var watcher : this.interestManager.getAllStacksWatchers()) {
            if (!this.interestManager.get(what).contains(watcher)) {
                this.watcherDispatch.add(watcher);
            }
        }
        int end = this.watcherDispatch.size();
        try {
            for (int i = start; i < end; i++) {
                var watcher = this.watcherDispatch.get(i);
                if (watcher.isWatching(what)) {
                    try {
                        if (craftable) {
                            watcher.getHost().onCraftableChange(what);
                        } else {
                            watcher.getHost().onRequestChange(what);
                        }
                    } catch (RuntimeException exception) {
                        AELog.error(exception, "Crafting watcher failed for " + this.grid);
                    }
                }
            }
        } finally {
            this.watcherDispatch.size(start);
        }
    }

    @Override
    public long getRequestedAmount(AEKey what) {
        long requested = 0;

        for (var cluster : this.craftingCPUClusters) {
            requested += cluster.craftingLogic.getWaitingFor(what);
        }

        return requested;
    }

    @Override
    public boolean isRequestingAny() {
        refreshCurrentlyCrafting();
        return !this.currentlyCrafting.isEmpty();
    }

    @Override
    public long getRecursiveIngredientReserveAmount() {
        return this.recursiveIngredientReserveAmount;
    }

    @Override
    public void setRecursiveIngredientReserveAmount(long amount) {
        this.recursiveIngredientReserveAmount = Math.max(amount, 0);
    }

    private CpuSelection findCraftingCPU(ICraftingPlan job, boolean prioritizePower, IActionSource src,
                                         boolean includeMergeCpu) {
        CraftingCPUCluster bestSuitableCpu = null;
        CraftingCPUCluster bestMergeCpu = null;
        int offline = 0;
        int busy = 0;
        int tooSmall = 0;
        int excluded = 0;
        long jobBytes = job.bytes();

        for (var cpu : this.craftingCPUClusters) {
            if (!cpu.isActive()) {
                offline++;
                continue;
            }
            var canBeAutoSelected = cpu.canBeAutoSelectedFor(src);
            if (includeMergeCpu
                && !cpu.isDestroyed()
                && canBeAutoSelected
                && cpu.canMergeJob(job)
                && (bestMergeCpu == null || compareCandidateCpu(cpu, bestMergeCpu, true, src) < 0)) {
                bestMergeCpu = cpu;
            }
            if (cpu.isBusy()) {
                busy++;
                continue;
            }
            if (cpu.getAvailableStorage() < jobBytes) {
                tooSmall++;
                continue;
            }
            if (!canBeAutoSelected) {
                excluded++;
                continue;
            }
            if (bestSuitableCpu == null || compareCandidateCpu(cpu, bestSuitableCpu, prioritizePower, src) < 0) {
                bestSuitableCpu = cpu;
            }
        }

        UnsuitableCpus unsuitableCpus = null;
        if (bestSuitableCpu == null && (offline > 0 || busy > 0 || tooSmall > 0 || excluded > 0)) {
            unsuitableCpus = new UnsuitableCpus(offline, busy, tooSmall, excluded);
        }
        return new CpuSelection(bestSuitableCpu, bestMergeCpu, unsuitableCpus);
    }

    @Nullable
    private CraftingCPUCluster findMergeableCraftingCPU(ICraftingPlan job, IActionSource src) {
        if (job.simulation() && job.missingItems().isEmpty()) {
            return null;
        }

        CraftingCPUCluster bestCpu = null;
        for (var cpu : this.craftingCPUClusters) {
            if (!cpu.isActive() || cpu.isDestroyed() || !cpu.canBeAutoSelectedFor(src)) {
                continue;
            }
            if (!cpu.canMergeJob(job)) {
                continue;
            }
            if (bestCpu == null || compareCandidateCpu(cpu, bestCpu, true, src) < 0) {
                bestCpu = cpu;
            }
        }
        return bestCpu;
    }

    private IPatternDetails resolveSource(IPatternDetails key) {
        var source = IPatternDetails.sourceOf(key);
        if (key instanceof CraftingTaskPatterns.Persistent saved) {
            var candidates = getCraftingFor(source.getPrimaryOutput().what());
            if (candidates.contains(source)) return source;
            for (var candidate : candidates) {
                if (saved.matchesSource(candidate)) return candidate;
            }
        }
        return source;
    }

    public Iterable<ICraftingProvider> getProviders(IPatternDetails key) {
        return this.craftingProviders.getMediums(resolveSource(key));
    }

    public Reference2IntMap<Object> getSourceCounts(IPatternDetails key) {
        return this.craftingProviders.getSourceCounts(resolveSource(key));
    }

    public List<ICraftingProvider> getProvidersSnapshot(IPatternDetails key) {
        return this.craftingProviders.getMediumsSnapshot(resolveSource(key));
    }

    public IGrid getGrid() {
        return this.grid;
    }

    public boolean hasCpu(ICraftingCPU cpu) {
        return cpu instanceof CraftingCPUCluster cluster && this.craftingCPUClusters.contains(cluster);
    }

    private record CachedClosure(long revision, MaterialClosure closure) {
    }

    private record CpuSelection(@Nullable CraftingCPUCluster suitableCpu,
                                @Nullable CraftingCPUCluster mergeCpu,
                                @Nullable UnsuitableCpus unsuitableCpus) {
    }
}
