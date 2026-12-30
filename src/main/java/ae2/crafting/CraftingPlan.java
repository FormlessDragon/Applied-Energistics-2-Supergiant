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

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.core.localization.PlayerMessages;
import ae2.crafting.graph.CompiledCraftingGraph;
import ae2.crafting.graph.CraftingGraphDisplaySnapshot;
import ae2.crafting.pattern.AECraftingPattern;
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
    private final GenericStack finalOutput;
    private final long bytes;
    private final boolean simulation;
    private final boolean multiplePaths;
    private final KeyCounter usedItems;
    private final KeyCounter emittedItems;
    private final KeyCounter missingItems;
    private final long intermediateFinalOutputAmount;
    private final Object2LongMap<IPatternDetails> patternTimes;
    private final @Nullable CraftingTreeNode tree;
    private final List<ICraftingProvider> temporaryProviders;
    private final @Nullable CraftingGraphDisplaySnapshot.Builder graphDisplayBuilder;
    private final @Nullable CraftingCalculation calculation;
    private final CraftingAttemptMetrics attemptMetrics;
    private volatile @Nullable CraftingPlanDisplay display;
    // Written by the calculation's successful CPU replay before publishing the plan, then read only by its display.
    private Map<IPatternDetails, KeyCounter> inputAllocations = Map.of();
    private Map<IPatternDetails, KeyCounter> remainderAllocations = Map.of();
    Map<IPatternDetails, CraftingGridPlan> gridPlans = Map.of();
    private @Nullable KeyCounter requiredItems;
    private KeyCounter recursiveReserveTargets;
    private List<CraftingDispatchOrder.Batch> dispatchOrder = List.of();
    private @Nullable CompiledCraftingGraph.Attempt indexedOutputAmounts;

    @Nullable CraftBranchFailure unavailableReason(AEKey what) {
        return calculation == null || missingItems.get(what) == 0 ? null : calculation.unavailableReason(what);
    }

    @Override
    public @Nullable PlayerMessages missingReason(AEKey what) {
        var failure = unavailableReason(what);
        if (failure != null) {
            return failure.hasExplicitMessageKey() ? failure.getLocalizedMessageKey() : failure.getDiagnosticReason();
        }
        if (calculation != null && finalOutput.what().equals(what) && missingItems.get(what) > 0
            && calculation.requestedOutputHadNoPattern()) return PlayerMessages.CraftingNoPatternCandidates;
        return null;
    }

    public CraftingPlan(GenericStack finalOutput, long bytes, boolean simulation, boolean multiplePaths,
                        KeyCounter usedItems, KeyCounter emittedItems, KeyCounter missingItems,
                        long intermediateFinalOutputAmount, Object2LongMap<IPatternDetails> patternTimes,
                        @Nullable CraftingTreeNode tree, List<ICraftingProvider> temporaryProviders,
                        @Nullable CraftingGraphDisplaySnapshot.Builder graphDisplayBuilder,
                        CraftingAttemptMetrics attemptMetrics,
                        @Nullable CraftingCalculation calculation) {
        this.finalOutput = finalOutput;
        this.bytes = bytes;
        this.simulation = simulation || !missingItems.isEmpty();
        this.multiplePaths = multiplePaths;
        this.usedItems = usedItems;
        this.emittedItems = emittedItems;
        this.missingItems = missingItems;
        this.intermediateFinalOutputAmount = intermediateFinalOutputAmount;
        this.patternTimes = patternTimes;
        this.tree = tree;
        this.temporaryProviders = temporaryProviders;
        this.graphDisplayBuilder = graphDisplayBuilder;
        this.attemptMetrics = attemptMetrics;
        this.calculation = calculation;
        this.recursiveReserveTargets = calculation == null ? KeyCounter.checked() : calculation.recursiveReserveTargets();
    }

    /**
     * How much of the final output the crafts make. What they make beyond the request first returns to the CPU, for
     * the crafts that take it.
     */
    private static long getFinalOutputCrafted(AEKey finalOutput, Object2LongMap<IPatternDetails> patternTimes) {
        long crafted = 0;
        for (var entryIterator = Object2LongMaps.fastIterator(patternTimes); entryIterator.hasNext(); ) {
            var entry = entryIterator.next();
            for (var output : entry.getKey().getOutputs()) {
                if (finalOutput.matches(output)) {
                    crafted = KeyAmounts.add(finalOutput, crafted,
                        KeyAmounts.multiply(finalOutput, entry.getLongValue(), output.amount()));
                }
            }
        }
        return crafted;
    }

    void recordRequiredItems(KeyCounter required) {
        this.requiredItems = required;
    }

    void recordIndexedOutputAmounts(CompiledCraftingGraph.Attempt attempt) {
        this.indexedOutputAmounts = attempt;
    }

    boolean hasVerifiedOutputAmounts() {
        return indexedOutputAmounts != null && indexedOutputAmounts.verifiesOutputAmounts(patternTimes);
    }

    void recordDispatchOrder(List<CraftingDispatchOrder.Batch> order) {
        this.dispatchOrder = List.copyOf(order);
    }

    // Only the bounded execution-proof cache supplies this immutable, array-owning view.
    void recordCachedDispatchOrder(CraftingExecutionCache.EncodedOrder order) {
        this.dispatchOrder = order;
    }

    public List<CraftingDispatchOrder.Batch> dispatchOrder() {
        return this.dispatchOrder;
    }

    void recordRemainderAllocations(Map<IPatternDetails, KeyCounter> allocations) {
        this.remainderAllocations = allocations;
    }

    Map<IPatternDetails, KeyCounter> remainderAllocations() {
        return Collections.unmodifiableMap(this.remainderAllocations);
    }

    void recordInputAllocations(Map<IPatternDetails, KeyCounter> allocations) {
        this.inputAllocations = allocations;
    }

    Map<IPatternDetails, KeyCounter> inputAllocations() {
        return this.inputAllocations;
    }

    @Nullable CraftingGridPlan gridPlan(IPatternDetails pattern) {
        var trace = gridPlans.get(pattern);
        if (trace != null) return trace;
        // A graph proof or encoded-only replay has no exceptional input allocation. Other
        // jobs can still put many unrelated variants in the CPU by the time it dispatches.
        if (calculation != null && pattern instanceof AECraftingPattern nativePattern
            && nativePattern.canSubstitute() && !inputAllocations.containsKey(pattern)
            && CraftingAssemblerSimulation.singleSlots(nativePattern)) {
            return CraftingGridPlan.encoded(nativePattern, patternTimes.getLong(pattern));
        }
        return null;
    }

    @Nullable KeyCounter requiredItems() {
        return this.requiredItems;
    }

    KeyCounter recursiveReserveTargets() {
        return this.recursiveReserveTargets;
    }

    /**
     * The same plan with repaired contents. Display materialization uses these final counts, not the discovery tree.
     */
    CraftingPlan withContents(KeyCounter usedItems, KeyCounter emittedItems, KeyCounter missingItems,
                              Object2LongMap<IPatternDetails> patternTimes, CraftingCalculation calculation) {
        // Additional crafts also need storage; retain the original bound when a repair only reduces crafts.
        double additionalBytes = 0;
        for (var entryIterator = Object2LongMaps.fastIterator(patternTimes); entryIterator.hasNext(); ) {
            var entry = entryIterator.next();
            long added = entry.getLongValue() - this.patternTimes.getLong(entry.getKey());
            if (added <= 0) continue;
            additionalBytes += added;
            for (var input : entry.getKey().getInputs()) {
                if (input.possibleInputs().length == 0) continue;
                var first = input.possibleInputs()[0];
                additionalBytes += (double) added * first.amount() * input.getMultiplier()
                    / first.what().getType().getAmountPerByte() * 8;
            }
        }
        long repairedBytes = LongMath.saturatedAdd(bytes, (long) Math.ceil(additionalBytes));
        long intermediate = patternTimes.equals(this.patternTimes) ? this.intermediateFinalOutputAmount
            : Math.max(0, getFinalOutputCrafted(finalOutput.what(), patternTimes) - finalOutput.amount());
        var result = new CraftingPlan(finalOutput, repairedBytes, !missingItems.isEmpty(), multiplePaths, usedItems, emittedItems, missingItems,
            intermediate, patternTimes, tree, temporaryProviders, graphDisplayBuilder, attemptMetrics,
            calculation);
        // Later alternative attempts may have different cycle reserves. Keep the policy of this plan's attempt.
        result.recursiveReserveTargets = this.recursiveReserveTargets;
        if (patternTimes.equals(this.patternTimes)) {
            result.inputAllocations = this.inputAllocations;
            result.remainderAllocations = this.remainderAllocations;
            result.gridPlans = this.gridPlans;
        }
        return result;
    }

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

    public KeyCounter usedItems() {
        return usedItems;
    }

    public KeyCounter emittedItems() {
        return emittedItems;
    }

    public KeyCounter missingItems() {
        return missingItems;
    }

    public long intermediateFinalOutputAmount() {
        return intermediateFinalOutputAmount;
    }

    public Object2LongMap<IPatternDetails> patternTimes() {
        return patternTimes;
    }

    public @Nullable CraftingTreeNode tree() {
        return tree;
    }

    @Override
    public List<ICraftingProvider> temporaryProviders() {
        return temporaryProviders;
    }

    public @Nullable CraftingGraphDisplaySnapshot.Builder graphDisplayBuilder() {
        return graphDisplayBuilder;
    }

    public CraftingAttemptMetrics.Snapshot attemptMetrics() {
        return attemptMetrics.snapshot();
    }

    @Override
    public CompletableFuture<LiteCraftTreeNode> requestDisplayTree() {
        var display = this.display;
        if (display == null) {
            synchronized (this) {
                display = this.display;
                if (display == null) {
                    this.display = display = new CraftingPlanDisplay(finalOutput, patternTimes, usedItems, emittedItems, missingItems,
                        tree, graphDisplayBuilder, attemptMetrics, calculation, inputAllocations, remainderAllocations);
                }
            }
        }
        return display.requestTree();
    }
}
