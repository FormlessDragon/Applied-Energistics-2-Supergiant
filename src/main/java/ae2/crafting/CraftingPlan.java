/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2021, TeamAppliedEnergistics, All rights reserved.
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

import ae2.crafting.display.TreeMachineSession;
import ae2.crafting.inv.CraftingSimulationState;
import ae2.crafting.planning.FrozenPatternCounts;

import ae2.crafting.display.CraftingPlanDisplaySource;
import ae2.crafting.display.DisplayRecipes;
import java.util.Iterator;
import ae2.crafting.provider.TemporaryProviderCarrier;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.graph.CompiledCraftingGraph;
import ae2.crafting.graph.CraftingGraphDisplaySnapshot;
import ae2.integration.data.LiteCraftTreeNode;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

public final class CraftingPlan implements ICraftingPlan, TemporaryProviderCarrier, CraftingPlanDisplaySource {
    final CraftingRequests.Receipt receipt;
    @Override public boolean followsRoute() { return receipt == null || receipt.followsRoute(); }

    static List<GenericStack> deliveries(ICraftingPlan plan) {
        if (plan instanceof CraftingPlan single) {
            if (single.receipt != null) return single.receipt.targets();
            if (!single.draft.deliveries.isEmpty()) return single.draft.deliveries;
        }
        return List.of(plan.finalOutput());
    }

    void prepareDeliveries(List<GenericStack> targets) { writable().deliveries = List.copyOf(targets); }

    private final GenericStack finalOutput;
    private final long bytes;
    private final boolean simulation;
    private final boolean multiplePaths;
    private final KeyCounter usedItems;
    private final KeyCounter emittedItems;
    private final KeyCounter missingItems;
    private final long intermediateFinalOutputAmount;
    private final Object2LongMap<IPatternDetails> patternTimes;
    private final List<ICraftingProvider> temporaryProviders;
    private final @Nullable CraftingGraphDisplaySnapshot.Builder sealedGraph;
    private final Map<AEKey, CraftBranchFailure> failures;
    private final CraftingAttemptMetrics attemptMetrics;
    private volatile @Nullable CraftingPlanDisplay display;
    private final ReplayDraft draft;
    private final ReplayProof proof;

    /** Replay can change while a candidate is repaired. Published plans only retain the sealed evidence. */
    private static final class ReplayDraft {
        CraftingGraphDisplaySnapshot.Builder graph;
        CraftingCalculation calculation;
        List<GenericStack> deliveries = List.of();
        Map<IPatternDetails, KeyCounter> inputs = Map.of();
        Map<IPatternDetails, KeyCounter> remainders = Map.of();
        KeyCounter required;
        KeyCounter reserves;
        List<CraftingDispatchOrder.Batch> order = List.of();
        CompiledCraftingGraph.OutputCheck indexed;
    }

    private record ReplayProof(Map<IPatternDetails, KeyCounter> inputs, Map<IPatternDetails, KeyCounter> remainders,
                               KeyCounter required, KeyCounter reserves, List<CraftingDispatchOrder.Batch> order,
                               boolean verified) {}

    private ReplayDraft writable() {
        if (draft == null) throw new IllegalStateException("Published crafting plan");
        return draft;
    }

    private static Map<IPatternDetails, KeyCounter> allocations(Map<IPatternDetails, KeyCounter> source) {
        if (source.isEmpty()) return Map.of();
        var result = new java.util.IdentityHashMap<IPatternDetails, KeyCounter>();
        source.forEach((pattern, counts) -> result.put(pattern, counts.copyPositive()));
        return Collections.unmodifiableMap(result);
    }

    /** All publication buffers are private until the graph, failure reasons and display recipes are sealed. */
    final class Publication {
        final ReplayDraft evidence = writable();
        final CraftingRequests.Receipt receipt;
        final Map<IPatternDetails, KeyCounter> inputs = new java.util.IdentityHashMap<>();
        final Map<IPatternDetails, KeyCounter> remainders = new java.util.IdentityHashMap<>();
        final Map<AEKey, CraftBranchFailure> reasons = new java.util.HashMap<>();
        final Iterator<Object2LongMap.Entry<AEKey>> keys = missingEntries();
        final KeyCounter required = evidence.required == null ? null : KeyCounter.saturating();
        final KeyCounter reserves = KeyCounter.saturating();
        Iterator<Map.Entry<IPatternDetails, KeyCounter>> allocations = evidence.inputs.entrySet().iterator();
        Iterator<Object2LongMap.Entry<AEKey>> entries;
        KeyCounter destination;
        int section;
        DisplayRecipes.Capture capture;
        DisplayRecipes recipes;
        final OutputVerification verification = new OutputVerification();
        boolean verified;
        boolean published;

