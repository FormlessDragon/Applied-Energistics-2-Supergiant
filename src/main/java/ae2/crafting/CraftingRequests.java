package ae2.crafting;

import ae2.crafting.planning.SnapshotTrace.Preparation;

import ae2.crafting.planning.PlanningSlice;
import ae2.crafting.planning.RequestTrace;
import ae2.crafting.planning.WorkerTrace;
import ae2.crafting.matching.MatchingMetrics;
import ae2.crafting.provider.TemporaryPseudoCraftingProvider;
import ae2.crafting.provider.TemporaryProviderCarrier;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.IGrid;
import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.networking.crafting.ICraftingSimulationRequester;
import ae2.api.networking.crafting.ICraftingSubmitResult;
import ae2.api.networking.crafting.PlanningPolicy;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.execution.CraftingSubmitResult;
import ae2.crafting.planning.CraftingSnapshot;
import ae2.crafting.planning.RecipeDefinitions;
import ae2.crafting.planning.PlanningSession;
import ae2.me.service.CraftingService;
import ae2.crafting.planning.FrozenPatternCounts;
import net.minecraft.world.World;
import ae2.hooks.ticking.TickHandler;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.function.Supplier;

/** A network owns submission tickets. A ticket can only be redeemed by its original network. */
public final class CraftingRequests {
    private final UUID network = UUID.randomUUID();
    private final Executor executor;

    /** Each amount has its own rounding, withdrawals and sealed execution counts. */
    private record RequestKey(long epoch, long revision, Object inventory, GenericStack target,
                              CalculationStrategy strategy, PlanningPolicy.Limits limits, long reserve) {}
    private record Memo(java.lang.ref.WeakReference<World> world, RequestKey key, RecipeDefinitions index,
                        CraftingPlan plan) {}
    private final LinkedHashMap<RequestKey, Memo> plans = new LinkedHashMap<>(16, 0.75f, true);
    private int retained;

    private synchronized Memo lookup(World world, RequestKey key) {
        var memo = plans.get(key);
        return memo != null && memo.world.get() == world ? memo : null;
    }

    private synchronized void invalidate(RecipeDefinitions index) {
        if (!plans.isEmpty() && plans.firstEntry().getValue().index == index) {
            plans.clear();
            retained = 0;
        }
    }

    /** Retain one definition and inventory generation. Bound distinct quantities by their material footprint. */
    private synchronized void remember(Memo memo) {
        int capacity = CraftingCalculation.memoizationCacheSize();
        if (capacity <= 0) return;
        if (!plans.isEmpty()) {
            var previous = plans.firstEntry().getValue();
            if (previous.index != memo.index || previous.world.get() != memo.world.get()
                || !previous.key.inventory.equals(memo.key.inventory)
                || previous.key.epoch != memo.key.epoch || previous.key.revision != memo.key.revision) {
                invalidate(previous.index);
            }
        }
        if (plans.put(memo.key, memo) == null) retained += memo.index.size();
        while (plans.size() > 1 && retained > capacity) {
            retained -= plans.pollFirstEntry().getValue().index.size();
        }
    }

    /** Load planning entry points once per class loader, without creating a grid or a job. */
    public static void initializeRuntime() {
        RuntimeTypes.initialize();
    }

    private static final class RuntimeTypes {
        static void initialize() {}

