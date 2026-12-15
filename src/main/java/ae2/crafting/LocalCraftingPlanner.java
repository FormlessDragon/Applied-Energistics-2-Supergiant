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
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.crafting.matching.InputMatching;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.core.localization.PlayerMessages;
import ae2.crafting.graph.CraftingGraphNode;
import ae2.crafting.graph.LocalComponentPlan;
import ae2.crafting.graph.LocalDisplayFragment;
import ae2.crafting.graph.LocalPatternPlan;
import ae2.crafting.graph.SccPlan;
import ae2.crafting.inv.ChildCraftingSimulationState;
import ae2.crafting.inv.CraftingSimulationState;
import ae2.crafting.planning.PlanningSession;
import ae2.crafting.planning.PlanningSession.Choice;
import ae2.crafting.planning.PlanningSession.Ingredient;
import ae2.crafting.planning.PlanningSession.Recipe;
import ae2.crafting.matching.PlanningInputs;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import org.jetbrains.annotations.Nullable;
import java.util.List;
import java.util.Iterator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import static ae2.crafting.PlanningAmounts.divideCeil;

/** Plans local components and propagates boundary capacity with explicit frames. */
final class LocalCraftingPlanner {
    private final CraftingCalculation job;

    LocalCraftingPlanner(CraftingCalculation job) {
        this.job = job;
    }
    /** Boundary supplies are virtual only during discovery. Bootstrap and reserve requests expand their dependencies. */
    private final class Transaction {
        final CraftingSimulationState parent;
        final Map<AEKey, Long> stock = new HashMap<>();
        final Map<AEKey, List<Recipe<AEKey, IPatternDetails>>> routes = new LinkedHashMap<>();
        final Map<IPatternDetails, Recipe<AEKey, IPatternDetails>> recipes = new IdentityHashMap<>();
        final Set<AEKey> inputs = new LinkedHashSet<>();
        final Set<AEKey> supplies = new LinkedHashSet<>();
        final List<PlanningSession.Demand<AEKey>> demands = new ObjectArrayList<>();
        final ChildCraftingSimulationState inventory;
        final boolean discovery;
        boolean reserve;

        Transaction(CraftingSimulationState parent, boolean discovery) {
            this.parent = parent;
            this.inventory = new ChildCraftingSimulationState(parent);
            this.discovery = discovery;
        }

        void request(AEKey key, long amount) {
            if (amount > 0) demands.add(new PlanningSession.Demand<>(key, amount, PlanningSession.Mode.PRODUCE));
        }

        CraftingCalculation.CalculationDelta delta(CraftingCalculation.CalculationMarker marker,
                PlanningSession.Result<AEKey, IPatternDetails> result) {
            var delta = job.createCalculationDelta(marker);
            result.missing().forEach((key, amount) -> {
                if (key.equals(job.getOutput())) delta.missingItems().add(key, amount);
            });
            return delta;
        }

        /** Only complete recipes enter the choice list. Invalid candidates leave the next candidate available. */
        final class Capture {
            final AEKey key;
            final Iterator<IPatternDetails> candidates;
            final IPatternDetails excluded;
            final ObjectArrayList<Recipe<AEKey, IPatternDetails>> choices = new ObjectArrayList<>();
            CraftBranchFailure invalid;
            Snapshot snapshot;
            long amount = 1;

            Capture(AEKey key, List<IPatternDetails> candidates, @Nullable IPatternDetails excluded) {
                this.key = key;
                this.candidates = candidates.iterator();
                this.excluded = excluded;
                for (var demand : demands) if (demand.key().equals(key)) amount = demand.amount();
            }

