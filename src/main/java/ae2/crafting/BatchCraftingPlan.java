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
import ae2.integration.data.LiteCraftTreeNode;
import ae2.integration.data.LiteCraftTreeProc;
import ae2.util.CollectionLoops;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * The CPU returns the real targets to the network when it pushes the placeholder. The confirmation keeps the
 * original quantity semantics when reopening a plan from the tree or requesting a fresh calculation.
 */
public final class BatchCraftingPlan implements ICraftingPlan, TemporaryProviderCarrier, CraftingPlanDisplaySource {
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
    private final List<GenericStack> batchTargets;
    private final BatchCraftingRequest.Mode mode;
    private final List<CraftingDispatchOrder.Batch> dispatchOrder;
    private final CraftingPlanDisplaySource display;
    private @Nullable Object2ObjectOpenHashMap<AEKey, PlayerMessages> missingReasons;
    Map<IPatternDetails, CraftingGridPlan> gridPlans = Map.of();

    private BatchCraftingPlan(GenericStack finalOutput, long bytes, boolean simulation, boolean multiplePaths,
                              KeyCounter usedItems, KeyCounter emittedItems, KeyCounter missingItems,
                              long intermediateFinalOutputAmount,
                              Object2LongMap<IPatternDetails> patternTimes,
                              List<ICraftingProvider> temporaryProviders, List<GenericStack> batchTargets,
                              BatchCraftingRequest.Mode mode, List<CraftingDispatchOrder.Batch> dispatchOrder,
                              CraftingPlanDisplaySource display) {
        this.finalOutput = finalOutput;
        this.bytes = bytes;
        this.simulation = simulation;
        this.multiplePaths = multiplePaths;
        this.usedItems = usedItems;
        this.emittedItems = emittedItems;
        this.missingItems = missingItems;
        this.intermediateFinalOutputAmount = intermediateFinalOutputAmount;
        this.patternTimes = patternTimes;
        this.temporaryProviders = temporaryProviders;
        this.batchTargets = batchTargets;
        this.mode = mode;
        this.dispatchOrder = dispatchOrder;
        this.display = display;
    }

    static BatchCraftingPlan fromJointPlan(CraftingPlan plan, IPatternDetails root, List<GenericStack> targets,
                                           TemporaryPseudoCraftingProvider provider, BatchCraftingRequest.Mode mode) {
        var placeholder = provider.pattern();
        var output = placeholder.getPrimaryOutput();
        if (plan.patternTimes().getLong(root) != 1) {
            throw new IllegalStateException("Batch plan must deliver its requested materials exactly once");
        }
        var tasks = new Object2LongLinkedOpenHashMap<IPatternDetails>(plan.patternTimes().size());
        long intermediate = 0;
        for (var it = Object2LongMaps.fastIterator(plan.patternTimes()); it.hasNext(); ) {
            var entry = it.next();
            var pattern = entry.getKey();
            long count = entry.getLongValue();
            if (pattern == root) {
                tasks.put(placeholder, count);
                continue;
            }
            tasks.put(pattern, count);
            // A real craft of the displayed output belongs to a dependency, never to the player's final delivery.
            var outputs = pattern.getOutputs();
            for (int i = 0, size = outputs.size(); i < size; i++) {
                var produced = outputs.get(i);
                if (output.what().matches(produced)) {
                    intermediate = KeyAmounts.add(output.what(), intermediate,
                        KeyAmounts.multiply(output.what(), count, produced.amount()));
                }
            }
        }

        var batch = new BatchCraftingPlan(output, plan.bytes(), plan.simulation(), plan.multiplePaths(),
            plan.usedItems(), plan.emittedItems(), plan.missingItems(), intermediate, tasks, List.of(provider), targets,
            mode, replaceRoot(plan.dispatchOrder(), root, placeholder),
            () -> plan.requestDisplayTree().thenApply(tree -> displayRoot(tree, root, placeholder)));
        batch.gridPlans = plan.gridPlans;
        batch.copyReasons(plan);
        CraftingCalculation.validateAmounts(batch);
        return batch;
    }

    private static List<CraftingDispatchOrder.Batch> replaceRoot(List<CraftingDispatchOrder.Batch> order,
                                                                 IPatternDetails root, IPatternDetails placeholder) {
        if (order.isEmpty()) return List.of();
        var result = new ObjectArrayList<>(order);
        for (int i = 0, size = order.size(); i < size; i++) {
            var batch = order.get(i);
            var steps = batch.steps();
            for (int j = 0, count = steps.size(); j < count; j++) {
                var step = steps.get(j);
                if (step.pattern() != root) continue;
                var updated = new ObjectArrayList<>(steps);
                updated.set(j, new CraftingDispatchOrder.Step(placeholder, step.crafts()));
                result.set(i, new CraftingDispatchOrder.Batch(updated, batch.repetitions(), batch.ordered()));
                return List.copyOf(result);
            }
        }
        throw new IllegalStateException("Batch dispatch order does not deliver the requested materials");
    }