        Publication(CraftingRequests.Receipt receipt) { this.receipt = receipt; }

        CraftingPlan advance() {
            if (published) throw new IllegalStateException("Plan already published");
            if (entries != null && entries.hasNext()) {
                var entry = entries.next();
                if (entry.getLongValue() > 0) destination.set(entry.getKey(), entry.getLongValue());
            } else if (section < 2 && allocations.hasNext()) {
                var entry = allocations.next();
                destination = KeyCounter.saturating();
                (section == 0 ? inputs : remainders).put(entry.getKey(), destination);
                entries = entry.getValue().iterator();
            } else if (section < 3) {
                switch (section++) {
                    case 0 -> allocations = evidence.remainders.entrySet().iterator();
                    case 1 -> {
                        destination = required;
                        if (required != null) entries = evidence.required.iterator();
                    }
                    case 2 -> {
                        destination = reserves;
                        entries = evidence.reserves.iterator();
                    }
                }
            } else if (keys.hasNext()) {
                var key = keys.next().getKey();
                var reason = unavailableReason(key);
                if (reason != null) reasons.put(key, reason);
            } else if (recipes == null) {
                if (capture == null) {
                    var result = verification.advance();
                    if (result == null) return null;
                    if (!result && evidence.indexed != null)
                        throw new IllegalStateException("Indexed outputs changed before publication");
                    verified = result;
                    if (verified && inputs.isEmpty() && remainders.isEmpty()) {
                        recipes = DisplayRecipes.indexed(evidence.indexed.program(), patternTimes);
                    } else capture = new DisplayRecipes.Capture(patternTimes, inputs);
                } else recipes = capture.advance();
            }
            else {
                published = true;
                return new CraftingPlan(CraftingPlan.this, this);
            }
            return null;
        }
    }

    private CraftingPlan(CraftingPlan source, Publication sealed) {
        receipt = sealed.receipt;
        draft = null;
        proof = new ReplayProof(Collections.unmodifiableMap(sealed.inputs), Collections.unmodifiableMap(sealed.remainders),
            sealed.required, sealed.reserves, sealed.evidence.order, sealed.verified);
        finalOutput = source.finalOutput;
        bytes = source.bytes;
        simulation = source.simulation;
        multiplePaths = source.multiplePaths;
        usedItems = source.usedItems;
        emittedItems = source.emittedItems;
        missingItems = source.missingItems;
        intermediateFinalOutputAmount = source.intermediateFinalOutputAmount;
        patternTimes = source.patternTimes;
        temporaryProviders = source.temporaryProviders;
        sealedGraph = sealed.evidence.graph;
        attemptMetrics = source.attemptMetrics;
        failures = Collections.unmodifiableMap(sealed.reasons);
        display = new CraftingPlanDisplay(finalOutput, patternTimes, usedItems, emittedItems, missingItems,
            null, attemptMetrics, sealed.recipes, proof.remainders);
    }

    /** Only sealed evidence is shared. Each request owns its submission, metrics and GUI future. */
    CraftingPlan(CraftingPlan source, CraftingRequests.Receipt receipt) {
        if (source.proof == null || source.simulation) throw new IllegalArgumentException("Unverified plan");
        this.receipt = receipt;
        draft = null;
        proof = source.proof;
        finalOutput = source.finalOutput;
        bytes = source.bytes;
        simulation = false;
        multiplePaths = source.multiplePaths;
        usedItems = source.usedItems;
        emittedItems = source.emittedItems;
        missingItems = source.missingItems;
        intermediateFinalOutputAmount = source.intermediateFinalOutputAmount;
        patternTimes = source.patternTimes;
        temporaryProviders = source.temporaryProviders;
        sealedGraph = source.sealedGraph;
        attemptMetrics = new CraftingAttemptMetrics();
        failures = source.failures;
        display = source.display.fresh(attemptMetrics);
    }

    @Nullable CraftBranchFailure unavailableReason(AEKey what) {
        if (draft == null) return failures.get(what);
        return draft.calculation == null || missingItems.get(what) == 0 ? null : draft.calculation.unavailableReason(what);
    }