        static {
            long start = System.nanoTime();
            ae2.me.service.helpers.NetworkCraftingProviders.initializeRuntime();
            var roots = List.of(CraftingRequests.class, Capture.class, Ticket.class, CraftingCalculation.class, CraftingPlan.class,
                CraftingPlanPruner.class, CraftingAmountOverflow.class,
                CraftingCalculationFailure.class, ae2.api.stacks.KeyAmounts.class, KeyCounter.class,
                ae2.api.networking.crafting.CraftingRoute.class, PlanningPolicy.class, IPatternDetails.class,
                ae2.crafting.graph.LocalBoundaryChanged.class,
                CraftingAttemptMetrics.class, CraftingPerformanceListener.class, GraphCraftingPlanner.class,
                LocalCraftingPlanner.class, MatchingMetrics.class, CraftingSnapshot.class, PlanningSession.class,
                PlanningSlice.class, PlanningSlice.Forecast.class, ae2.crafting.planning.FrozenPatternCounts.class,
                ae2.crafting.planning.RecipeDefinitions.class, ae2.crafting.planning.StaticRecipe.class,
                ae2.crafting.inv.ChildCraftingSimulationState.class, ae2.crafting.inv.NetworkCraftingSimulationState.class,
                ae2.crafting.graph.GraphBuilder.class, ae2.crafting.graph.CraftingGraphTopology.class,
                ae2.crafting.graph.CraftingGraph.class, ae2.crafting.graph.CraftingGraphNode.class,
                ae2.crafting.graph.CompiledCraftingGraph.class,
                ae2.crafting.graph.MaterialClosure.class);
            // Resolve nested cursors used in the initial graph build before a server grant starts.
            for (var root : List.of(CraftingSnapshot.class, RecipeDefinitions.class, GraphCraftingPlanner.class,
                    ae2.crafting.graph.GraphBuilder.class, ae2.crafting.graph.CraftingGraphTopology.class,
                    ae2.crafting.graph.CompiledCraftingGraph.class, PlanningSession.class, CraftingPlan.class)) {
                root.getDeclaredClasses();
            }
            if (jdk.jfr.FlightRecorder.isInitialized()) {
                for (var event : List.of(RequestTrace.class, RequestTrace.Tick.class, WorkerTrace.class, WorkerTrace.BuildStage.class,
                        WorkerTrace.EdgeReads.class, ae2.crafting.planning.SnapshotTrace.class,
                        ae2.crafting.planning.SnapshotTrace.IndexWrites.class, ae2.crafting.planning.SchedulingTrace.class)) {
                    jdk.jfr.FlightRecorder.register(event);
                }
            }
            try {
                var lookup = java.lang.invoke.MethodHandles.lookup();
                for (var type : List.of(CraftingCalculation.class, CraftingSnapshot.class, PlanningPolicy.Selector.class, PlanningPolicy.class,
                        CompletableFuture.class, Capture.class,
                        ae2.api.networking.crafting.CraftingRoute.class, MatchingMetrics.class)) {
                    lookup.ensureInitialized(type);
                }
            } catch (IllegalAccessException error) {
                throw new ExceptionInInitializerError(error);
            }
            ae2.core.AppEngBase.LOGGER.info("Loaded {} crafting runtime roots in {} us", roots.size(),
                java.util.concurrent.TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start));
        }
    }

    public CraftingRequests(Executor executor) {
        this.executor = executor;
    }


    public Future<ICraftingPlan> begin(World world, IGrid grid, ICraftingSimulationRequester requester,
                                      List<GenericStack> targets, CalculationStrategy strategy,
                                      TemporaryPseudoCraftingProvider placeholder, long revision) {
        if (world == null || grid == null || requester == null || targets == null || targets.isEmpty()) {
            throw new IllegalArgumentException("Invalid crafting request");
        }
        var id = UUID.randomUUID();
        var policy = requester.planningPolicy();
        var future = new CompletableFuture<ICraftingPlan>();
        boolean observed = false;
        var trace = jdk.jfr.FlightRecorder.isInitialized() ? RequestTrace.start(id) : null;
        try {
            policy.started(id);
            var epoch = TickHandler.instance().getCraftingSessionEpoch();
            var demands = List.copyOf(targets);
            if (trace != null) trace.amount = demands.getFirst().amount();
            var capture = new Capture(world, grid, requester, demands, strategy, placeholder, revision, id,
                policy, future, trace, epoch);
            future.whenComplete((plan, error) -> {
                TickHandler.instance().unregisterCraftingSimulation(world, capture);
                var vm = capture.vm;
                var verifier = capture.verifier;
                var snapshot = capture.snapshot;
                if (future.isCancelled()) {
                    if (vm != null) vm.cancel();
                    if (verifier != null) verifier.cancel();
                }
                String status = future.isCancelled() ? "CANCELLED" : error instanceof BudgetExceeded ?
                    "BUDGET_EXHAUSTED" : error != null ? "FAILED" : plan.simulation() ? "MISSING" : "READY";
                if (trace != null) trace.finish(status, snapshot, vm == null ? 0 : vm.operations(),
                    verifier == null ? 0 : verifier.workerPausedNanos(), verifier == null ? 0 : verifier.callbackWaitNanos());
                policy.matching(id, capture.metrics.report());
                policy.finished(id, status, (snapshot == null ? 0 : snapshot.operations()) + (vm == null ? 0 : vm.operations()),
                    vm == null ? 0 : vm.peakDepth(), vm == null ? 0 : vm.attempts(), vm == null ? 0 : vm.rollbacks());
            });
            observed = true;
            if (trace != null) trace.registered();
            TickHandler.instance().registerCraftingSimulation(world, capture, epoch);
        } catch (RuntimeException error) {
            future.completeExceptionally(error);
            if (!observed) {
                if (trace != null) trace.finish("FAILED", null, 0, 0, 0);
                policy.finished(id, "FAILED", 0, 0, 0, 0);
            }
        }
        return future;
    }

    /** One owner of the resumable capture and its worker handoffs. */
    private final class Capture implements TickHandler.CraftingJob {
        private final World world;
        private final IGrid grid;
        private final ICraftingSimulationRequester requester;
        private final List<GenericStack> demands;
        private final CalculationStrategy strategy;
        private final TemporaryPseudoCraftingProvider placeholder;
        private final long revision;
        private final UUID id;
        private final PlanningPolicy policy;
        private final CompletableFuture<ICraftingPlan> future;
        private final RequestTrace trace;
        private final long epoch;

        Capture(World world, IGrid grid, ICraftingSimulationRequester requester,
                List<GenericStack> demands, CalculationStrategy strategy, TemporaryPseudoCraftingProvider placeholder,
                long revision, UUID id, PlanningPolicy policy,
                CompletableFuture<ICraftingPlan> future, RequestTrace trace, long epoch) {
            this.world = world;
            this.grid = grid;
            this.requester = requester;
            this.demands = demands;
            this.strategy = strategy;
            this.placeholder = placeholder;
            this.revision = revision;
            this.id = id;
            this.policy = policy;
            this.future = future;
            this.trace = trace;
            this.epoch = epoch;
        }

        final MatchingMetrics metrics = new MatchingMetrics();
        private PlanningSlice.Forecast forecast;
        volatile Ticket ticket;
        volatile CraftingSnapshot snapshot;
        volatile CraftingCalculation verifier;
        boolean shareDefinitions, cacheable;
        volatile PlanningSession<AEKey, IPatternDetails> vm;
        volatile boolean submitted;
        volatile boolean resumeCapture;
        boolean indexed, captured, workerCapture, publicationChecked;
        boolean checkedCache;
        KeyCounter.Snapshot balances;
        boolean customSubset, checkedSubset;
        KeyCounter.Snapshot.Projection projection;

        /** Preparation runs on the world thread within the same grant as capture. */
        private Iterator<GenericStack> pending;
        private LinkedHashMap<AEKey, Long> amounts;
        private ArrayList<GenericStack> merged;

        private boolean prepare(PlanningSlice slice) {
            slice.preparing(Preparation.TICKET);
            long deadline = slice.deadline();
            if (ticket == null && demands.size() > 1) {
                if (pending == null) {
                    pending = demands.iterator();
                    amounts = new LinkedHashMap<>();
                    merged = new ArrayList<>();
                }
                while (pending.hasNext()) {
                    if (!slice.take()) return false;
                    var demand = pending.next();
                    amounts.merge(demand.what(), demand.amount(), Math::addExact);
                }
                while (!amounts.isEmpty()) {
                    if (!slice.take()) return false;
                    var entry = amounts.pollFirstEntry();
                    merged.add(new GenericStack(entry.getKey(), entry.getValue()));
                }
            }
            if (ticket == null) {
                if (!slice.canStartColdOperation()) return false;
                ticket = new Ticket(network, id, revision, demands.size() == 1 ? demands : List.copyOf(merged),
                    requester.protectedAmount(), metrics);
                if (trace != null) trace.amount = ticket.targets.getFirst().amount();
            }
            if (future.isDone() || System.nanoTime() >= deadline) return false;
            if (snapshot == null) {
                if (balances == null) {
                    slice.preparing(Preparation.STORAGE);
                    var storage = grid.getStorageService();
                    var inventory = storage instanceof ae2.me.service.StorageService service
                        ? service.captureInventory(slice::take) : storage.getCachedInventory();
                    slice.preparing(Preparation.FREEZE);
                    if (inventory != null && System.nanoTime() < deadline) balances = inventory.capture(slice::take);
                    if (balances == null) return false;
                }
                slice.preparing(Preparation.SUBSET);
                if (!checkedSubset) {
                    if (!slice.canStartColdOperation()) return false;
                    var subset = requester.getSimulationSubset(ticket.root);
                    customSubset = subset != null;
                    if (customSubset && !subset.isEmpty())
                        projection = balances.new Projection(subset, ticket.root);
                    checkedSubset = true;
                }
                if (projection != null) {
                    var selected = projection.advance(slice::take);
                    if (selected == null) return false;
                    balances = selected;
                    projection = null;
                }
                if (!slice.canStartColdOperation()) return false;
                slice.preparing(Preparation.CONTEXT);
                snapshot = new CraftingSnapshot(world, grid, requester, ticket.targets, strategy, policy,
                    balances, ticket.protectedAmount);
            } else slice.preparing(Preparation.CONTEXT);
            if (future.isDone() || System.nanoTime() >= deadline) return false;
            if (!snapshot.prepare(slice) || !slice.canStartColdOperation()) return false;
            slice.preparing(Preparation.VERIFY);
            var inventory = new ae2.crafting.inv.NetworkCraftingSimulationState(balances);
            inventory.protect(ticket.root, ticket.protectedAmount);
            verifier = new CraftingCalculation(world, grid, requester, ticket.targets.getFirst(), strategy, inventory, epoch);
            verifier.customInventorySubset = customSubset;
            verifier.manageByRequest();
            shareDefinitions = policy == PlanningPolicy.DEFAULT && placeholder == null
                && verifier.getTemporaryProviders().isEmpty() && !snapshot.hasTemporaryPatterns()
                && ticket.targets.size() == 1 && !verifier.route.locked() && verifier.route.choices().isEmpty();
            cacheable = shareDefinitions && ticket.protectedAmount == 0 && !verifier.customInventorySubset
                && CraftingCalculation.memoizationCacheSize() > 0;
            return true;
        }

        @Override public boolean advanceUntil(long deadline) {
            if (future.isDone()) return false;
            if (System.nanoTime() >= deadline) return true;
            if (resumeCapture) {
                resumeCapture = false;
                workerCapture = submitted = false;
                if (trace != null) trace.returnToOwner();
                verifier.requireTickGrant();
            }
            if (trace != null) trace.tick(!submitted);
            PlanningSlice slice = null;
            try {
                if (!submitted) {
                    try (var scope = metrics.enter(MatchingMetrics.Stage.SNAPSHOT)) {
                        var limits = grid.getCraftingService() instanceof CraftingService service
                            ? service.planningLimits() : PlanningPolicy.Limits.DEFAULT;
                        if (forecast == null) forecast = new PlanningSlice.Forecast();
                        slice = new PlanningSlice(Math.min(limits.sliceOperations(),
                            Math.max(1, policy.captureOperations())), deadline, future::isDone, forecast);
                        if (trace != null) slice.trace(trace);
                        if (verifier == null) {
                            boolean prepared = prepare(slice);
                            slice.preparing(null);
                            if (!prepared) return !future.isDone();
                        }
                        if (future.isDone() || System.nanoTime() >= deadline) return !future.isDone();
                        boolean pendingCapture = advance(slice);
                        if (!submitted) return pendingCapture;
                    }
                }
                if (future.isDone()) return false;
                try (var scope = metrics.enter(MatchingMetrics.Stage.TICK)) {
                    if (slice != null) dispatch(slice);
                    else verifier.advanceUntil(deadline);
                }
                return !future.isDone();
            } catch (Throwable error) {
                future.completeExceptionally(error);
                return false;
            } finally {
                if (slice != null) slice.finishCapture(false);
                if (trace != null) trace.endTick(slice, submitted ? "worker" : verifier == null ? "prepare" : indexed ? "snapshot" : "index");
            }
        }

        private boolean advance(PlanningSlice slice) {
            if (grid.getCraftingService() instanceof CraftingService service) {
                if (!indexed) {
                    if (!service.preparePlanningIndex(slice)) {
                        if (slice.indexWrites() != null && shareDefinitions && !verifier.customInventorySubset
                                && snapshot.canPublish() && !slice.spent()) {
                            workerCapture = submitted = true;
                            slice.finishCapture(true);
                            if (trace != null) {
                                trace.directIndex = true;
                                trace.submit(false);
                            }
                        }
                        return !future.isDone();
                    }
                    indexed = true;
                    ticket.revision = service.planningRevision();
                } else if (service.planningRevision() != ticket.revision) {
                    throw new IllegalStateException("Changed crafting network");
                }
                if (!checkedCache) {
                    if (!slice.take(ae2.crafting.planning.SnapshotTrace.Step.CACHE)) return !future.isDone();
                    slice.label(ae2.crafting.planning.SnapshotTrace.Step.CACHE);
                    checkedCache = true;
                    if (cacheable) {
                        ticket.key = new RequestKey(epoch, ticket.revision, snapshot.inventoryGeneration(),
                            ticket.targets.getFirst(), strategy, verifier.limits, verifier.getRecursiveIngredientReserveAmount());
                        var cached = lookup(world, ticket.key);
                        if (cached != null) {
                            if (cached.index.immutable()) {
                                if (trace != null) trace.path = "staticPlan";
                                future.complete(new CraftingPlan(cached.plan, ticket.receipt()));
                                return false;
                            }
                            snapshot.validate(cached.index);
                            ticket.candidate = cached;
                        }
                    }
                    if (ticket.candidate == null && shareDefinitions) {
                        var graph = service.peekCachedGraph(ticket.targets.getFirst().what());
                        if (graph != null && graph.cacheRevision() == ticket.revision && graph.definitions() != null)
                            snapshot.validate(graph.definitions());
                    }
                }
            }
            if (!publicationChecked && shareDefinitions && !verifier.customInventorySubset
                    && snapshot.canPublish() && grid.getCraftingService() instanceof CraftingService service) {
                var publication = service.publication(ticket.root);
                publicationChecked = true;
                if (publication != null) {
                    snapshot.bind(publication);
                    workerCapture = true;
                }
            }
            if (!workerCapture && !captured) {
                captured = snapshot.advance(slice);
                workerCapture = snapshot.workerRequested();
                if (!captured && !workerCapture) return !future.isDone();
            }
            if (future.isDone()) return false;
            if (ticket.candidate != null) {
                // The request key pins inventory, providers and policy. A matching slot proof
                // leaves the sealed plan's withdrawals and delivery unchanged.
                if (snapshot.reusedIndex()) {
                    if (!(grid.getCraftingService() instanceof CraftingService service)
                        || service.planningRevision() != ticket.revision)
                        throw new IllegalStateException("Changed crafting network");
                    if (trace != null) trace.path = "validatedPlan";
                    future.complete(new CraftingPlan(ticket.candidate.plan, ticket.receipt()));
                    return false;
                }
                invalidate(ticket.candidate.index);
                ticket.candidate = null;
            }
            if (ticket.key != null) ticket.index = snapshot.index();
            if (slice.exhaustedOperations() || System.nanoTime() >= slice.deadline()) return true;
            slice.finishCapture(true);
            submitted = true;
            if (trace != null) trace.submit(snapshot.reusedIndex());
            return true;
        }

        private void dispatch(PlanningSlice slice) {
            long deadline = slice.deadline();
            boolean independent = workerCapture || !snapshot.mixed() && shareDefinitions && !verifier.customInventorySubset && snapshot.index() != null;
            if (trace != null) trace.independent = independent;
            if (independent) verifier.releaseSnapshotWorker();
            boolean granted = !independent && verifier.grantUntil(deadline);
            var writes = slice.indexWrites();
            if (writes == null) {
                executor.execute(this::runWorker);
            } else {
                var service = (CraftingService) grid.getCraftingService();
                writes.thenRunAsync(() -> {
                    if (future.isDone()) return;
                    if (trace != null) trace.indexReady();
                    var published = service.publishCompleted(writes, ticket.root);
                    if (published == null) {
                        resumeCapture = true;
                        return;
                    }
                    ticket.revision = published.revision;
                    indexed = checkedCache = publicationChecked = true;
                    if (cacheable) ticket.key = new RequestKey(epoch, ticket.revision, snapshot.inventoryGeneration(),
                        ticket.targets.getFirst(), strategy, verifier.limits, verifier.getRecursiveIngredientReserveAmount());
                    snapshot.bind(published);
                    runWorker();
                }, executor).exceptionally(failure -> {
                    verifier.cancel();
                    future.completeExceptionally(failure);
                    return null;
                });
            }
            if (granted && !future.isDone()) verifier.awaitGrant();
        }

        private void runWorker() {
            try {
                if (future.isDone()) return;
                if (trace != null) trace.worker();
                verifier.yieldRequest();
                if (future.isDone()) return;
                if (workerCapture) {
                    var thread = trace == null ? null : java.lang.management.ManagementFactory.getThreadMXBean();
                    long start = thread != null && thread.isCurrentThreadCpuTimeSupported()
                        ? thread.getCurrentThreadCpuTime() : -1;
                    try (var scope = metrics.enter(MatchingMetrics.Stage.WORKER_CAPTURE)) {
                        var grant = new PlanningSlice(Integer.MAX_VALUE, Long.MAX_VALUE, future::isDone);
                        if (!snapshot.advance(grant, true) && !snapshot.ownerRequired()) {
                            if (future.isDone()) return;
                            throw new BudgetExceeded();
                        }
                    }
                    if (trace != null) {
                        trace.workerCapture = true;
                        trace.workerCaptureCpu = start < 0 ? -1 : trace.workerCaptureCpu + thread.getCurrentThreadCpuTime() - start;
                    }
                    if (snapshot.ownerRequired() || snapshot.mixed()) {
                        captured = !snapshot.ownerRequired();
                        resumeCapture = true;
                        return;
                    }
                    if (ticket.key != null) ticket.index = snapshot.index();
                }
                long sessionStart = trace == null ? 0 : RequestTrace.cpu();
                vm = snapshot.session(verifier);
                if (trace != null) trace.sessionCpu = sessionStart < 0 ? -1 : RequestTrace.cpu() - sessionStart;
                verifier.startTrace(WorkerTrace.start(trace, verifier.workerPausedNanos()));
                new Runner(verifier, vm, policy, ticket, future, verifier.getTemporaryProviders(), placeholder).run();
            } catch (Throwable error) {
                verifier.cancel();
                future.completeExceptionally(error);
            }
        }

        @Override public void cancel() { future.cancel(false); }
    }

    public static final class BudgetExceeded extends IllegalStateException {
        public BudgetExceeded() { super("BUDGET_EXHAUSTED"); }
    }

    record Receipt(UUID network, UUID requestId, long revision, AEKey root, List<GenericStack> targets,
                   long protectedAmount, boolean followsRoute) {}

    private static final class Submission {
        ICraftingSubmitResult accepted;
        boolean submitting;
    }

    private final Map<Receipt, Submission> submissions = java.util.Collections.synchronizedMap(
        new java.util.WeakHashMap<>());

    private static final class Ticket {
        final MatchingMetrics metrics;
        final UUID network;
        final UUID requestId;
        long revision;
        RequestKey key;
        RecipeDefinitions index;
        Memo candidate;
        final AEKey root;

        final List<GenericStack> targets;
        final long protectedAmount;
        boolean followsRoute = true;

        Receipt receipt() {
            return new Receipt(network, requestId, revision, root, targets, protectedAmount, followsRoute);
        }

        Ticket(UUID network, UUID id, long revision, List<GenericStack> demands, long protectedAmount, MatchingMetrics metrics) {
            this.metrics = metrics;
            this.network = network;
            this.requestId = id;
            this.revision = revision;
            targets = demands;
            this.root = targets.getFirst().what();

            this.protectedAmount = protectedAmount;
        }
    }

    public ICraftingSubmitResult submit(ICraftingPlan plan, CraftingService service, long revision,
                                        Supplier<ICraftingSubmitResult> acquire) {
        var ticket = plan instanceof CraftingPlan single ? single.receipt :
            plan instanceof BatchCraftingPlan batch ? batch.receipt : null;
        if (ticket == null) return acquire.get();
        if (!network.equals(ticket.network)) return CraftingSubmitResult.NO_CRAFTING_PATTERN;
        var submission = submissions.computeIfAbsent(ticket, ignored -> new Submission());
        synchronized (submission) {
            if (submission.accepted != null) return submission.accepted;
            if (submission.submitting) return CraftingSubmitResult.CPU_BUSY;
            submission.submitting = true;
            try {
                if (revision != ticket.revision) {
                    var providers = ((TemporaryProviderCarrier) plan).temporaryProviders();
                    for (var pattern : plan.patternTimes().keySet()) {
                        boolean temporary = false;
                        for (var provider : providers) {
                            if (provider.getAvailablePatterns().contains(IPatternDetails.sourceOf(pattern))) {
                                temporary = true;
                                break;
                            }
                        }
                        if (temporary) continue;
                        boolean available = false;
                        for (var candidate : service.getCraftingFor(pattern.getPrimaryOutput().what())) {
                            if (candidate == IPatternDetails.sourceOf(pattern)) {
                                available = true;
                                break;
                            }
                        }
                        if (!available || service.getProvidersSnapshot(pattern).isEmpty())
                            return CraftingSubmitResult.NO_CRAFTING_PATTERN;
                    }
                }
                var stock = service.getGrid().getStorageService().getCachedInventory();
                long baseline = ticket.protectedAmount;
                if (stock.get(ticket.root) < baseline)
                    return CraftingSubmitResult.missingIngredient(new GenericStack(ticket.root, baseline - stock.get(ticket.root)));
                for (var entry : plan.usedItems()) {
                    var key = entry.getKey();
                    long available = stock.get(key) - (ticket.root.equals(key) ? baseline : 0);
                    if (entry.getLongValue() > available)
                        return CraftingSubmitResult.missingIngredient(new GenericStack(key, entry.getLongValue() - available));
                }
                var result = acquire.get();
                if (result.successful()) submission.accepted = result;
                return result;
            } finally {
                submission.submitting = false;
            }
        }
    }

    private final class Runner implements Runnable {
        final CraftingCalculation verifier;
        final PlanningSession<AEKey, IPatternDetails> vm;
        final PlanningPolicy policy;
        final Ticket ticket;
        final CompletableFuture<ICraftingPlan> future;
        final List<ICraftingProvider> providers;
        final TemporaryPseudoCraftingProvider placeholder;

        Runner(CraftingCalculation verifier, PlanningSession<AEKey, IPatternDetails> vm, PlanningPolicy policy, Ticket ticket,
               CompletableFuture<ICraftingPlan> future, List<ICraftingProvider> providers,
               TemporaryPseudoCraftingProvider placeholder) {
            this.verifier = verifier;
            this.vm = vm;
            this.policy = policy;
            this.ticket = ticket;
            this.future = future;
            this.providers = providers;
            this.placeholder = placeholder;
        }

        @Override public void run() {
            if (future.isDone()) return;
            try {
                ICraftingPlan result;
                try (var scope = ticket.metrics.enter(MatchingMetrics.Stage.WORKER)) {
                    result = verifier.runScheduled(() -> {
                        int slice = Math.min(verifier.limits.sliceOperations(), Math.max(1, policy.sliceOperations()));
                        while (!future.isDone()) {
                            switch (vm.step(slice)) {
                                case YIELDED -> verifier.yieldRequest();
                                case CANCELLED -> throw new InterruptedException();
                                case BUDGET_EXHAUSTED -> throw new BudgetExceeded();
                                case SATISFIED -> throw new IllegalStateException("Empty production request");
                                case READY, MISSING -> {
                                    verifier.yieldRequest();
                                    verifier.publishing(vm.operations());
                                    return publish(slice);
                                }
                            }
                        }
                        throw new InterruptedException();
                    });
                } finally {
                    verifier.finishTrace(vm.operations());
                }
                if (ticket.index != null && verifier.proof() != null && result instanceof CraftingPlan plan && !plan.simulation()
                    && (ticket.index.immutable() || plan.hasVerifiedOutputAmounts()) && !future.isDone()) {
                    remember(new Memo(new java.lang.ref.WeakReference<>(verifier.getLevel()), ticket.key,
                        ticket.index, new CraftingPlan(plan, null)));
                }
                future.complete(result);
            } catch (Throwable failure) {
                future.completeExceptionally(failure);
            }
        }

        private ICraftingPlan publish(int slice) throws InterruptedException {
            var publication = new Publication();
            long start = vm.operations();
            while (!future.isDone()) {
                long remaining = vm.publicationBudget();
                if (remaining == 0) throw new BudgetExceeded();
                verifier.beginPublication(remaining - 1);
                var result = publication.advance();
                vm.chargePublication(remaining - verifier.unspentOperations());
                if (result != null) return result;
                if (vm.operations() - start >= slice) {
                    verifier.yieldRequest();
                    start = vm.operations();
                }
            }
            throw new InterruptedException();
        }

        /** The worker transfers ownership only after every material, route and replay check has completed. */
        private final class Publication {
            final PlanningSession.Dispatch<AEKey, IPatternDetails> result = vm.dispatch();
            final FrozenPatternCounts.Builder times;
            final ArrayList<CraftingDispatchOrder.Step> order = new ArrayList<>();
            final KeyCounter used = KeyCounter.checked(), emitted = KeyCounter.checked(), missing = KeyCounter.checked();
            final Iterator<KeyCounter> targets = List.of(used, emitted, missing).iterator();
            final Iterator<Map<AEKey, Long>> supplies = List.of(result.used(), result.emitted(), result.missing()).iterator();
            final Iterator<Map.Entry<AEKey, Long>> deliveries = result.delivered().entrySet().iterator();
            final IPatternDetails preferred = verifier.route.choices().get(List.of(ticket.root));
            CraftingPlan plan = verifier.proof();
            final boolean graph = plan != null;
            Iterator<Map.Entry<AEKey, Long>> balances;
            KeyCounter target;
            int position, input, output;
            boolean ordered = true;
            long generated;
            double bytes = 8.0 * result.delivered().size();
            CraftingCpuReplay.Proof replay;
            CraftingPlan.Publication seal;

            Publication() {
                times = graph ? null : new FrozenPatternCounts.Builder(result.steps().size());
                ticket.followsRoute = vm.followsRoute();
                if (graph && preferred == null) position = result.steps().size();
            }

            ICraftingPlan advance() throws InterruptedException {
                if (seal != null) {
                    var published = seal.advance();
                    if (published == null || placeholder == null) return published;
                    return BatchCraftingPlan.fromSharedLedger(placeholder.pattern().getPrimaryOutput(), published,
                        placeholder, ticket.targets);
                }
                if (!graph && deliveries.hasNext()) {
                    var entry = deliveries.next();
                    bytes += 8.0 * entry.getValue() / entry.getKey().getType().getAmountPerByte();
                } else if (position < result.steps().size()) visit(result.steps().get(position));
                else if (!graph && balances != null && balances.hasNext()) {
                    var entry = balances.next();
                    target.set(entry.getKey(), entry.getValue());
                } else if (!graph && supplies.hasNext()) {
                    balances = supplies.next().entrySet().iterator();
                    target = targets.next();
                } else if (plan == null) {
                    long requested = result.delivered().get(ticket.root);
                    bytes += 8.0 * times.size();
                    if (bytes >= Long.MAX_VALUE) throw new ArithmeticException("Crafting storage overflow");
                    plan = new CraftingPlan(new GenericStack(ticket.root, requested), (long) Math.ceil(bytes),
                        !result.missing().isEmpty(), result.alternatives(), used, emitted, missing,
                        Math.max(0, generated - requested), times.freeze(), providers,
                        null, new CraftingAttemptMetrics(), null);
                    if (ordered && !order.isEmpty())
                        plan.recordDispatchOrder(List.of(new CraftingDispatchOrder.Batch(order, 1, true)));
                    plan.prepareDeliveries(ticket.targets);
                    if (!plan.simulation()) replay = new CraftingCpuReplay.Proof(plan, verifier);
                } else if (replay != null) {
                    var valid = replay.advance();
                    if (valid == null) return null;
                    if (!valid) throw new IllegalStateException("Stack plan failed CPU replay validation");
                    replay = null;
                } else seal = plan.new Publication(ticket.receipt());
                return null;
            }

            void visit(PlanningSession.Step<IPatternDetails> step) {
                var pattern = step.pattern();
                if (!graph && input == 0) {
                    times.add(pattern, step.times());
                    order.add(new CraftingDispatchOrder.Step(pattern, step.times()));
                    bytes += step.times();
                    if (pattern instanceof ae2.api.crafting.IAssemblerPattern
                        || ae2.helpers.patternprovider.PseudoPatternDetails.isPseudo(pattern)) ordered = false;
                    input++;
                } else if (!graph && input <= pattern.getInputs().length) {
                    var slot = pattern.getInputs()[input++ - 1];
                    var options = slot.possibleInputs();
                    if (options.length != 1 || slot.match() == IPatternDetails.IInput.Match.FUZZY) ordered = false;
                    var stack = options[0];
                    bytes += 8.0 * step.times() * slot.getMultiplier() * stack.amount()
                        / stack.what().getType().getAmountPerByte();
                } else if (output < pattern.getOutputs().size()) {
                    var made = pattern.getOutputs().get(output++);
                    if (!ticket.root.equals(made.what())) return;
                    if (!graph) generated = Math.addExact(generated, Math.multiplyExact(step.times(), made.amount()));
                    else if (IPatternDetails.sourceOf(pattern) != preferred) ticket.followsRoute = false;
                } else {
                    position++;
                    input = output = 0;
                }
            }
        }
    }
}