            boolean advance() throws InterruptedException, CraftBranchFailure {
                if (snapshot != null) {
                    var pattern = snapshot.pattern;
                    Recipe<AEKey, IPatternDetails> recipe;
                    try {
                        recipe = snapshot.advance();
                        if (recipe == null) return false;
                    } catch (CraftBranchFailure failure) {
                        invalid = failure;
                        snapshot = null;
                        return false;
                    }
                    snapshot = null;
                    if (reserve && job.realSeededRecursiveKeys.contains(key)) {
                        var inputs = new ObjectArrayList<Ingredient<AEKey>>();
                        long seed = 0;
                        for (var slot : recipe.inputs()) {
                            if (slot.fixed() && slot.options().getFirst().key().equals(key))
                                seed = KeyAmounts.add(key, seed, KeyAmounts.multiply(key, slot.count(), slot.options().getFirst().amount()));
                            else inputs.add(slot);
                        }
                        if (seed > 0) {
                            var outputs = new ObjectArrayList<Choice<AEKey>>();
                            for (var out : recipe.outputs()) {
                                if (!out.key().equals(key)) outputs.add(out);
                                else if (out.amount() > seed) outputs.add(new Choice<>(key, out.amount() - seed, null));
                            }
                            recipe = new Recipe<>(pattern, inputs, outputs, recipe.runs());
                        }
                    }
                    recipes.put(pattern, recipe);
                    for (var slot : recipe.inputs()) for (var option : slot.options()) inputs.add(option.key());
                    choices.add(recipe);
                } else if (candidates.hasNext()) {
                    var pattern = candidates.next();
                    if (pattern == excluded) return false;
                    var recipe = recipes.get(pattern);
                    if (recipe == null) snapshot = new Snapshot(pattern, parent, key, amount, stock);
                    else choices.add(recipe);
                } else {
                    if (choices.isEmpty() && invalid != null) {
                        if (!discovery) throw invalid;
                        job.unavailable(key, 0, invalid);
                    }
                    routes.put(key, List.copyOf(choices));
                    return true;
                }
                return false;
            }
        }

        final class Solve {
            final Iterator<AEKey> materials = inputs.iterator();
            final Iterator<List<Recipe<AEKey, IPatternDetails>>> alternatives = routes.values().iterator();
            final Map<AEKey, Long> capacity = new HashMap<>();
            Iterator<Ingredient<AEKey>> slots = java.util.Collections.emptyIterator();
            Iterator<Choice<AEKey>> options = java.util.Collections.emptyIterator();
            Capacity pending;
            Iterator<Recipe<AEKey, IPatternDetails>> choices = java.util.Collections.emptyIterator();
            PlanningSession<AEKey, IPatternDetails> vm;
            PlanningSession.Result<AEKey, IPatternDetails> result;
            Iterator<Map.Entry<AEKey, Long>> entries;
            Iterator<PlanningSession.Step<IPatternDetails>> steps;
            int section;

            PlanningSession.Result<AEKey, IPatternDetails> advance() throws InterruptedException, CraftBranchFailure {
                if (materials.hasNext()) {
                    var input = materials.next();
                    if (discovery ? !routes.containsKey(input) : job.canEmitFor(input)) supplies.add(input);
                    stock.put(input, Math.max(0, parent.getAvailableAmount(input)));
                } else if (pending != null) {
                    if (pending.advance()) {
                        var key = pending.root;
                        capacity.put(key, Math.max(0, job.boundaryCapacities.getLong(key) - stock.get(key)));
                        pending = null;
                    }
                } else if (options.hasNext()) {
                    var key = options.next().key();
                    if (supplies.contains(key) && !capacity.containsKey(key)) pending = new Capacity(key);
                } else if (slots.hasNext()) {
                    options = slots.next().options().iterator();
                } else if (choices.hasNext()) {
                    slots = choices.next().inputs().iterator();
                } else if (discovery && alternatives.hasNext()) {
                    var list = alternatives.next();
                    if (list.size() > 1) choices = list.iterator();
                } else if (vm == null) {
                    vm = new PlanningSession<>(stock, demands,
                        (key, left, pattern, slot) -> routes.getOrDefault(key, List.of()), supplies, false, job.remainingFrameBudget());
                    if (discovery) vm.constrainInternalShortages(capacity);
                } else if (result == null) {
                    var state = job.advanceLocal(vm);
                    if (state == PlanningSession.State.YIELDED) return null;
                    result = vm.result();
                    if (state == PlanningSession.State.MISSING && !discovery) {
                        if (!reserve || result.missing().containsKey(demands.getFirst().key())) {
                            var missing = result.missing().entrySet().iterator().next();
                            throw new CraftBranchFailure(missing.getKey(), missing.getValue());
                        }
                        result.missing().forEach(job.missing::add);
                    }
                    entries = result.used().entrySet().iterator();
                } else if (entries.hasNext()) {
                    var entry = entries.next();
                    var key = entry.getKey();
                    long amount = entry.getValue();
                    switch (section) {
                        case 0 -> {
                            if (inventory.extract(key, amount, Actionable.MODULATE) != amount)
                                throw new IllegalStateException("Local snapshot changed during planning");
                            inventory.addStackBytes(key, amount, 1);
                        }
                        case 1 -> {
                            if (discovery) inventory.recordBoundaryRequest(key, amount);
                            else inventory.emitItems(key, amount);
                        }
                        case 2 -> {
                            long produced = amount - (stock.getOrDefault(key, 0L) - result.used().getOrDefault(key, 0L));
                            if (produced > 0) inventory.insert(key, produced, Actionable.MODULATE);
                        }
                        case 3 -> {
                            inventory.insert(key, amount, Actionable.MODULATE);
                            inventory.addStackBytes(key, amount, 1);
                        }
                    }
                } else if (steps == null) {
                    switch (++section) {
                        case 1 -> entries = result.emitted().entrySet().iterator();
                        case 2 -> entries = result.remaining().entrySet().iterator();
                        case 3 -> entries = result.delivered().entrySet().iterator();
                        case 4 -> steps = result.steps().iterator();
                    }
                } else if (steps.hasNext()) {
                    var step = steps.next();
                    inventory.addCrafting(step.pattern(), step.times());
                    inventory.addBytes(step.times());
                } else return result;
                return null;
            }
        }
    }