    public CraftingPlan(GenericStack finalOutput, long bytes, boolean simulation, boolean multiplePaths,
                        KeyCounter usedItems, KeyCounter emittedItems, KeyCounter missingItems,
                        long intermediateFinalOutputAmount, Object2LongMap<IPatternDetails> patternTimes,
                        List<ICraftingProvider> temporaryProviders,
                        @Nullable CraftingGraphDisplaySnapshot.Builder graphDisplayBuilder,
                        CraftingAttemptMetrics attemptMetrics,
                        @Nullable CraftingCalculation calculation) {
        this(finalOutput, bytes, simulation, multiplePaths,
            new Materials(usedItems.copyPositive(), emittedItems.copyPositive(), missingItems.copyPositive()),
            intermediateFinalOutputAmount, patternTimes, temporaryProviders, graphDisplayBuilder, attemptMetrics, calculation);
    }

    private record Materials(KeyCounter used, KeyCounter emitted, KeyCounter missing) {
        Materials() { this(KeyCounter.saturating(), KeyCounter.saturating(), KeyCounter.saturating()); }
    }

    private CraftingPlan(GenericStack finalOutput, long bytes, boolean simulation, boolean multiplePaths,
                        Materials materials, long intermediateFinalOutputAmount, Object2LongMap<IPatternDetails> patternTimes,
                        List<ICraftingProvider> temporaryProviders, CraftingGraphDisplaySnapshot.Builder graphDisplayBuilder,
                        CraftingAttemptMetrics attemptMetrics, CraftingCalculation calculation) {
        this.finalOutput = finalOutput;
        this.bytes = bytes;
        this.simulation = simulation || !materials.missing.isEmpty();
        this.multiplePaths = multiplePaths;
        this.usedItems = materials.used;
        this.emittedItems = materials.emitted;
        this.missingItems = materials.missing;
        this.intermediateFinalOutputAmount = intermediateFinalOutputAmount;
        this.patternTimes = FrozenPatternCounts.copyOf(patternTimes);
        this.temporaryProviders = List.copyOf(temporaryProviders);
        sealedGraph = null;
        this.attemptMetrics = attemptMetrics;
        failures = Map.of();
        receipt = null;
        proof = null;
        draft = new ReplayDraft();
        draft.calculation = calculation;
        draft.graph = graphDisplayBuilder;
        draft.reserves = calculation == null ? KeyCounter.checked() : calculation.recursiveReserveTargets();
    }

    /** A draft cannot escape until all three counters and all recipe counts have been detached. */
    static final class Freeze {
        final Materials materials = new Materials();
        final Iterator<KeyCounter> sources;
        final Iterator<KeyCounter> targets = List.of(materials.used, materials.emitted, materials.missing).iterator();
        final Iterator<Object2LongMap.Entry<IPatternDetails>> patterns;
        final FrozenPatternCounts.Builder counts;
        Iterator<Object2LongMap.Entry<AEKey>> entries;
        KeyCounter target;

        final Object2LongMap<IPatternDetails> verified;

        Freeze(CraftingSimulationState state, CraftingCalculation job, Object2LongMap<IPatternDetails> verified) {
            this.verified = verified;
            sources = List.of(state.getExtractedItems(), state.getEmittedItems(), job.getMissingItems()).iterator();
            patterns = verified != null ? Collections.emptyIterator() : Object2LongMaps.fastIterator(state.getCrafts());
            counts = verified != null ? null : new FrozenPatternCounts.Builder(state.getCrafts().size());
        }

        CraftingPlan advance(CraftingSimulationState state, CraftingCalculation job, long amount,
                             CraftingGraphDisplaySnapshot.Builder display) {
            if (patterns.hasNext()) {
                var entry = patterns.next();
                counts.put(entry.getKey(), entry.getLongValue());
            } else if (entries != null && entries.hasNext()) {
                var entry = entries.next();
                if (entry.getLongValue() > 0) target.set(entry.getKey(), entry.getLongValue());
            } else if (sources.hasNext()) {
                entries = sources.next().iterator();
                target = targets.next();
            } else {
                return new CraftingPlan(new GenericStack(job.getOutput(), amount), (long) Math.ceil(state.getBytes()),
                    job.isSimulation(), job.hasMultiplePaths(), materials, job.getIntermediateFinalOutputAmount(),
                    verified != null ? verified : counts.freeze(), job.getTemporaryProviders(), display, job.getAttemptMetrics(), job);
            }
            return null;
        }
    }

    void recordRequiredItems(KeyCounter required) {
        writable().required = required;
    }

    void recordIndexedOutputAmounts(CompiledCraftingGraph.OutputCheck proof) {
        writable().indexed = proof;
    }

    /** Only an unrevised draft retains the checked count binding. Publication validates live outputs. */
    boolean hasBoundCounts() { return draft != null && draft.indexed != null; }