    private static LiteCraftTreeNode displayRoot(LiteCraftTreeNode tree, IPatternDetails root, IPatternDetails placeholder) {
        var processes = new ObjectArrayList<>(tree.inputs());
        Object[] elements = processes.elements();
        for (int i = 0, size = processes.size(); i < size; i++) {
            var process = (LiteCraftTreeProc) elements[i];
            if (process.pattern() != root) continue;
            // Preserve independent reserve processes and the source ids referenced by shared descendants.
            var inputs = process.inputs();
            int count = inputs.size();
            var children = new ObjectArrayList<LiteCraftTreeNode>(count);
            var replacement = new LiteCraftTreeProc(children, process.machines(), process.machineLocations(),
                placeholder, process.cycle(), process.sourceId());
            for (int j = 0; j < count; j++) {
                var child = inputs.get(j);
                children.add(new LiteCraftTreeNode(replacement, child.output(), child.inputs(), child.missing(), child.feedback()));
            }
            processes.set(i, replacement);
            break;
        }
        return new LiteCraftTreeNode(null, placeholder.getPrimaryOutput(), processes, 0);
    }

    /**
     * Merges already allocated, independent sub-plans. Requests sharing inventory must use
     * {@link BatchCraftingRequest} so the planner can allocate that inventory once.
     *
     * @param finalOutput        the faked output of the transferred recipe
     * @param subPlans           one plan per distinct requested material
     * @param temporaryProviders the providers of the placeholder patterns the CPU has to register
     */
    public static BatchCraftingPlan combine(GenericStack finalOutput, List<ICraftingPlan> subPlans,
                                            List<ICraftingProvider> temporaryProviders) {
        if (subPlans.isEmpty()) {
            throw new IllegalArgumentException("A batch plan needs at least one sub-plan");
        }

        var usedItems = KeyCounter.checked();
        var emittedItems = KeyCounter.checked();
        var missingItems = KeyCounter.checked();
        var patternTimes = new Object2LongLinkedOpenHashMap<IPatternDetails>();
        var gridPlans = new Object2ObjectOpenHashMap<IPatternDetails, CraftingGridPlan>();
        long bytes = 0;
        long intermediateFinalOutputAmount = 0;
        boolean multiplePaths = false;
        var plans = List.copyOf(subPlans);
        var targets = new ObjectArrayList<GenericStack>(plans.size());
        var providers = List.copyOf(temporaryProviders);
        for (int i = 0, size = plans.size(); i < size; i++) {
            var subPlan = plans.get(i);
            targets.add(subPlan.finalOutput());
            var missing = subPlan.missingItems();
            if (subPlan.simulation() && missing.isEmpty()) {
                throw new IllegalArgumentException("Batch sub-plan is a preview without missing items for "
                    + subPlan.finalOutput());
            }

            usedItems.addAll(subPlan.usedItems());
            emittedItems.addAll(subPlan.emittedItems());
            missingItems.addAll(missing);
            for (var entryIterator = Object2LongMaps.fastIterator(subPlan.patternTimes()); entryIterator.hasNext(); ) {
                var entry = entryIterator.next();
                var pattern = entry.getKey();
                var grids = CraftingGridPlan.forPattern(subPlan, pattern);
                var trace = gridPlans.get(pattern);
                if (grids != null && trace == null) {
                    trace = new CraftingGridPlan();
                    trace.append(null, patternTimes.getLong(pattern));
                    gridPlans.put(pattern, trace);
                }
                if (trace != null) trace.append(grids, entry.getLongValue());
                patternTimes.put(pattern, KeyAmounts.add(pattern.getPrimaryOutput().what(),
                    patternTimes.getLong(pattern), entry.getLongValue()));
            }
            bytes = LongMath.saturatedAdd(bytes, subPlan.bytes());
            intermediateFinalOutputAmount = KeyAmounts.add(finalOutput.what(), intermediateFinalOutputAmount,
                subPlan.intermediateFinalOutputAmount());
            multiplePaths |= subPlan.multiplePaths();
        }
        // The placeholder pattern of the faked output is one more task the CPU has to hold in its plan. Its inputs are
        // only needed while it is pushed, they are returned to the CPU afterwards, so the sub-plans stay their owners.
        for (int i = 0, size = providers.size(); i < size; i++) {
            CollectionLoops.forEach(providers.get(i).getAvailablePatterns(), pattern ->
                patternTimes.put(pattern, KeyAmounts.add(pattern.getPrimaryOutput().what(), patternTimes.getLong(pattern), 1)));
        }
        bytes = LongMath.saturatedAdd(bytes, 8);

        var combined = new BatchCraftingPlan(finalOutput, bytes, !missingItems.isEmpty(), multiplePaths, usedItems,
            emittedItems, missingItems, intermediateFinalOutputAmount, patternTimes, providers, List.copyOf(targets),
            BatchCraftingRequest.Mode.PRODUCE, combinedOrder(plans, providers),
            () -> combinedTree(finalOutput, missingItems, plans));
        combined.gridPlans = gridPlans;
        if (!missingItems.isEmpty()) {
            for (int i = 0, size = plans.size(); i < size; i++) combined.copyReasons(plans.get(i));
        }
        CraftingCalculation.validateAmounts(combined);
        return combined;
    }