    /** An assembler snapshot retains its private inventory across batches. */
    private final class Snapshot {
        final IPatternDetails pattern;
        final CraftingSimulationState parent;
        final AEKey key;
        final long amountNeeded;
        final Map<AEKey, Long> stock;
        final ObjectArrayList<Ingredient<AEKey>> slots = new ObjectArrayList<>();
        final ObjectArrayList<Choice<AEKey>> outputs = new ObjectArrayList<>();
        final IPatternDetails.IInput[] inputs;
        int inputIndex;
        CraftingAssemblerSimulation simulation;
        ChildCraftingSimulationState view;
        KeyCounter net, required;
        long count, done;

        Snapshot(IPatternDetails pattern, CraftingSimulationState parent, AEKey key, long amountNeeded,
                 Map<AEKey, Long> stock) {
            this.pattern = pattern;
            this.parent = parent;
            this.key = key;
            this.amountNeeded = amountNeeded;
            this.stock = stock;
            inputs = pattern.getInputs();
        }

        Recipe<AEKey, IPatternDetails> advance() throws InterruptedException, CraftBranchFailure {
            if (!(pattern instanceof IAssemblerPattern assembler)) {
                if (inputIndex < inputs.length) {
                    var input = inputs[inputIndex++];
                    if (input.possibleInputs().length == 0) throw new CraftBranchFailure(key, 1);
                    slots.add(CraftingCalculation.runOnMainThread(() ->
                        PlanningInputs.local(input, job.getLevel(), parent, stock)));
                    return null;
                }
                for (var output : pattern.getOutputs()) outputs.add(new Choice<>(output.what(), output.amount(), null));
                return new Recipe<>(pattern, slots, outputs);
            }
            if (simulation == null) {
                simulation = job.assemblerSimulation(assembler);
                var first = simulation.select(parent, true);
                if (first == null) throw simulation.selectionFailure(key, amountNeeded, "select-with-missing");
                count = divideCeil(amountNeeded, Math.max(1, first.output().get(key)));
                view = new ChildCraftingSimulationState(parent);
                net = KeyCounter.checked();
                required = KeyCounter.checked();
                return null;
            }
            if (done < count) {
                var selected = simulation.select(view, true, count - done);
                if (selected == null) throw simulation.selectionFailure(key, count - done, "select-with-missing");
                for (var entry : selected.consumed()) {
                    var item = entry.getKey();
                    long held = view.getAvailableAmount(item);
                    if (held >= entry.getLongValue()) continue;
                    long need = simulation.required(selected, item, count - done);
                    view.insert(item, need - held, Actionable.MODULATE);
                }
                var grid = simulation.select(view, false, count - done);
                if (grid == null) throw simulation.selectionFailure(key, count - done, "select-after-acquiring-inputs");
                var batch = CraftingAssemblerBatch.plan(simulation, grid, view, count - done);
                if (batch.crafts <= 0) throw new CraftBranchFailure(key, count - done);
                if (batch.crafts <= (count - done) / 2 && !batch.returned.isEmpty()) {
                    boolean repeat = true;
                    for (var entry : batch.peak) {
                        var item = entry.getKey();
                        if (entry.getLongValue() == 0) continue;
                        if (grid.consumed().get(item) == 0) repeat = false;
                        boolean encoded = false;
                        for (var input : pattern.getInputs())
                            if (input.possibleInputs()[0].what().equals(item)) encoded = true;
                        if (!encoded) repeat = false;
                        for (var back : batch.returned) if (batch.delta.get(back.getKey()) > 0
                            && simulation.acceptsReplacement(item, back.getKey())) repeat = false;
                    }
                    if (repeat) batch = batch.repeated((count - done) / batch.crafts);
                }
                for (var entry : batch.peak) {
                    var item = entry.getKey();
                    long peak = entry.getLongValue();
                    required.set(item, Math.max(required.get(item), KeyAmounts.subtract(item, peak, net.get(item))));
                    long held = view.getAvailableAmount(item);
                    if (held < peak) view.insert(item, peak - held, Actionable.MODULATE);
                }
                net.addAll(batch.delta);
                done += batch.crafts;
                if (done < count) batch.apply(view);
                return null;
            }
            required.forEach((item, amount) -> {
                if (amount > 0) slots.add(new Ingredient<>(List.of(new Choice<>(item, amount, null)), 1));
                net.add(item, amount);
            });
            net.forEach((item, amount) -> {
                if (amount > 0) outputs.add(new Choice<>(item, amount, null));
            });
            slots.sort(java.util.Comparator.comparing(slot -> {
                var item = slot.options().getFirst().key();
                for (var producer : job.getCraftingFor(item)) {
                    if (producer instanceof IAssemblerPattern sibling) {
                        var returned = job.assemblerSimulation(sibling).defaultRemainders();
                        if (returned != null && !returned.isEmpty()) return false;
                    }
                }
                return true;
            }));
            return new Recipe<>(pattern, slots, outputs, count);
        }
    }