    final class OutputVerification {
        private final CompiledCraftingGraph.OutputCheck.Cursor cursor =
            proof == null && draft.indexed != null ? draft.indexed.new Cursor() : null;

        Boolean advance() {
            if (cursor != null) return cursor.advance();
            return proof != null && proof.verified;
        }
    }

    boolean hasVerifiedOutputAmounts() {
        if (proof != null) return proof.verified;
        var verification = new OutputVerification();
        Boolean result;
        do result = verification.advance(); while (result == null);
        return result;
    }

    void recordDispatchOrder(List<CraftingDispatchOrder.Batch> order) {
        writable().order = List.copyOf(order);
    }

    // Only the bounded execution-proof cache supplies this immutable, array-owning view.
    void recordCachedDispatchOrder(CraftingExecutionCache.EncodedOrder order) {
        writable().order = order;
    }

    public List<CraftingDispatchOrder.Batch> dispatchOrder() {
        return proof != null ? proof.order : draft.order;
    }

    void recordRemainderAllocations(Map<IPatternDetails, KeyCounter> allocations) {
        writable().remainders = allocations;
    }

    Map<IPatternDetails, KeyCounter> remainderAllocations() {
        return proof != null ? allocations(proof.remainders) : Collections.unmodifiableMap(draft.remainders);
    }

    void recordInputAllocations(Map<IPatternDetails, KeyCounter> allocations) {
        writable().inputs = allocations;
    }

    Map<IPatternDetails, KeyCounter> inputAllocations() {
        return proof != null ? allocations(proof.inputs) : draft.inputs;
    }

    @Nullable KeyCounter requiredItems() {
        return proof == null ? draft.required : proof.required == null ? null : proof.required.copyPositive();
    }

    KeyCounter recursiveReserveTargets() {
        return proof != null ? proof.reserves.copyPositive() : draft.reserves;
    }

    /** Unchanged counters are immutable inside a plan and can be shared by subsequent revisions. */
    final class Revision {
        private final CraftingCalculation calculation;
        private final Object2LongMap<IPatternDetails> counts;
        private final Iterator<Object2LongMap.Entry<IPatternDetails>> patterns;
        private final KeyCounter[] sources;
        private final KeyCounter[] targets;
        private int counter, slot;
        private Iterator<Object2LongMap.Entry<AEKey>> entries;
        private IPatternDetails.IInput[] inputs;
        private Iterator<GenericStack> outputs;
        private boolean unchanged;
        private double additionalBytes;
        private long times, added, crafted;

        Revision(KeyCounter used, KeyCounter emitted, KeyCounter missing,
                 Object2LongMap<IPatternDetails> frozen, CraftingCalculation calculation) {
            this.calculation = calculation;
            counts = FrozenPatternCounts.copyOf(frozen);
            unchanged = counts.size() == patternTimes.size();
            patterns = counts == patternTimes ? Collections.emptyIterator() : Object2LongMaps.fastIterator(counts);
            sources = new KeyCounter[]{used, emitted, missing};
            targets = new KeyCounter[]{usedItems, emittedItems, missingItems};
        }

        CraftingPlan advance() {
            if (entries != null && entries.hasNext()) {
                var entry = entries.next();
                if (entry.getLongValue() > 0) targets[counter - 1].set(entry.getKey(), entry.getLongValue());
            } else if (counter < sources.length) {
                if (sources[counter] != null) {
                    entries = sources[counter].iterator();
                    targets[counter] = KeyCounter.saturating();
                }
                counter++;
            } else if (inputs != null && slot < inputs.length) {
                var input = inputs[slot++];
                var options = input.possibleInputs();
                if (options.length > 0) {
                    var first = options[0];
                    additionalBytes += (double) added * first.amount() * input.getMultiplier()
                        / first.what().getType().getAmountPerByte() * 8;
                }
            } else if (outputs != null && outputs.hasNext()) {
                var output = outputs.next();
                if (finalOutput.what().matches(output)) crafted = KeyAmounts.add(finalOutput.what(), crafted,
                    KeyAmounts.multiply(finalOutput.what(), times, output.amount()));
            } else if (patterns.hasNext()) {
                var entry = patterns.next();
                var pattern = entry.getKey();
                times = entry.getLongValue();
                added = times - patternTimes.getLong(pattern);
                unchanged &= added == 0 && (times != 0 || patternTimes.containsKey(pattern));
                if (added > 0) {
                    additionalBytes += added;
                    inputs = pattern.getInputs();
                    slot = 0;
                }
                outputs = pattern.getOutputs().iterator();
            } else {
                long repairedBytes = LongMath.saturatedAdd(bytes, (long) Math.ceil(additionalBytes));
                long intermediate = unchanged ? intermediateFinalOutputAmount : Math.max(0, crafted - finalOutput.amount());
                var result = new CraftingPlan(finalOutput, repairedBytes, false, multiplePaths,
                    new Materials(targets[0], targets[1], targets[2]), intermediate, unchanged ? patternTimes : counts,
                    temporaryProviders, writable().graph, attemptMetrics, calculation);
                result.draft.reserves = recursiveReserveTargets();
                if (unchanged) {
                    result.draft.inputs = inputAllocations();
                    result.draft.remainders = remainderAllocations();
                }
                return result;
            }
            return null;
        }
    }