    /**
     * The materials this order crafts, one per distinct material the transfer was missing. These are the items the
     * player wants at the top of the item list, because the reported output only stands in for the recipe.
     */
    public List<GenericStack> batchTargets() {
        return this.batchTargets;
    }

    private void copyReasons(ICraftingPlan plan) {
        if (!(plan instanceof CraftingPlanDisplaySource source)) return;
        for (var entry : plan.missingItems()) {
            var reason = source.missingReason(entry.getKey());
            if (reason == null) continue;
            if (missingReasons == null) missingReasons = new Object2ObjectOpenHashMap<>();
            missingReasons.putIfAbsent(entry.getKey(), reason);
        }
    }

    @Override
    public @Nullable PlayerMessages missingReason(AEKey what) {
        return missingReasons == null ? null : missingReasons.get(what);
    }

    public BatchCraftingRequest.Mode mode() {
        return this.mode;
    }

    public List<CraftingDispatchOrder.Batch> dispatchOrder() {
        return this.dispatchOrder;
    }

    private static List<CraftingDispatchOrder.Batch> combinedOrder(List<ICraftingPlan> plans,
                                                                   List<ICraftingProvider> providers) {
        if (CollectionLoops.allMatch(plans, plan -> CraftingDispatchOrder.forPlan(plan).isEmpty())) return List.of();
        var result = new ObjectArrayList<CraftingDispatchOrder.Batch>();
        for (int i = 0, size = plans.size(); i < size; i++) {
            var plan = plans.get(i);
            var order = CraftingDispatchOrder.forPlan(plan);
            result.addAll(order.isEmpty() ? CraftingDispatchOrder.unordered(plan.patternTimes().keySet(), plan.patternTimes()::getLong) : order);
        }
        for (int i = 0, size = providers.size(); i < size; i++) {
            result.addAll(CraftingDispatchOrder.unordered(providers.get(i).getAvailablePatterns(), pattern -> 1));
        }
        return List.copyOf(result);
    }

    @Override
    public GenericStack finalOutput() {
        return this.finalOutput;
    }

    @Override
    public long bytes() {
        return this.bytes;
    }

    @Override
    public boolean simulation() {
        return simulation;
    }

    @Override
    public boolean multiplePaths() {
        return this.multiplePaths;
    }

    @Override
    public KeyCounter usedItems() {
        return this.usedItems;
    }

    @Override
    public KeyCounter emittedItems() {
        return this.emittedItems;
    }

    @Override
    public KeyCounter missingItems() {
        return this.missingItems;
    }

    @Override
    public long intermediateFinalOutputAmount() {
        return this.intermediateFinalOutputAmount;
    }

    @Override
    public Object2LongMap<IPatternDetails> patternTimes() {
        return this.patternTimes;
    }

    @Override
    public List<ICraftingProvider> temporaryProviders() {
        return this.temporaryProviders;
    }

    /**
     * The tree of a batch order shows the faked output at its root and every material of the order as one of its
     * sub-trees, because that is how the job is handed to the CPU.
     */
    @Override
    public CompletableFuture<LiteCraftTreeNode> requestDisplayTree() {
        return this.display.requestDisplayTree();
    }

    private static CompletableFuture<LiteCraftTreeNode> combinedTree(GenericStack output, KeyCounter missing,
                                                                      List<ICraftingPlan> plans) {
        var trees = new ObjectArrayList<CompletableFuture<LiteCraftTreeNode>>(plans.size());
        for (int i = 0, size = plans.size(); i < size; i++) {
            if (plans.get(i) instanceof CraftingPlanDisplaySource source) {
                trees.add(source.requestDisplayTree());
            }
        }

        if (trees.isEmpty()) {
            return CompletableFuture.completedFuture(buildRoot(output, missing, List.of()));
        }

        return CompletableFuture
            .allOf(trees.toArray(CompletableFuture[]::new))
            .thenApply(ignored -> {
                var subTrees = new ObjectArrayList<LiteCraftTreeNode>(trees.size());
                Object[] elements = trees.elements();
                for (int i = 0, size = trees.size(); i < size; i++) {
                    subTrees.add((LiteCraftTreeNode) ((CompletableFuture<?>) elements[i]).join());
                }
                return buildRoot(output, missing, subTrees);
            });
    }

    private static LiteCraftTreeNode buildRoot(GenericStack output, KeyCounter missing, List<LiteCraftTreeNode> subTrees) {
        List<LiteCraftTreeProc> inputs = subTrees.isEmpty()
            ? List.of()
            : List.of(new LiteCraftTreeProc(Collections.unmodifiableList(subTrees), List.of(), Map.of()));
        return new LiteCraftTreeNode(null, output, inputs, missing.get(output.what()));
    }
}