    /** Bootstrap and reserve searches stage all edits until their nested VM succeeds. */
    final class Production implements CraftingCalculation.Production {
        final Transaction tx;
        final IPatternDetails excluded;
        final java.util.ArrayDeque<AEKey> queue = new java.util.ArrayDeque<>();
        final Set<AEKey> queued = new ObjectOpenHashSet<>();
        Transaction.Capture capture;
        Transaction.Solve solve;

        Production(AEKey key, long amount, @Nullable IPatternDetails excluded, CraftingSimulationState parent) {
            this.excluded = excluded;
            tx = new Transaction(parent, false);
            tx.reserve = excluded == null;
            tx.request(key, amount);
            queue.add(key);
            queued.add(key);
        }

        public Boolean advance() throws InterruptedException {
            try {
                if (!queue.isEmpty()) {
                    var next = queue.element();
                    if (capture == null) capture = tx.new Capture(next, job.getCraftingFor(next), excluded);
                    if (!capture.advance()) return null;
                    capture = null;
                    queue.remove();
                    for (var route : tx.routes.get(next)) for (var slot : route.inputs())
                        for (var choice : slot.options()) if (queued.add(choice.key())) queue.add(choice.key());
                    return null;
                }
                if (solve == null) solve = tx.new Solve();
                if (solve.advance() == null) return null;
                tx.inventory.applyDiff(tx.parent);
                return true;
            } catch (CraftBranchFailure unavailable) {
                return false;
            }
        }
    }

    final class Unit implements CraftingCalculation.Preview<LocalPatternPlan> {
        final AEKey what;
        final List<IPatternDetails> candidates;
        final long requestedAmount;
        final Transaction tx;
        final CraftingCalculation.CalculationMarker marker;
        Transaction.Capture capture;
        Transaction.Solve solve;

        Fixed fixed;
        final Map<AEKey, List<IPatternDetails>> refills = new LinkedHashMap<>();
        Iterator<Map.Entry<AEKey, List<IPatternDetails>>> producers;
        Iterator<Recipe<AEKey, IPatternDetails>> recipes;

        Unit(AEKey what, List<IPatternDetails> candidates, long requestedAmount, CraftingSimulationState parent) {
            this.what = what;
            this.candidates = candidates;
            this.requestedAmount = requestedAmount;
            marker = job.createCalculationMarker();
            tx = new Transaction(parent, true);
        }

