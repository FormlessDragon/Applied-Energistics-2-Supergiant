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
import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.AmountOverflowException;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.core.localization.PlayerMessages;
import ae2.crafting.graph.CraftingGraph;
import ae2.crafting.graph.CompiledCraftingGraph;
import ae2.crafting.graph.CraftingGraphTopology;
import ae2.crafting.graph.CraftingGraphDisplaySnapshot;
import ae2.crafting.graph.CraftingGraphNode;
import ae2.crafting.graph.DemandPropagation;
import ae2.crafting.graph.GraphBuilder;
import ae2.crafting.matching.InputMatching;
import ae2.crafting.planning.FrozenPatternCounts;
import ae2.crafting.graph.GraphExecutor;
import ae2.crafting.graph.LocalBoundaryChanged;
import ae2.crafting.graph.LocalComponentPlan;
import ae2.crafting.graph.LocalPatternPlan;
import ae2.crafting.inv.ChildCraftingSimulationState;
import ae2.crafting.inv.CraftingSimulationState;
import ae2.me.service.CraftingService;
import ae2.util.CollectionLoops;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static ae2.crafting.PlanningAmounts.divideCeil;


/** Evaluates graph alternatives, shortage allocation and dispatch feasibility. */
final class GraphCraftingPlanner {
    private final CraftingCalculation job;

    GraphCraftingPlanner(CraftingCalculation job) {
        this.job = job;
    }

    private Attempt current;
    private long lower, upper;
    private boolean searching, rebuild;
    private CraftingPlan candidate;
    private CraftingCalculation.Repair probe;