    /** A shortage adjustment builds a private ledger without altering a previously verified plan. */
    final class Shortages {
        private final Iterator<Object2LongMap.Entry<AEKey>> original = missingEntries();
        private final Iterator<Object2LongMap.Entry<AEKey>> additions;
        private final KeyCounter missing = KeyCounter.checked();
        private final AEKey replaced;
        private final CraftingCalculation calculation;
        private Revision revision;

        Shortages(KeyCounter extra, CraftingCalculation calculation) {
            additions = extra.iterator();
            replaced = null;
            this.calculation = calculation;
        }

        Shortages(AEKey key, long amount, CraftingCalculation calculation) {
            additions = Collections.emptyIterator();
            replaced = key;
            if (amount > 0) missing.add(key, amount);
            this.calculation = calculation;
        }

        CraftingPlan advance() {
            if (revision != null) return revision.advance();
            if (original.hasNext()) {
                var entry = original.next();
                if (!entry.getKey().equals(replaced)) missing.add(entry.getKey(), entry.getLongValue());
            } else if (additions.hasNext()) {
                var entry = additions.next();
                missing.add(entry.getKey(), entry.getLongValue());
            } else revision = new Revision(null, null, missing, patternTimes, calculation);
            return null;
        }
    }

    Iterator<Object2LongMap.Entry<AEKey>> usedEntries() { return usedItems.iterator(); }
    Iterator<Object2LongMap.Entry<AEKey>> emittedEntries() { return emittedItems.iterator(); }
    Iterator<Object2LongMap.Entry<AEKey>> missingEntries() { return missingItems.iterator(); }

    public GenericStack finalOutput() {
        return finalOutput;
    }

    public long bytes() {
        return bytes;
    }

    public boolean simulation() {
        return simulation;
    }

    public boolean multiplePaths() {
        return multiplePaths;
    }

    /** Planning cursors read individual balances without exposing the plan's mutable counters. */
    long usedAmount(AEKey key) { return usedItems.get(key); }
    long missingAmount(AEKey key) { return missingItems.get(key); }
    long emittedAmount(AEKey key) { return emittedItems.get(key); }
    boolean hasMissing() { return !missingItems.isEmpty(); }

    public KeyCounter usedItems() {
        return usedItems.copyPositive();
    }

    public KeyCounter emittedItems() {
        return emittedItems.copyPositive();
    }

    public KeyCounter missingItems() {
        return missingItems.copyPositive();
    }

    public long intermediateFinalOutputAmount() {
        return intermediateFinalOutputAmount;
    }

    public Object2LongMap<IPatternDetails> patternTimes() {
        return patternTimes;
    }


    @Override
    public List<ICraftingProvider> temporaryProviders() {
        return temporaryProviders;
    }

    boolean hasGraph() {
        return draft == null ? sealedGraph != null : draft.graph != null;
    }

    public @Nullable CraftingGraphDisplaySnapshot graphSnapshot() {
        var graph = draft == null ? sealedGraph : draft.graph;
        return graph == null ? null : graph.build();
    }

    public CraftingAttemptMetrics.Snapshot attemptMetrics() {
        return attemptMetrics.snapshot();
    }

    @Override
    public CompletableFuture<LiteCraftTreeNode> requestDisplayTree(TreeMachineSession session) {
        var display = this.display;
        if (display == null) {
            synchronized (this) {
                display = this.display;
                if (display == null) {
                    this.display = display = new CraftingPlanDisplay(finalOutput, patternTimes, usedItems, emittedItems, missingItems,
                        draft.graph, attemptMetrics, draft.calculation, inputAllocations(), remainderAllocations());
                }
            }
        }
        return display.requestTree(session);
    }
}