        public LocalPatternPlan advance() throws InterruptedException, CraftBranchFailure {
            if (solve == null) {
                if (candidates.isEmpty()) throw CraftBranchFailure.diagnosed(what, requestedAmount,
                    PlayerMessages.CraftingNoPatternCandidates, "stage=previewLocalUnit, key=" + what.toTag());
                if (capture != null) {
                    if (capture.advance()) {
                        capture = null;
                        if (recipes == null) recipes = tx.routes.get(what).iterator();
                    }
                    return null;
                }
                if (recipes == null) {
                    if (fixed == null) fixed = new Fixed();
                    if (!fixed.advance()) return null;
                    if (fixed.plan != null) return fixed.plan;
                    tx.request(what, requestedAmount);
                    capture = tx.new Capture(what, candidates, null);
                    return null;
                }
                if (recipes.hasNext()) {
                    for (var slot : recipes.next().inputs()) {
                        if (slot.options().size() == 1) continue;
                        for (var option : slot.options()) {
                            if (option.remainder() == null || option.key().equals(what) || option.key().equals(option.remainder())) continue;
                            for (var producer : job.getCraftingFor(option.key())) {
                                boolean refill = false;
                                for (var input : producer.getInputs()) for (var stack : InputMatching.declared(input))
                                    if (stack.what().equals(option.remainder())) refill = true;
                                if (refill) {
                                    refills.put(option.key(), job.getCraftingFor(option.key()));
                                    break;
                                }
                            }
                        }
                    }
                    return null;
                }
                if (producers == null) producers = refills.entrySet().iterator();
                if (producers.hasNext()) {
                    var entry = producers.next();
                    capture = tx.new Capture(entry.getKey(), entry.getValue(), null);
                    return null;
                }
                solve = tx.new Solve();
                return null;
            }
            var result = solve.advance();
            if (result == null) return null;
            var outputs = KeyCounter.checked();
            var processes = new ObjectArrayList<LocalDisplayFragment.Process>();
            for (var step : result.steps()) {
                processes.add(new LocalDisplayFragment.Process(step.times(), step.pattern(), List.of(), Map.of(), List.of()));
                for (var output : step.pattern().getOutputs())
                    outputs.add(output.what(), KeyAmounts.multiply(output.what(), output.amount(), step.times()));
            }
            var first = result.steps().isEmpty() ? candidates.getFirst() : result.steps().getLast().pattern();
            job.attemptMetrics.recordLocalPatternPlan();
            return new LocalPatternPlan(first, tx.inventory.getCrafts().getLong(first), requestedAmount, outputs,
                tx.inventory.getBoundaryDemands(), tx.inventory.freezeDiff(), tx.delta(marker, result),
                new LocalDisplayFragment(what, requestedAmount, result.missing().getOrDefault(what, 0L), processes));
        }

        /** Validate fixed producers before allocating them in priority order. */
        private final class Fixed {
            final Set<AEKey> extraOutputs = new ObjectOpenHashSet<>();
            final KeyCounter used = KeyCounter.checked(), outputs = KeyCounter.checked();
            final ObjectArrayList<LocalDisplayFragment.Process> processes = new ObjectArrayList<>();
            int checked, inspected, index;
            long remaining = requestedAmount, crafts, made;
            IPatternDetails pattern;
            KeyCounter inputs;
            Capacity capacity;
            Iterator<Object2LongMap.Entry<AEKey>> costs;
            LocalPatternPlan plan;

            boolean advance() throws InterruptedException {
                int count = candidates.size();
                if (checked == 0) {
                    if (count == 1 && !candidates.getFirst().supportsStaticExecution()) return true;
                    if (job.graph != null) {
                        var node = job.graph.getNodeFor(what);
                        if (node != null && job.graph.getTopology().isCyclic(node)) return true;
                    }
                }
                if (checked < count) {
                    var candidate = candidates.get(checked++);
                    if (!job.hasFixedFlow(candidate) || candidate instanceof IAssemblerPattern) return true;
                    for (var output : candidate.getOutputs())
                        if (!output.what().equals(what)) extraOutputs.add(output.what());
                } else if (inspected < count) {
                    for (var input : candidates.get(inspected++).getInputs()) {
                        var options = InputMatching.declared(input);
                        if (options.size() != 1 || options.getFirst().what().equals(what)
                            || extraOutputs.contains(options.getFirst().what())) return true;
                    }
                } else if (remaining <= 0 || index > count) {
                    tx.inventory.addStackBytes(what, 1, requestedAmount);
                    var first = candidates.getFirst();
                    plan = new LocalPatternPlan(first, tx.inventory.getCrafts().getLong(first), requestedAmount,
                        outputs, tx.inventory.getBoundaryDemands(), tx.inventory.freezeDiff(), job.createCalculationDelta(marker),
                        new LocalDisplayFragment(what, requestedAmount, 0, processes));
                    job.attemptMetrics.recordLocalPatternPlan();
                    return true;
                } else if (pattern == null) {
                    pattern = candidates.get(index == count ? 0 : index);
                    made = job.getPatternOutputCount(pattern, what);
                    crafts = divideCeil(remaining, made);
                    inputs = KeyCounter.checked();
                    for (var input : pattern.getInputs()) {
                        var stack = InputMatching.declared(input).getFirst();
                        inputs.add(stack.what(), KeyAmounts.multiply(stack.what(), stack.amount(), input.getMultiplier()));
                    }
                    if (index == 0) {
                        for (var entry : inputs) KeyAmounts.multiply(entry.getKey(), entry.getLongValue(), crafts);
                        for (var output : pattern.getOutputs()) KeyAmounts.multiply(output.what(), output.amount(), crafts);
                    }
                    costs = inputs.iterator();
                } else if (capacity != null) {
                    if (!capacity.advance()) return false;
                    var key = capacity.root;
                    long available = Math.max(tx.parent.getAvailableAmount(key), job.boundaryCapacities.getLong(key));
                    crafts = Math.min(crafts, Math.max(0, available - used.get(key)) / inputs.get(key));
                    capacity = null;
                } else if (index < count && costs.hasNext()) {
                    capacity = new Capacity(costs.next().getKey());
                } else {
                    if (crafts > 0) apply();
                    pattern = null;
                    index++;
                }
                return false;
            }