    /** The VM retains the search interval and the uncommitted graph between instructions. */
    CraftingPlan advance() throws InterruptedException {
        if (current == null) {
            searching = job.strategy == CalculationStrategy.CRAFT_LESS;
            if (searching) job.memoReplayEnabled = false;
            upper = job.requestedAmount;
            startAttempt();
            return null;
        }
        if (!searching) return current.advance();
        try {
            if (candidate == null) {
                candidate = current.advance();
                return null;
            }
            if (probe == null) probe = job.new Repair(candidate);
            var repaired = probe.advance();
            if (repaired == null) return null;
            candidate = repaired;
        } catch (AmountOverflowException overflow) {
            if (rebuild) throw overflow;
            candidate = null;
        }
        boolean valid = candidate != null && candidate.missingItems().isEmpty();
        if (rebuild) {
            if (valid) return candidate;
            throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingPlanRebuildFailed,
                job.output, Long.toString(lower));
        }
        if (valid) lower = current.amount;
        else upper = current.amount - 1;
        candidate = null;
        startAttempt();
        return null;
    }

    void discard() {
        if (current != null && current.search != null && current.search.branch != null)
            current.search.branch.rollback();
    }

    private void startAttempt() {
        probe = null;
        if (searching) {
            resetAttemptState();
            rebuild = lower == upper;
            if (rebuild && lower == 0) searching = false;
        }
        current = new Attempt(!searching ? job.requestedAmount : rebuild ? lower : lower + (upper - lower) / 2 + 1);
    }

    /**
     * Starts an attempt over. The missing items are a new counter: a plan of an earlier attempt keeps its own.
     */
    private void resetAttemptState() {
        job.stalledMaterial = null;
        job.simulate = false;
        job.allowMissing = true;
        job.missing = KeyCounter.checked();
        job.recursiveMissingSeeds.clear();
        job.intermediateFinalOutputAmount = 0;
        job.recursiveMissingSeedSuppression = 0;
        job.realSeededRecursiveRequests.clear();
        job.realRecursiveSeeds.clear();
        job.realSeededRecursiveKeys.clear();
        job.recursiveFinalOutputInputs.clear();
        job.recursiveReserveCandidates.clear();
        job.graph = null;
    }

    private final class Attempt {
        final long amount;
        final long started = System.nanoTime();
        GraphBuilder.BuildCursor builder;
        long graphRevision;
        CraftingService service;
        CraftingGraph graph;
        Passes passes;
        Search search;

        Attempt(long amount) { this.amount = amount; }

        private CraftingGraph cached;
        private int material, slot = -1;

        private void acquire() throws InterruptedException {
            job.simulate = false;
            job.allowMissing = true;

            service = job.limits.cycles() && job.limits.substitutions() && job.route.choices().isEmpty() && job.craftingService instanceof CraftingService cs ? cs : null;
            graphRevision = service == null ? Long.MIN_VALUE : service.getGraphCacheRevision();
            cached = service == null ? null : service.takeCachedGraph(job.output);
            if (cached == null || !cached.fixedAssemblersStillValid(job)) rebuildGraph();
        }

        private void rebuildGraph() {
            cached = null;
            job.graph = null;
            builder = new GraphBuilder(job).start(job.output, amount);
        }

        /** Provider revision alone cannot certify mutable input quantities after a different request. */
        private void reuse() {
            var previous = cached.definitions();
            var current = job.materialsFor(job.output);
            if (previous != current) {
                if (previous == null || current == null || previous.size() != current.size()) {
                    rebuildGraph();
                    return;
                }
                if (material < current.size()) {
                    var source = current.get(material);
                    var old = previous.get(material);
                    if (slot < 0 ? !source.sameHeader(old) : !source.sameSlot(old, slot)) {
                        rebuildGraph();
                        return;
                    }
                    if (source.isEmpty() || ++slot == source.slots()) {
                        slot = -1;
                        material++;
                    }
                    return;
                }
            }
            graph = cached;
            cached = null;
            graph.resetForReuse();
            var cachedRoot = graph.getRootNode();
            if (cachedRoot == null) throw new IllegalStateException("Cached graph has no root node");
            cachedRoot.setDemandAmount(amount);
            job.recordPerformanceCount("graphCacheHit", 1);
            job.graph = graph;
        }

        CraftingPlan advance() throws InterruptedException {
            if (graph == null) {
                if (builder == null && cached == null) acquire();
                if (cached != null) {
                    reuse();
                    if (cached != null) return null;
                }
                if (builder != null) {
                    if (!builder.advance()) return null;
                    graph = builder.graph();
                    builder = null;
                    if (service != null) graph.setCacheRevision(graphRevision);
                    job.graph = graph;
                }
                passes = new Passes(graph, amount, started);
                return null;
            }
            CraftingPlan result;
            if (search != null) result = search.advance();
            else {
                try {
                    result = passes.advance();
                } catch (AmountOverflowException overflow) {
                    search = new Search(graph, amount, null, overflow);
                    return null;
                } catch (CraftingCalculationFailure failure) {
                    if (job.limitExceeded || failure.getMessageKey() != PlayerMessages.CraftingNoNetOutput
                        && failure.getMessageKey() != PlayerMessages.CraftingLocalPlanningLimit) throw failure;
                    search = new Search(graph, amount, null, null);
                    return null;
                }
                if (result != null && graph.hasAlternatives() && !result.missingItems().isEmpty()) {
                    search = new Search(graph, amount, result, null);
                    return null;
                }
            }
            if (result != null) {
                search = null;
                if (service != null) service.putCachedGraph(job.output, graph);
            }
            return result;
        }
    }

    /** Recovery and scarcity search share a single suspended child graph. Only a winning branch commits. */
    private final class Search {
        enum Phase { READY, CHOICES, ISOLATE, FILTER, FALLBACK, PARTIALS, ROUND, SCARCITY, PRICE, SPLIT, TRY, SINGLE }
        enum Kind { RESTRICTED, FALLBACK, GLOBAL, SINGLE }

        final CraftingGraph original;
        final List<CraftingGraphNode> nodes;
        final long amount;
        final CraftingPlan priority;
        final AmountOverflowException overflow;
        final AEKey stalled = job.stalledMaterial;
        final Map<AEKey, IPatternDetails> ready = new Object2ObjectOpenHashMap<>();
        final Map<AEKey, List<IPatternDetails>> restrictions = new Object2ObjectOpenHashMap<>();
        final Object2DoubleOpenHashMap<AEKey> scarcity = new Object2DoubleOpenHashMap<>();
        final Set<Map<AEKey, IPatternDetails>> tried = new ObjectOpenHashSet<>();
        final List<Map<AEKey, IPatternDetails>> partials = new ObjectArrayList<>();
        Phase phase;
        CraftingPlan last;
        int node, candidate, slot, option, previous, round, partial;
        Iterator<Object2LongMap.Entry<AEKey>> shortages;
        Iterator<Map.Entry<AEKey, IPatternDetails>> entries;
        Map<AEKey, IPatternDetails> choices;
        GraphBuilder.ChoiceCursor prices;
        List<IPatternDetails> keep;
        Branch branch;

        Search(CraftingGraph original, long amount, CraftingPlan priority, AmountOverflowException overflow) {
            this.original = original;
            this.amount = amount;
            this.priority = last = priority;
            this.overflow = overflow;
            nodes = original.getAllNodes();
            tried.add(Map.of());
            if (priority != null && priority.missingItems().get(job.output) == 0) phase = Phase.PARTIALS;
            else if (original.hasAlternatives() && small() && original.getTopology().isCondensed()) {
                phase = Phase.READY;
                node = nodes.size() - 1;
            } else phase = Phase.ISOLATE;
        }

        boolean small() { return nodes.size() <= CraftingCalculation.PARTIAL_ALTERNATIVE_MAX_NODES; }
        boolean full() { return partials.size() >= CraftingCalculation.PARTIAL_ALTERNATIVE_ATTEMPTS; }

        CraftingPlan advance() throws InterruptedException {
            if (branch != null) return branch.advance();
            switch (phase) {
                case READY -> resolve();
                case CHOICES -> {
                    if (entries.hasNext()) {
                        var entry = entries.next();
                        if (original.getNodeFor(entry.getKey()).getPatternCandidates().size() > 1)
                            restrictions.put(entry.getKey(), List.of(entry.getValue()));
                    } else {
                        phase = Phase.ISOLATE;
                        branch = new Branch(Kind.RESTRICTED, Map.of(), restrictions);
                    }
                }
                case ISOLATE -> {
                    if (overflow != null) throw overflow;
                    restrictions.clear();
                    node = candidate = slot = option = 0;
                    phase = Phase.FILTER;
                    if (priority == null && stalled != null && !stalled.equals(job.output))
                        branch = new Branch(Kind.RESTRICTED, Map.of(), Map.of(stalled, List.of()));
                }
                case FILTER -> filter();
                case FALLBACK -> {
                    if (priority == null) branch = new Branch(Kind.FALLBACK, Map.of(), Map.of(job.output, List.of()));
                    else phase = Phase.PARTIALS;
                }
                case PARTIALS -> {
                    if (!small() || full() || node == nodes.size()) phase = Phase.ROUND;
                    else {
                        var current = nodes.get(node);
                        if (candidate == current.getPatternCandidates().size()) {
                            node++;
                            candidate = 0;
                        } else {
                            var pattern = current.getPatternCandidates().get(candidate++);
                            if (pattern != current.getPattern()) partials.add(Map.of(current.getWhat(), pattern));
                        }
                    }
                }
                case ROUND -> {
                    if (round++ >= CraftingCalculation.ALTERNATIVE_ROUNDS) phase = Phase.SINGLE;
                    else {
                        shortages = last.missingItems().iterator();
                        phase = Phase.SCARCITY;
                    }
                }
                case SCARCITY -> {
                    if (shortages.hasNext()) scarcity.addTo(shortages.next().getKey(), 1);
                    else {
                        prices = new GraphBuilder(job).new ChoiceCursor(job.output, scarcity);
                        phase = Phase.PRICE;
                    }
                }
                case PRICE -> {
                    choices = job.timed("choosePatterns", prices::advance);
                    if (choices != null) {
                        prices = null;
                        entries = choices.entrySet().iterator();
                        phase = Phase.SPLIT;
                    }
                }
                case SPLIT -> {
                    if (!small() || full() || !entries.hasNext()) phase = Phase.TRY;
                    else {
                        var entry = entries.next();
                        var single = Map.of(entry.getKey(), entry.getValue());
                        if (!partials.contains(single)) partials.add(single);
                    }
                }
                case TRY -> {
                    phase = Phase.ROUND;
                    if (tried.add(choices)) branch = new Branch(Kind.GLOBAL, choices, Map.of());
                }
                case SINGLE -> {
                    if (partial == partials.size()) return priority;
                    var single = partials.get(partial++);
                    if (tried.add(single)) branch = new Branch(Kind.SINGLE, single, Map.of());
                }
            }
            return null;
        }

        private void resolve() {
            if (node < 0) {
                if (ready.containsKey(job.output)) {
                    entries = ready.entrySet().iterator();
                    phase = Phase.CHOICES;
                } else if (ready.size() == previous) phase = Phase.ISOLATE;
                else {
                    previous = ready.size();
                    node = nodes.size() - 1;
                }
                return;
            }
            var current = nodes.get(node);
            var patterns = current.getPatternCandidates();
            if (current.getPattern() == null || ready.containsKey(current.getWhat()) || candidate == patterns.size()) {
                node--;
                candidate = slot = option = 0;
                return;
            }
            var pattern = patterns.get(candidate);
            var inputs = pattern.getInputs();
            if (slot == inputs.length) {
                ready.put(current.getWhat(), pattern);
                return;
            }
            var options = inputs[slot].possibleInputs();
            if (option == options.length) {
                candidate++;
                slot = option = 0;
                return;
            }
            var key = options[option++].what();
            var dependency = original.getNodeFor(key);
            if (dependency == null || dependency.getPattern() == null || ready.containsKey(key)) {
                slot++;
                option = 0;
            }
        }

        private void filter() {
            if (node == nodes.size()) {
                phase = Phase.FALLBACK;
                node = 0;
                if (!restrictions.isEmpty()) branch = new Branch(Kind.RESTRICTED, Map.of(), restrictions);
                return;
            }
            var current = nodes.get(node);
            var patterns = current.getPatternCandidates();
            if (keep == null) keep = new ObjectArrayList<>();
            if (candidate == patterns.size()) {
                if (keep.size() < patterns.size()) restrictions.put(current.getWhat(), keep);
                keep = null;
                node++;
                candidate = 0;
                return;
            }
            var pattern = patterns.get(candidate);
            var inputs = pattern.getInputs();
            if (slot == inputs.length) {
                keep.add(pattern);
                candidate++;
                slot = option = 0;
                return;
            }
            var options = inputs[slot].possibleInputs();
            if (options.length == 0 || !options[option++].what().equals(job.output)) {
                slot++;
                option = 0;
            } else if (option == options.length) {
                candidate++;
                slot = option = 0;
            }
        }

        private final class Branch {
            final Kind kind;
            final AEKey2LongMap capacities = new AEKey2LongMap.OpenHashMap();
            final Map<AEKey, List<IPatternDetails>> limits;
            final CraftingCalculation.CalculationMarker marker = job.createCalculationMarker();
            final GraphBuilder.BuildCursor builder;
            final boolean alternative;
            final AEKey priorStall = job.stalledMaterial;
            final boolean priorSimulation = job.simulate, priorMissing = job.allowMissing;
            Passes passes;
            CraftingPlan plan;
            CraftingCalculation.Repair repair;
            CraftingStockConversion conversion;
            boolean repaired, replayed;
            CraftingCpuReplay.Proof proof;
            Iterator<Map.Entry<AEKey, List<IPatternDetails>>> cuts;
            AEKey cut;
            int index, pattern, output;

            Branch(Kind kind, Map<AEKey, IPatternDetails> choices, Map<AEKey, List<IPatternDetails>> limits) {
                this.kind = kind;
                this.limits = limits;
                alternative = kind == Kind.GLOBAL || kind == Kind.SINGLE;
                builder = new GraphBuilder(job, choices).start(job.output, amount);
            }

            CraftingPlan advance() throws InterruptedException {
                var previousLimits = job.restrictedPatterns;
                var previousCapacities = job.boundaryCapacities;
                job.boundaryCapacities = capacities;
                boolean previousSearch = job.tryingAlternatives;
                job.restrictedPatterns = limits;
                job.tryingAlternatives = alternative;
                try {
                    return step();
                } catch (InterruptedException | RuntimeException failure) {
                    rollback();
                    if (kind == Kind.FALLBACK || job.limitExceeded || failure instanceof CraftingRequests.BudgetExceeded
                        || failure instanceof java.util.concurrent.CancellationException) throw failure;
                    if (!(failure instanceof CraftingCalculationFailure || failure instanceof AmountOverflowException
                        || alternative && (failure instanceof IllegalArgumentException || failure instanceof IllegalStateException)))
                        throw failure;
                    if (kind == Kind.GLOBAL) phase = Phase.SINGLE;
                    return null;
                } finally {
                    job.restrictedPatterns = previousLimits;
                    job.boundaryCapacities = previousCapacities;
                    job.tryingAlternatives = previousSearch;
                }
            }

            boolean started;
            CraftingPlan step() throws InterruptedException {
                if (!started) {
                    started = true;
                    resetAttemptState();
                }
                if (passes == null) {
                    if (job.timed("buildAlternativeGraph", builder::advance)) {
                        job.graph = builder.graph();
                        passes = new Passes(job.graph, amount, System.nanoTime());
                    }
                } else if (plan == null) {
                    plan = passes.advance();
                } else if (kind == Kind.FALLBACK) {
                    job.restrictedPatterns = Map.of();
                    if (conversion == null) conversion = CraftingStockConversion.start(plan, job, true);
                    if (conversion.advance()) return conversion.result() == null ? plan : conversion.result();
                } else if (repair != null) {
                    var result = repair.advance();
                    if (result != null) {
                        repair = null;
                        repaired = true;
                        plan = result;
                    }
                } else if (alternative) {
                    if (!repaired) repair = job.new Repair(plan);
                    else if (plan.missingItems().isEmpty()) return plan;
                    else {
                        if (kind == Kind.GLOBAL) last = plan;
                        rollback();
                    }
                } else if (!replayed) {
                    if (proof == null) proof = new CraftingCpuReplay.Proof(plan, job);
                    var runs = proof.advance();
                    if (runs == null) return null;
                    proof = null;
                    if (runs) {
                        replayed = true;
                        cuts = limits.entrySet().iterator();
                    } else if (repaired) rollback();
                    else repair = job.new Repair(plan);
                } else if (cut != null) checkCoproduct();
                else if (cuts.hasNext()) {
                    var entry = cuts.next();
                    if (entry.getValue().isEmpty() && plan.missingItems().get(entry.getKey()) > 0) {
                        cut = entry.getKey();
                        index = pattern = output = 0;
                    }
                } else if (plan.missingItems().get(job.output) == 0) {
                    return plan;
                } else rollback();
                return null;
            }

            void checkCoproduct() {
                if (index == nodes.size()) {
                    rollback();
                    return;
                }
                var current = nodes.get(index);
                var candidates = current.getPatternCandidates();
                if (current.getWhat().equals(cut) || pattern == candidates.size()) {
                    index++;
                    pattern = output = 0;
                    return;
                }
                var outputs = candidates.get(pattern).getOutputs();
                if (output == outputs.size()) {
                    pattern++;
                    output = 0;
                } else if (outputs.get(output++).what().equals(cut)) cut = null;
            }

            void rollback() {
                resetAttemptState();
                job.restoreCalculationMarker(marker);
                job.graph = original;
                job.stalledMaterial = priorStall;
                job.simulate = priorSimulation;
                job.allowMissing = priorMissing;
                branch = null;
            }
        }
    }

    /** Boundary expansion and deficit retries retain their own minimums across nested alternative searches. */
    private final class Passes {
        final CraftingGraph graph;
        final long productionAmount, started;
        final Reference2LongOpenHashMap<IPatternDetails> minimums = new Reference2LongOpenHashMap<>();
        final Reference2ObjectOpenHashMap<CraftingGraphNode, KeyCounter> boundaryOverrides = new Reference2ObjectOpenHashMap<>();
        int pass;
        Round round;
        CraftingPlan beforeIncrease;
        KeyCounter previousDeficits;
        Iterator<? extends Map.Entry<CraftingGraphNode, KeyCounter>> changes;
        Iterator<Object2LongMap.Entry<AEKey>> demands;
        GraphBuilder.BoundaryCursor boundary;
        CraftingGraphNode consumer;
        AEKey first;
        boolean progressed;

        CraftingPlan expand() throws InterruptedException {
            if (boundary != null) {
                if (boundary.advance()) {
                    progressed |= boundary.added();
                    boundary = null;
                }
            } else if (demands != null && demands.hasNext()) {
                var entry = demands.next();
                var overrides = boundaryOverrides.computeIfAbsent(consumer, ignored -> KeyCounter.checked());
                var key = entry.getKey();
                long previous = overrides.get(key);
                progressed |= entry.getLongValue() > previous;
                overrides.set(key, Math.max(previous, entry.getLongValue()));
                boundary = new GraphBuilder(job).new BoundaryCursor(graph, consumer, key);
            } else if (changes.hasNext()) {
                var change = changes.next();
                consumer = change.getKey();
                if (first == null) first = consumer.getWhat();
                demands = change.getValue().iterator();
            } else {
                if (!progressed) {
                    job.stalledMaterial = first;
                    throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingLocalPlanningLimit,
                        job.output, Long.toString(productionAmount), Integer.toString(pass + 1));
                }
                changes = null;
                demands = null;
                first = null;
                job.recordLocalReplan();
                return retry();
            }
            return null;
        }

        Passes(CraftingGraph graph, long productionAmount, long started) {
            this.graph = graph;
            this.productionAmount = productionAmount;
            this.started = started;
        }

        CraftingPlan advance() throws InterruptedException {
            var previousMinimums = job.minimumPatternCrafts;
            job.minimumPatternCrafts = minimums;
            try {
                if (shortages != null) return shortages.advance();
                if (comparison != null) return comparison.advance();
                if (deficitScan != null) return deficitScan.advance();
                if (changes != null) return expand();
                if (round == null) {
                    if (!graph.advanceCompilation()) return null;
                    if (pass >= job.MAX_GRAPH_REPLANS)
                        throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingLocalPlanningLimit,
                            job.output, Long.toString(productionAmount), Integer.toString(pass));
                    if (pass > 0) {
                        resetAttemptState();
                        graph.resetForReuse();
                        graph.getRootNode().setDemandAmount(productionAmount);
                        job.graph = graph;
                    }
                    boundaryOverrides.forEach(CraftingGraphNode::setPlannedBoundaryDemands);
                    round = new Round(graph, productionAmount, started);
                    return null;
                }
                CraftingPlan plan;
                try {
                    plan = round.advance();
                    if (plan == null) return null;
                } catch (LocalBoundaryChanged changed) {
                    progressed = false;
                    changes = Object2ObjectMaps.fastIterator(changed.changes());
                    return null;
                }
                if (job.plansKnownToRun.contains(plan)) {
                    job.recordPerformanceCount("materialDeficitProofReused", 1);
                    return plan;
                }
                var deficits = job.timed("verify-material-deficits", () -> CraftingCpuReplay.materialDeficits(plan));
                if (deficits == null || deficits.isEmpty()) return plan;
                // A secondary output can cost more of the same material upstream than it returns.
                // Repeating a non-improving allocation can also grow several deficits at once.
                comparison = new Comparison(plan, deficits);
                return null;
            } finally {
                job.minimumPatternCrafts = previousMinimums;
            }
        }

        private DeficitScan deficitScan;
        private Comparison comparison;
        private CraftingPlan.Shortages shortages;

        private final class Comparison {
            final CraftingPlan current;
            final KeyCounter deficits;
            final Iterator<Object2LongMap.Entry<AEKey>> previous, missing;

            Comparison(CraftingPlan current, KeyCounter deficits) {
                this.current = current;
                this.deficits = deficits;
                previous = previousDeficits == null ? null : previousDeficits.iterator();
                missing = beforeIncrease == null ? null : beforeIncrease.missingEntries();
            }

            CraftingPlan advance() {
                if (previous != null && previous.hasNext()) {
                    var entry = previous.next();
                    if (deficits.get(entry.getKey()) >= entry.getLongValue()) return null;
                } else if (missing != null && missing.hasNext()) {
                    var entry = missing.next();
                    if (current.missingAmount(entry.getKey()) >= entry.getLongValue()) return null;
                } else if (beforeIncrease != null) return withMaterialDeficits(beforeIncrease, previousDeficits);
                comparison = null;
                beforeIncrease = current;
                previousDeficits = deficits;
                deficitScan = new DeficitScan(deficits);
                return null;
            }
        }

        private CraftingPlan withMaterialDeficits(CraftingPlan plan, KeyCounter deficits) {
            if (deficits.get(job.output) >= plan.finalOutput().amount())
                throw new CraftingCalculationFailure(PlayerMessages.CraftingNoNetOutput);
            shortages = plan.new Shortages(deficits, job);
            return null;
        }

        /** A nested alternative retains its own deficit, producer and input positions across VM slices. */
        private final class DeficitScan {
            final KeyCounter deficits;
            final Iterator<Object2LongMap.Entry<AEKey>> cursor;
            AEKey key;
            long amount, net;
            int node, slot;
            IPatternDetails pattern;
            boolean changed;

            DeficitScan(KeyCounter deficits) {
                this.deficits = deficits;
                cursor = deficits.iterator();
            }

            CraftingPlan advance() {
                if (key == null) {
                    if (!cursor.hasNext()) {
                        deficitScan = null;
                        return changed ? retry() : withMaterialDeficits(beforeIncrease, deficits);
                    }
                    var deficit = cursor.next();
                    key = deficit.getKey();
                    amount = deficit.getLongValue();
                    node = 0;
                } else if (pattern == null) {
                    var nodes = graph.getAllNodes();
                    if (node == nodes.size()) {
                        key = null;
                        return null;
                    }
                    var candidate = nodes.get(node++);
                    if (candidate.getWhat().equals(key) || candidate.isLocalUnit()
                        && !"alternative-producers".equals(candidate.getLocalReason())) return null;
                    pattern = candidate.getPattern();
                    if (pattern != null) {
                        net = job.getPatternOutputCount(pattern, key);
                        slot = 0;
                    }
                } else if (slot < pattern.getInputs().length) {
                    var input = pattern.getInputs()[slot++];
                    var options = input.possibleInputs();
                    if (options.length != 1) pattern = null;
                    else if (options[0].what().equals(key))
                        net = LongMath.saturatedSubtract(net, KeyAmounts.multiply(key, options[0].amount(), input.getMultiplier()));
                } else {
                    if (net > 0) {
                        long required = KeyAmounts.add(key, beforeIncrease.patternTimes().getLong(pattern), divideCeil(amount, net));
                        if (required > minimums.getLong(pattern)) {
                            minimums.put(pattern, required);
                            changed = true;
                            key = null;
                        }
                    }
                    pattern = null;
                }
                return null;
            }
        }

        private CraftingPlan retry() {
            pass++;
            round = null;
            return null;
        }
    }

    /** Execution state for one graph topology and one set of boundary demands. */
    private final class Round {
        final CraftingGraph graph;
        final long productionAmount, started;
        final CraftingGraphTopology topology;
        final List<CraftingGraphTopology.Component> components;
        final List<CraftingGraphNode> nodes;
        final ChildCraftingSimulationState inventory = new ChildCraftingSimulationState(job.networkInv);
        final CompiledCraftingGraph.Attempt indexed;
        DemandPropagation.Cursor propagation;
        GraphExecutor.Cursor execution;
        Int2ObjectOpenHashMap<long[]> componentRequests;
        final Object2ObjectLinkedOpenHashMap<CraftingGraphNode, KeyCounter> changedBoundaries = new Object2ObjectLinkedOpenHashMap<>();
        boolean hasLocalUnits, hasLocalComponents, discovered;
        int componentIndex, nodeIndex, resetIndex, round, metricsIndex, sccUnits;
        long stageStart;

        Round(CraftingGraph graph, long productionAmount, long started) {
            this.graph = graph;
            this.productionAmount = productionAmount;
            this.started = started;
            topology = graph.getTopology();
            components = topology.getComponents();
            nodes = graph.getAllNodes();
            job.recordPerformanceCount("graphNodes", graph.getNodeCount());
            job.recordPerformanceCount("graphEdges", graph.getEdgeCount());
            var compiled = graph.compiled();
            indexed = compiled == null ? null : compiled.newAttempt(job, inventory);
            if (indexed == null) beginPropagation();
            else stageStart = System.nanoTime();
        }

        void beginPropagation() {
            propagation = new DemandPropagation(job).start(graph, new ChildCraftingSimulationState(job.networkInv));
            stageStart = System.nanoTime();
        }

        CraftingPlan advance() throws InterruptedException {
            if (settlement != null) return settlement.advance();
            if (indexed != null) {
                if (indexed.prepared()) {
                    job.recordPerformanceStage("propagateDemand", System.nanoTime() - stageStart);
                    stageStart = System.nanoTime();
                    indexed.beginApply(graph, inventory);
                } else if (!indexed.completed()) {
                    indexed.advance();
                } else {
                    job.recordPerformanceStage("applyGraph", System.nanoTime() - stageStart);
                    job.recordPerformanceCount("compiledGraph", 1);
                    job.recordPerformanceCount("nativeUnits", nodes.size());
                    settlement = new Settlement(indexed.display());
                    return null;
                }
                return null;
            }
            if (propagation != null) {
                if (!propagation.advance()) {
                    job.recordPerformanceStage("propagateDemand", System.nanoTime() - stageStart);
                    propagation = null;
                }
            } else if (scan != null) {
                if (scan.advance()) scan = null;
            } else if (componentIndex < components.size()) {
                var part = components.get(componentIndex++);
                if (part.cyclic() && part.nodes().getFirst().getLocalComponentId() >= 0) scan = new Scan(part);
            } else if (nodeIndex < nodes.size()) {
                previewNode(nodeIndex++);
            } else if (!changedBoundaries.isEmpty()) {
                throw new LocalBoundaryChanged(changedBoundaries);
            } else if (discovered) {
                if (round == job.MAX_GRAPH_REPLANS - 1)
                    throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingLocalPlanningLimit,
                        job.output, Long.toString(productionAmount), Integer.toString(job.MAX_GRAPH_REPLANS));
                if (resetIndex < nodes.size()) {
                    nodes.get(resetIndex++).resetPlanningAmounts();
                } else {
                    round++;
                    discovered = false;
                    resetIndex = componentIndex = nodeIndex = 0;
                    graph.getRootNode().setDemandAmount(productionAmount);
                    beginPropagation();
                }
            } else if (metricsIndex < components.size()) {
                var component = components.get(metricsIndex++);
                if (component.cyclic()) {
                    sccUnits++;
                    var plan = graph.getSccPlan(component.id());
                    if (plan != null && plan.local()) job.attemptMetrics.recordLocalScc();
                    else job.attemptMetrics.recordNativeScc();
                }
            } else if (execution == null) {
                if (job.isPerformanceTrackingEnabled()) {
                    long localUnits = CollectionLoops.count(nodes, CraftingGraphNode::isLocalUnit);
                    job.recordPerformanceCount("localUnits", localUnits);
                    job.recordPerformanceCount("nativeUnits", nodes.size() - localUnits);
                }
                job.recordPerformanceCount("sccUnits", sccUnits);
                stageStart = System.nanoTime();
                execution = new GraphExecutor(job, graph).start(inventory);
            } else if (!execution.advance()) {
                var display = execution.seal();
                job.recordPerformanceStage("applyGraph", System.nanoTime() - stageStart);
                settlement = new Settlement(display);
            }
            return null;
        }

        Scan scan;
        CraftingCalculation.Preview<LocalPatternPlan> unit;

        /** Each preview indexes its incoming edges once, including when several members share a material. */
        final class Scan {
            final List<CraftingGraphNode> members;
            final ObjectOpenHashSet<AEKey> connected = new ObjectOpenHashSet<>();
            final int component;
            final long[] amounts;
            boolean changed;
            int member, edge, request;
            KeyCounter demands;
            Iterator<Object2LongMap.Entry<AEKey>> prior, entries;

            CraftingCalculation.Preview<LocalComponentPlan> preview;

            Scan(CraftingGraphTopology.Component part) {
                members = part.nodes();
                component = part.id();
                if (componentRequests == null) componentRequests = new Int2ObjectOpenHashMap<>();
                changed = !componentRequests.containsKey(component);
                amounts = componentRequests.computeIfAbsent(component, ignored -> new long[members.size()]);
            }

            Scan(CraftingGraphNode node, KeyCounter demands) {
                members = List.of(node);
                component = -1;
                amounts = null;
                this.demands = demands;
                var previous = node.getPlannedBoundaryDemands();
                if (previous != null) prior = previous.iterator();
            }

            boolean advance() throws InterruptedException {
                if (demands == null) {
                    if (request < members.size()) {
                        long amount = members.get(request).getDemandAmount();
                        changed |= amounts[request] != amount;
                        amounts[request++] = amount;
                    } else if (!changed) return true;
                    else try {
                        if (preview == null) preview = job.startComponent(members, job.networkInv);
                        var plan = preview.advance();
                        if (plan == null) return false;
                        graph.setLocalComponentPlan(component, plan);
                        demands = plan.boundaryDemands();
                        hasLocalComponents = discovered = true;
                    } catch (CraftBranchFailure failure) {
                        throw job.reported(failure);
                    }
                } else if (prior != null && prior.hasNext()) {
                    var entry = prior.next();
                    demands.set(entry.getKey(), Math.max(demands.get(entry.getKey()), entry.getLongValue()));
                } else if (member < members.size()) {
                    var inputs = members.get(member).getInputs();
                    if (edge < inputs.size()) connected.add(inputs.get(edge++).inputKey());
                    else {
                        edge = 0;
                        member++;
                    }
                } else if (entries == null) {
                    if (component < 0) members.getFirst().setPlannedBoundaryDemands(demands);
                    entries = demands.iterator();
                } else if (entries.hasNext()) {
                    var entry = entries.next();
                    if (!connected.contains(entry.getKey()))
                        changedBoundaries.computeIfAbsent(members.getFirst(), ignored -> KeyCounter.checked())
                            .set(entry.getKey(), entry.getLongValue());
                } else return true;
                return false;
            }
        }

        void previewNode(int i) throws InterruptedException {
            var node = nodes.get(i);
            if (!node.isLocalUnit() || node.getLocalComponentId() >= 0 || node.getProductionDemand() <= 0) return;
            if (topology.isCyclic(node)) {
                var scc = graph.getSccPlan(topology.getComponentId(node));
                if (scc != null && !scc.local()) return;
            }
            var old = graph.getLocalUnitPlan(node);
            if (old != null && old.requestedAmount() == node.getProductionDemand()) return;
            try {
                if (unit == null) unit = job.startUnit(node.getWhat(), node.getPatternCandidates(),
                    node.getProductionDemand(), job.networkInv);
                var discovery = unit.advance();
                if (discovery == null) {
                    nodeIndex = i;
                    return;
                }
                unit = null;
                scan = new Scan(node, discovery.boundaryDemands());
                graph.setLocalUnitPlan(node, discovery);
                hasLocalUnits = true;
                discovered = true;
            } catch (CraftBranchFailure failure) {
                throw job.reported(failure);
            }
        }

        Settlement settlement;

        /** Reconcile byproducts before the reserve VM can change the shortage ledger. */
        final class Settlement {
            final CraftingGraphDisplaySnapshot.Builder display;
            CompiledCraftingGraph.Attempt.CountCursor counts =
                indexed == null ? null : indexed.new CountCursor(inventory.getCrafts());
            FrozenPatternCounts.Builder verified = indexed == null ? null : new FrozenPatternCounts.Builder(inventory.getCrafts().size());
            CraftingPlan.Freeze freeze;
            boolean exact;
            IPatternDetails.IInput[] inputs;
            int slot;
            InputMatching.Declarations declarations;
            final Iterator<Object2LongMap.Entry<AEKey>> missing = job.missing.iterator();
            Iterator<Object2LongMap.Entry<IPatternDetails>> crafts;
            ReferenceOpenHashSet<Object> assemblerInputs;
            Object2LongMap.Entry<AEKey> pending;
            CraftingCalculation.Reserve reserve;
            CraftingPlan plan;
            Iterator<IPatternDetails> checks;

            Settlement(CraftingGraphDisplaySnapshot.Builder display) { this.display = display; }

            CraftingPlan advance() throws InterruptedException {
                if (counts != null && !exact) {
                    if (!counts.advance(verified)) return null;
                    exact = counts.valid();
                    if (!exact) {
                        verified = null;
                        counts = null;
                    }
                    return null;
                }
                if (freeze != null) {
                    plan = freeze.advance(inventory, job, productionAmount, display);
                    if (plan == null) return null;
                    freeze = null;
                    if (exact) plan.recordIndexedOutputAmounts(counts);
                    if (topology.isCondensed() || hasLocalUnits || hasLocalComponents) return plan;
                    if (exact) {
                        job.plansKnownToRun.add(plan);
                        return plan;
                    }
                    checks = plan.patternTimes().keySet().iterator();
                    return null;
                }
                if (plan != null) {
                    if (checks.hasNext()) {
                        var pattern = checks.next();
                        if (pattern.getOutputs().size() != 1 || pattern instanceof IAssemblerPattern assembler
                            && !job.assemblerSimulation(assembler).hasFixedResultWithoutRemainders()) return plan;
                        return null;
                    }
                    job.plansKnownToRun.add(plan);
                    return plan;
                }
                if (declarations != null && declarations.hasNext()) {
                    var possible = declarations.advance();
                    if (possible != null) assemblerInputs.add(possible.what().getPrimaryKey());
                    return null;
                }
                if (inputs != null && slot < inputs.length) {
                    declarations = new InputMatching.Declarations(inputs[slot++]);
                    return null;
                }
                if (crafts != null && crafts.hasNext()) {
                    var pattern = crafts.next().getKey();
                    if (pattern instanceof IAssemblerPattern) {
                        inputs = pattern.getInputs();
                        slot = 0;
                    }
                    return null;
                }
                if (pending != null) {
                    var key = pending.getKey();
                    if (!assemblerInputs.contains(key.getPrimaryKey())) {
                        long supplied = inventory.extract(key, pending.getLongValue(), Actionable.MODULATE);
                        if (supplied > 0) pending.setValue(pending.getLongValue() - supplied);
                    }
                    pending = null;
                    return null;
                }
                if (!exact && reserve == null && missing.hasNext()) {
                    var entry = missing.next();
                    if (entry.getLongValue() <= 0 || entry.getKey().equals(job.output)
                        || job.recursiveMissingSeeds.get(entry.getKey()) > 0) return null;
                    pending = entry;
                    if (assemblerInputs == null) {
                        assemblerInputs = new ReferenceOpenHashSet<>();
                        crafts = Object2LongMaps.fastIterator(inventory.getCrafts());
                    }
                    return null;
                }
                if (reserve == null) {
                    job.missing.removeZeros();
                    if (!exact) reserve = job.new Reserve(inventory);
                }
                if (!exact) {
                    if (!reserve.advance()) return null;
                    job.clearResolvedRecursiveMissingItems(inventory);
                    job.addRecursiveMissingSeedsToPlan();
                }
                inventory.addBytes((double) graph.getNodeCount() * 8);
                job.attemptMetrics.recordGraphCalculation(System.nanoTime() - started);
                freeze = new CraftingPlan.Freeze(inventory, job, verified);
                return null;
            }
        }
    }
}
