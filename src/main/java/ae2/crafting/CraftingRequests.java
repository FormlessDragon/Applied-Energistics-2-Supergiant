package ae2.crafting;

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
        var trace = RequestTrace.start(id);
        try {
            policy.started(id);
            var ticket = new Ticket(network, id, revision, targets, requester.protectedAmount());
            if (trace != null) trace.amount = ticket.targets.getFirst().amount();
            CraftingSnapshot snapshot;
            try (var scope = ticket.metrics.enter(MatchingMetrics.Stage.SNAPSHOT)) {
                snapshot = new CraftingSnapshot(world, grid, requester, ticket.targets, strategy, policy);
            }
            var providers = List.copyOf(requester.getAdditionalProviders());
            var epoch = TickHandler.instance().getCraftingSessionEpoch();
            var verifier = new CraftingCalculation(world, grid, requester, ticket.targets.getFirst(), strategy, null, epoch);
            verifier.manageByRequest();
            boolean shareDefinitions = policy == PlanningPolicy.DEFAULT && placeholder == null && providers.isEmpty()
                && !snapshot.hasTemporaryPatterns() && ticket.targets.size() == 1
                && verifier.route.equals(ae2.api.networking.crafting.CraftingRoute.OPEN);
            boolean cacheable = shareDefinitions && ticket.protectedAmount == 0
                && !verifier.customInventorySubset && CraftingCalculation.memoizationCacheSize() > 0;
            var capture = new TickHandler.CraftingJob() {
                volatile PlanningSession<AEKey, IPatternDetails> vm;
                volatile boolean submitted;
                boolean indexed;
                boolean checkedCache;

                @Override public boolean simulateFor(int micros) {
                    if (future.isDone()) return false;
                    long deadline = System.nanoTime() + micros * 1000L;
                    if (trace != null) trace.tick(!submitted);
                    PlanningSlice slice = null;
                    try (var scope = ticket.metrics.enter(submitted ? MatchingMetrics.Stage.TICK : MatchingMetrics.Stage.SNAPSHOT)) {
                        if (submitted) {
                            verifier.advanceUntil(deadline);
                            return !future.isDone();
                        }
                        slice = new PlanningSlice(Math.min(verifier.limits.sliceOperations(),
                            Math.max(1, policy.captureOperations())), deadline, future::isDone);
                        if (trace != null) slice.trace(trace);
                        return advance(slice);
                    } catch (Throwable error) {
                        future.completeExceptionally(error);
                        return false;
                    } finally {
                        if (slice != null) slice.finishCapture(false);
                        if (trace != null) trace.endTick(slice);
                    }
                }

                private boolean advance(PlanningSlice slice) {
                    if (grid.getCraftingService() instanceof CraftingService service) {
                        if (!indexed) {
                            if (!service.preparePlanningIndex(slice)) return !future.isDone();
                            indexed = true;
                            ticket.revision = service.planningRevision();
                        } else if (service.planningRevision() != ticket.revision) {
                            throw new IllegalStateException("Changed crafting network");
                        }
                        if (!checkedCache) {
                            if (!slice.take()) return !future.isDone();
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
                    if (!snapshot.advance(slice)) return !future.isDone();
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
                    slice.finishCapture(true);
                    submitted = true;
                    if (trace != null) trace.submit(snapshot.reusedIndex());
                    boolean granted = !slice.exhaustedOperations() && verifier.grantUntil(slice.deadline());
                    executor.execute(() -> {
                        try {
                            if (future.isDone()) return;
                            if (trace != null) trace.worker();
                            vm = snapshot.session(verifier);
                            verifier.startTrace(WorkerTrace.start(trace));
                            new Runner(verifier, vm, policy, ticket, future, providers, placeholder).run();
                        } catch (Throwable error) {
                            verifier.cancel();
                            future.completeExceptionally(error);
                        }
                    });
                    if (granted && !future.isDone()) verifier.awaitGrant();
                    return !future.isDone();
                }

                @Override public void cancel() { future.cancel(false); }
            };
            future.whenComplete((plan, error) -> {
                TickHandler.instance().unregisterCraftingSimulation(world, capture);
                var vm = capture.vm;
                if (future.isCancelled()) {
                    if (vm != null) vm.cancel();
                    verifier.cancel();
                }
                String status = future.isCancelled() ? "CANCELLED" : error instanceof BudgetExceeded ?
                    "BUDGET_EXHAUSTED" : error != null ? "FAILED" : plan.simulation() ? "MISSING" : "READY";
                if (trace != null) trace.finish(status, snapshot, vm == null ? 0 : vm.operations(),
                    verifier.workerPausedNanos(), verifier.callbackWaitNanos());
                policy.matching(id, ticket.metrics.report());
                policy.finished(id, status, snapshot.operations() + (vm == null ? 0 : vm.operations()),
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
        final MatchingMetrics metrics = new MatchingMetrics();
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

        Ticket(UUID network, UUID id, long revision, List<GenericStack> demands, long protectedAmount) {
            this.network = network;
            this.requestId = id;
            this.revision = revision;
            var amounts = new java.util.LinkedHashMap<AEKey, Long>();
            for (var demand : demands) amounts.merge(demand.what(), demand.amount(), Math::addExact);
            var merged = new ArrayList<GenericStack>();
            amounts.forEach((key, amount) -> merged.add(new GenericStack(key, amount)));
            this.targets = List.copyOf(merged);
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