            private void apply() {
                for (var entry : inputs) {
                    long needed = KeyAmounts.multiply(entry.getKey(), entry.getLongValue(), crafts);
                    used.add(entry.getKey(), needed);
                    tx.inventory.recordBoundaryRequest(entry.getKey(), needed);
                }
                for (var output : pattern.getOutputs()) {
                    long amount = KeyAmounts.multiply(output.what(), output.amount(), crafts);
                    tx.inventory.insert(output.what(), amount, Actionable.MODULATE);
                    outputs.add(output.what(), amount);
                }
                tx.inventory.addCrafting(pattern, crafts);
                tx.inventory.addBytes(crafts);
                processes.add(new LocalDisplayFragment.Process(crafts, pattern, List.of(), Map.of(), List.of()));
                remaining -= Math.min(remaining, KeyAmounts.multiply(what, crafts, made));
            }
        }
    }

    /** Keep component discovery and nested alternative search private until the boundary is known. */
    final class Component implements CraftingCalculation.Preview<LocalComponentPlan> {
        final List<CraftingGraphNode> nodes;
        final Transaction tx;
        final CraftingCalculation.CalculationMarker marker;
        final ObjectOpenHashSet<AEKey> roots = new ObjectOpenHashSet<>();
        final ObjectArrayList<LocalComponentPlan.Entry> entries = new ObjectArrayList<>();
        int root, member;
        Filter filter;
        final Map<AEKey, List<Recipe<AEKey, IPatternDetails>>> producers = new HashMap<>();
        final Map<AEKey, CraftingGraphNode> members = new HashMap<>();
        Iterator<Map.Entry<AEKey, List<Recipe<AEKey, IPatternDetails>>>> routes;
        Transaction.Capture capture;
        Transaction.Solve solve;
        PlanningSession.Result<AEKey, IPatternDetails> result;
        Iterator<AEKey> missing;

        Component(List<CraftingGraphNode> nodes, CraftingSimulationState parent) {
            this.nodes = nodes;
            marker = job.createCalculationMarker();
            tx = new Transaction(parent, true);
        }

        public LocalComponentPlan advance() throws InterruptedException, CraftBranchFailure {
            if (root < nodes.size()) {
                var node = nodes.get(root++);
                members.putIfAbsent(node.getWhat(), node);
                if (node.getPattern() != null && node.getDemandAmount() > 0) {
                    tx.request(node.getWhat(), node.getDemandAmount());
                    roots.add(node.getWhat());
                }
            } else if (member < nodes.size()) {
                var node = nodes.get(member);
                if (node.getPattern() != null) {
                    if (filter == null) {
                        if (capture == null) capture = tx.new Capture(node.getWhat(), node.getPatternCandidates(), null);
                        if (!capture.advance()) return null;
                        capture = null;
                        filter = new Filter(node.getWhat());
                    }
                    if (!filter.advance()) return null;
                    filter = null;
                }
                member++;
            } else if (routes == null) routes = tx.routes.entrySet().iterator();
            else if (routes.hasNext()) {
                var entry = routes.next();
                if (entry.getValue().isEmpty() && !roots.contains(entry.getKey())) {
                    entry.setValue(producers.getOrDefault(entry.getKey(), List.of()));
                }
            } else if (solve == null) solve = tx.new Solve();
            else if (result == null) {
                result = solve.advance();
                if (result != null) missing = result.missing().keySet().iterator();
            } else if (missing.hasNext()) diagnose(missing.next());
            else if (entries.size() < nodes.size()) record(entries.size());
            else return finish();
            return null;
        }

        /** Filter one option at a time. Index each accepted recipe once per distinct output in route order. */
        private final class Filter {
            final AEKey key;
            final Iterator<Recipe<AEKey, IPatternDetails>> source;
            final List<Recipe<AEKey, IPatternDetails>> allowed = new ObjectArrayList<>();
            final Set<AEKey> returned = new ObjectOpenHashSet<>();
            Recipe<AEKey, IPatternDetails> recipe;
            List<Ingredient<AEKey>> slots;
            List<Choice<AEKey>> options;
            Iterator<AEKey> keys;
            int output, slot, option;

            Filter(AEKey key) {
                this.key = key;
                source = tx.routes.get(key).iterator();
            }

            boolean advance() {
                if (keys != null) {
                    if (keys.hasNext()) producers.computeIfAbsent(keys.next(), ignored -> new ObjectArrayList<>()).add(recipe);
                    else {
                        keys = null;
                        recipe = null;
                    }
                } else if (recipe == null) {
                    if (!source.hasNext()) {
                        tx.routes.put(key, allowed);
                        return true;
                    }
                    recipe = source.next();
                    returned.clear();
                    slots = null;
                    output = slot = option = 0;
                } else if (output < recipe.outputs().size()) {
                    returned.add(recipe.outputs().get(output++).key());
                } else if (slot < recipe.inputs().size()) {
                    var input = recipe.inputs().get(slot);
                    var candidate = input.options().get(option);
                    if (roots.contains(candidate.key()) && !returned.contains(candidate.key())
                        && !candidate.key().equals(candidate.remainder())) {
                        if (options == null) options = new ObjectArrayList<>(input.options().subList(0, option));
                    } else if (options != null) options.add(candidate);
                    if (++option == input.options().size()) {
                        if (options != null) {
                            if (options.isEmpty()) recipe = null;
                            else {
                                if (slots == null) slots = new ObjectArrayList<>(recipe.inputs());
                                slots.set(slot, new Ingredient<>(options, input.count(), input.variants()));
                            }
                            options = null;
                        }
                        slot++;
                        option = 0;
                    }
                } else {
                    if (slots != null) recipe = new Recipe<>(recipe.pattern(), slots, recipe.outputs(), recipe.runs());
                    allowed.add(recipe);
                    keys = returned.iterator();
                }
                return false;
            }
        }

        private void diagnose(AEKey key) {
            var path = new ObjectArrayList<AEKey>();
            var patterns = new ObjectArrayList<IPatternDetails>();
            var next = key;
            while (next != null && !path.contains(next)) {
                path.add(next);
                var current = next;
                next = null;
                var node = members.get(current);
                if (node != null) {
                    for (var edge : node.getInputs()) if (tx.routes.containsKey(edge.inputKey())) {
                        next = edge.inputKey();
                        patterns.add(node.getPattern());
                        break;
                    }
                }
            }
            if (key.equals(next)) {
                path.add(next);
                job.unavailable(key, 0, new CraftBranchFailure(key, result.missing().get(key),
                    PlayerMessages.CraftingNoNetOutput, new NoNetOutputCycle(path, patterns)));
            }
        }

        private void record(int index) {
            var node = nodes.get(index);
            var processes = new ObjectArrayList<LocalDisplayFragment.Process>();
            IPatternDetails selected = null;
            for (var step : result.steps()) {
                if (!node.getPatternCandidates().contains(step.pattern())) continue;
                if (selected == null) selected = step.pattern();
                processes.add(new LocalDisplayFragment.Process(step.times(), step.pattern(), List.of(), Map.of(), List.of()));
            }
            entries.add(new LocalComponentPlan.Entry(index, selected,
                selected == null ? 0 : tx.inventory.getCrafts().getLong(selected),
                new LocalDisplayFragment(node.getWhat(), node.getDemandAmount(),
                    result.missing().getOrDefault(node.getWhat(), 0L), processes)));
        }

        private SccPlan.LocalSeeds seeds;
        private LocalComponentPlan completed;
        private int componentId;

        private LocalComponentPlan finish() {
            if (seeds != null) {
                var ledger = seeds.advance(componentId);
                if (ledger == null) return null;
                job.graph.setSccPlan(componentId, ledger);
                job.attemptMetrics.recordLocalComponentPlan();
                return completed;
            }
            var delta = tx.delta(marker, result);
            var plan = new LocalComponentPlan(entries, tx.inventory.getBoundaryDemands(), tx.inventory.freezeDiff(), delta);
            if (job.graph != null && !nodes.isEmpty()) {
                int id = job.graph.getTopology().getComponentId(nodes.getFirst());
                var demands = plan.boundaryDemands();
                var previous = nodes.getFirst().getPlannedBoundaryDemands();
                if (previous != null) previous.forEach((k, n) -> demands.set(k, Math.max(n, demands.get(k))));
                if (id >= 0) {
                    componentId = id;
                    seeds = new SccPlan.LocalSeeds(job.graph.getTopology(), nodes, demands, delta);
                    completed = plan;
                    return null;
                }
            }
            job.attemptMetrics.recordLocalComponentPlan();
            return plan;
        }
    }

    /** Resume dependency capacity at the waiting ingredient after each child returns. */
    private final class Capacity {
        final AEKey root;
        final Set<AEKey> active = new ObjectOpenHashSet<>();
        final java.util.ArrayDeque<CapacityFrame> stack = new java.util.ArrayDeque<>();

        Capacity(AEKey root) {
            this.root = root;
            if (!job.boundaryCapacities.containsKey(root)) push(root);
        }

        void push(AEKey key) {
            active.add(key);
            stack.push(new CapacityFrame(key));
        }

        boolean advance() {
            if (stack.isEmpty()) return true;
            var frame = stack.peek();
            var dependency = frame.advance(active);
            if (dependency != null) push(dependency);
            else if (frame.patternIndex == frame.patterns.size()) {
                job.boundaryCapacities.put(frame.key, frame.capacity);
                active.remove(frame.key);
                stack.pop();
            }
            return stack.isEmpty();
        }
    }

    private final class CapacityFrame {
        final AEKey key;
        final long stocked;
        final List<IPatternDetails> patterns;
        long capacity;
        int patternIndex;
        int slot;
        int option;
        long feedback;
        long times = Long.MAX_VALUE;
        long templates;
        final Set<AEKey> seen = new ObjectOpenHashSet<>();

        CapacityFrame(AEKey key) {
            this.key = key;
            stocked = job.getNetworkAmount(key);
            boolean emit = job.canEmitFor(key);
            capacity = emit ? Long.MAX_VALUE : stocked;
            patterns = emit ? List.of() : job.getCraftingFor(key);
        }

        List<GenericStack> options;
        IPatternDetails.IInput[] inputs;
        long made;

        AEKey advance(Set<AEKey> active) {
            if (patternIndex == patterns.size()) return null;
            if (inputs == null) {
                var pattern = patterns.get(patternIndex);
                if (PseudoPatternDetails.isPseudo(pattern) || !job.hasFixedAssemblerResult(pattern)) {
                    capacity = Long.MAX_VALUE;
                    patternIndex = patterns.size();
                    return null;
                }
                made = job.getPatternOutputCount(pattern, key);
                if (made <= 0) patternIndex++;
                else inputs = pattern.getInputs();
            } else if (slot < inputs.length) {
                var input = inputs[slot];
                if (options == null) {
                    options = InputMatching.declared(input);
                    if (options.size() == 1 && options.getFirst().what().equals(key)) {
                        feedback = KeyAmounts.add(key, feedback,
                            KeyAmounts.multiply(key, options.getFirst().amount(), input.getMultiplier()));
                        slot++;
                        options = null;
                    }
                } else if (option < options.size()) {
                    var choice = options.get(option);
                    var child = choice.what();
                    if (!active.contains(child) && !job.boundaryCapacities.containsKey(child)) return child;
                    if (seen.add(child)) {
                        long available = active.contains(child) ? job.getNetworkAmount(child) : job.boundaryCapacities.getLong(child);
                        templates = LongMath.saturatedAdd(templates, available / choice.amount());
                    }
                    option++;
                } else {
                    times = Math.min(times, templates / input.getMultiplier());
                    slot++;
                    option = 0;
                    options = null;
                    templates = 0;
                    seen.clear();
                }
            } else {
                if (feedback > 0) {
                    if (stocked < feedback || made <= feedback) times = 0;
                    made = Math.max(0, made - feedback);
                }
                capacity = LongMath.saturatedAdd(capacity, LongMath.saturatedMultiply(times, made));
                patternIndex++;
                inputs = null;
                slot = 0;
                times = Long.MAX_VALUE;
                feedback = 0;
            }
            return null;
        }
    }
}
