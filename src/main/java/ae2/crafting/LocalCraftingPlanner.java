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
        final List<AEKey> dependencies = new ObjectArrayList<>();
        final Set<AEKey> supplies = new LinkedHashSet<>();
        final Map<AEKey, Long> requested = new HashMap<>();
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
            if (amount <= 0) return;
            requested.put(key, amount);
            demands.add(new PlanningSession.Demand<>(key, amount, PlanningSession.Mode.PRODUCE));
        }

        CraftingCalculation.CalculationDelta delta(CraftingCalculation.CalculationMarker marker,
                PlanningSession.Result<AEKey, IPatternDetails> result) {
            var delta = job.createCalculationDelta(marker);
            long missing = result.missing().getOrDefault(job.getOutput(), 0L);
            if (missing > 0) delta.missingItems().add(job.getOutput(), missing);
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
            final long amount;
            final boolean seeded;
            Recipe<AEKey, IPatternDetails> captured;
            List<Ingredient<AEKey>> retained;
            List<Choice<AEKey>> products;
            int slot, option, output;
            long seed;

            Capture(AEKey key, List<IPatternDetails> candidates, @Nullable IPatternDetails excluded) {
                this.key = key;
                this.candidates = candidates.iterator();
                this.excluded = excluded;
                amount = requested.getOrDefault(key, 1L);
                seeded = reserve && job.realSeededRecursiveKeys.contains(key);
            }

            boolean advance() throws InterruptedException, CraftBranchFailure {
                if (captured != null) {
                    if (slot < captured.inputs().size()) {
                        var input = captured.inputs().get(slot);
                        var choice = input.options().get(option++);
                        if (seeded && input.fixed() && choice.key().equals(key)) {
                            seed = KeyAmounts.add(key, seed, KeyAmounts.multiply(key, input.count(), choice.amount()));
                        } else {
                            if (inputs.add(choice.key()) && !discovery) dependencies.add(choice.key());
                            if (seeded && option == 1) retained.add(input);
                        }
                        if (option == input.options().size()) {
                            slot++;
                            option = 0;
                        }
                    } else if (seed > 0 && output < captured.outputs().size()) {
                        var product = captured.outputs().get(output++);
                        if (!product.key().equals(key)) products.add(product);
                        else if (product.amount() > seed) products.add(new Choice<>(key, product.amount() - seed, null));
                    } else {
                        if (seed > 0) captured = new Recipe<>(captured.pattern(), retained, products, captured.runs());
                        recipes.put(captured.pattern(), captured);
                        choices.add(captured);
                        captured = null;
                    }
                } else if (snapshot != null) {
                    try {
                        captured = snapshot.advance();
                        if (captured == null) return false;
                        slot = option = output = 0;
                        seed = 0;
                        if (seeded) {
                            retained = new ObjectArrayList<>();
                            products = new ObjectArrayList<>();
                        }
                    } catch (CraftBranchFailure failure) {
                        invalid = failure;
                    }
                    snapshot = null;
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
                        section = -1;
                        entries = result.missing().entrySet().iterator();
                        return null;
                    }
                    entries = result.used().entrySet().iterator();
                } else if (entries.hasNext()) {
                    var entry = entries.next();
                    var key = entry.getKey();
                    long amount = entry.getValue();
                    switch (section) {
                        case -1 -> job.missing.add(key, amount);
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
                        case 0 -> entries = result.used().entrySet().iterator();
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
        Iterator<GenericStack> products;
        PlanningInputs.Local candidate;
        CraftingAssemblerSimulation simulation;
        ChildCraftingSimulationState view;
        KeyCounter net, required;
        long count, done;
        CraftingAssemblerSimulation.Result selected, grid;
        CraftingAssemblerBatch.Cursor sequence;
        CraftingAssemblerBatch batch;
        Iterator<Object2LongMap.Entry<AEKey>> entries, returns;
        AEKey check;
        int encoded;
        enum Phase { SELECT, ACQUIRE, GRID, PLAN, REPEAT, PEAK, DELTA, REQUIRED, PRODUCERS, ORDINARY, OUTPUT }
        Phase phase = Phase.SELECT;
        final List<Ingredient<AEKey>> ordinary = new ObjectArrayList<>();
        Iterator<IPatternDetails> producers;
        Ingredient<AEKey> pending;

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
                    if (candidate == null) {
                        var input = inputs[inputIndex];
                        candidate = CraftingCalculation.runOnMainThread(() -> new PlanningInputs.Local(input));
                    }
                    var slot = CraftingCalculation.runOnMainThread(() ->
                        candidate.advance(job.getLevel(), parent, stock));
                    if (slot != null) {
                        slots.add(slot);
                        candidate = null;
                        inputIndex++;
                    } else if (candidate.empty()) throw new CraftBranchFailure(key, 1);
                    return null;
                }
                if (products == null) products = pattern.getOutputs().iterator();
                if (products.hasNext()) {
                    var output = products.next();
                    outputs.add(new Choice<>(output.what(), output.amount(), null));
                    return null;
                }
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
            switch (phase) {
                case SELECT -> {
                    selected = simulation.select(view, true, count - done);
                    if (selected == null) throw simulation.selectionFailure(key, count - done, "select-with-missing");
                    entries = selected.consumed().iterator();
                    phase = Phase.ACQUIRE;
                }
                case ACQUIRE -> {
                    if (!entries.hasNext()) {
                        phase = Phase.GRID;
                        break;
                    }
                    var entry = entries.next();
                    var item = entry.getKey();
                    long held = view.getAvailableAmount(item);
                    if (held < entry.getLongValue()) {
                        long need = simulation.required(selected, item, count - done);
                        view.insert(item, need - held, Actionable.MODULATE);
                    }
                }
                case GRID -> {
                    grid = simulation.select(view, false, count - done);
                    if (grid == null) throw simulation.selectionFailure(key, count - done, "select-after-acquiring-inputs");
                    sequence = new CraftingAssemblerBatch.Cursor(simulation, grid, view, count - done);
                    phase = Phase.PLAN;
                }
                case PLAN -> {
                    batch = sequence.advance();
                    if (batch == null) break;
                    sequence = null;
                    if (batch.crafts <= 0) throw new CraftBranchFailure(key, count - done);
                    entries = batch.peak.iterator();
                    phase = batch.crafts <= (count - done) / 2 && !batch.returned.isEmpty() ? Phase.REPEAT : Phase.PEAK;
                }
                case REPEAT -> checkRepeat();
                case PEAK -> {
                    if (!entries.hasNext()) {
                        entries = batch.delta.iterator();
                        phase = Phase.DELTA;
                        break;
                    }
                    var entry = entries.next();
                    var item = entry.getKey();
                    long peak = entry.getLongValue();
                    required.set(item, Math.max(required.get(item), KeyAmounts.subtract(item, peak, net.get(item))));
                    long held = view.getAvailableAmount(item);
                    if (held < peak) view.insert(item, peak - held, Actionable.MODULATE);
                }
                case DELTA -> {
                    if (entries.hasNext()) {
                        var entry = entries.next();
                        net.add(entry.getKey(), entry.getLongValue());
                    } else {
                        done += batch.crafts;
                        if (done < count) {
                            batch.apply(view);
                            phase = Phase.SELECT;
                        } else {
                            entries = required.iterator();
                            phase = Phase.REQUIRED;
                        }
                    }
                }
                case REQUIRED -> {
                    if (!entries.hasNext()) {
                        inputIndex = 0;
                        phase = Phase.ORDINARY;
                        break;
                    }
                    var entry = entries.next();
                    var item = entry.getKey();
                    long amount = entry.getLongValue();
                    net.add(item, amount);
                    if (amount > 0) {
                        pending = new Ingredient<>(List.of(new Choice<>(item, amount, null)), 1);
                        producers = job.getCraftingFor(item).iterator();
                        phase = Phase.PRODUCERS;
                    }
                }
                case PRODUCERS -> {
                    if (!producers.hasNext()) {
                        ordinary.add(pending);
                        phase = Phase.REQUIRED;
                    } else if (producers.next() instanceof IAssemblerPattern sibling) {
                        var returned = job.assemblerSimulation(sibling).defaultRemainders();
                        if (returned != null && !returned.isEmpty()) {
                            slots.add(pending);
                            phase = Phase.REQUIRED;
                        }
                    }
                }
                case ORDINARY -> {
                    if (inputIndex < ordinary.size()) slots.add(ordinary.get(inputIndex++));
                    else {
                        entries = net.iterator();
                        phase = Phase.OUTPUT;
                    }
                }
                case OUTPUT -> {
                    if (!entries.hasNext()) return new Recipe<>(pattern, slots, outputs, count);
                    var entry = entries.next();
                    if (entry.getLongValue() > 0) outputs.add(new Choice<>(entry.getKey(), entry.getLongValue(), null));
                }
            }
            return null;
        }

        private void checkRepeat() {
            if (check == null) {
                if (!entries.hasNext()) {
                    batch = batch.repeated((count - done) / batch.crafts);
                } else {
                    var entry = entries.next();
                    if (entry.getLongValue() == 0) return;
                    check = entry.getKey();
                    encoded = 0;
                    returns = null;
                    if (grid.consumed().get(check) > 0) return;
                }
            } else if (returns == null) {
                if (encoded < inputs.length) {
                    if (inputs[encoded++].possibleInputs()[0].what().equals(check)) returns = batch.returned.iterator();
                    return;
                }
            } else if (returns.hasNext()) {
                var back = returns.next().getKey();
                if (batch.delta.get(back) <= 0 || !simulation.acceptsReplacement(check, back)) return;
            } else {
                check = null;
                return;
            }
            check = null;
            entries = batch.peak.iterator();
            phase = Phase.PEAK;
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

        int discovered;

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
                if (discovered < tx.dependencies.size()) {
                    var key = tx.dependencies.get(discovered++);
                    if (queued.add(key)) queue.add(key);
                    return null;
                }
                if (!queue.isEmpty()) {
                    var next = queue.element();
                    if (capture == null) capture = tx.new Capture(next, job.getCraftingFor(next), excluded);
                    if (!capture.advance()) return null;
                    capture = null;
                    queue.remove();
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
        PlanningSession.Result<AEKey, IPatternDetails> result;
        KeyCounter outputs;
        List<LocalDisplayFragment.Process> processes;
        Iterator<GenericStack> products;
        int stepIndex;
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
                if (producers == null) {
                    if (!advanceRefill()) return null;
                    producers = refills.entrySet().iterator();
                }
                if (producers.hasNext()) {
                    var entry = producers.next();
                    capture = tx.new Capture(entry.getKey(), entry.getValue(), null);
                    return null;
                }
                solve = tx.new Solve();
                return null;
            }
            if (result == null) {
                result = solve.advance();
                if (result == null) return null;
                outputs = KeyCounter.checked();
                processes = new ObjectArrayList<>();
            }
            if (stepIndex < result.steps().size()) {
                var step = result.steps().get(stepIndex);
                if (products == null) {
                    processes.add(new LocalDisplayFragment.Process(step.times(), step.pattern(), List.of(), Map.of(), List.of()));
                    products = step.pattern().getOutputs().iterator();
                }
                if (products.hasNext()) {
                    var output = products.next();
                    outputs.add(output.what(), KeyAmounts.multiply(output.what(), output.amount(), step.times()));
                }
                if (!products.hasNext()) {
                    products = null;
                    stepIndex++;
                }
                return null;
            }
            var first = result.steps().isEmpty() ? candidates.getFirst() : result.steps().getLast().pattern();
            job.attemptMetrics.recordLocalPatternPlan();
            return new LocalPatternPlan(first, tx.inventory.getCrafts().getLong(first), requestedAmount, outputs,
                tx.inventory.getBoundaryDemands(), tx.inventory.freezeDiff(), tx.delta(marker, result),
                new LocalDisplayFragment(what, requestedAmount, result.missing().getOrDefault(what, 0L), processes));
        }

        Iterator<Ingredient<AEKey>> refillSlots;
        Iterator<Choice<AEKey>> options;
        Choice<AEKey> option;
        List<IPatternDetails> sources;
        IPatternDetails.IInput[] sourceInputs;
        InputMatching.Declarations declarations;
        int producer, input;

        private boolean advanceRefill() {
            if (declarations != null && declarations.hasNext()) {
                var stack = declarations.advance();
                if (stack != null && stack.what().equals(option.remainder())) {
                    refills.put(option.key(), sources);
                    declarations = null;
                    sourceInputs = null;
                    sources = null;
                }
            } else if (sourceInputs != null && input < sourceInputs.length) {
                declarations = new InputMatching.Declarations(sourceInputs[input++]);
            } else if (sources != null && producer < sources.size()) {
                sourceInputs = sources.get(producer++).getInputs();
                input = 0;
            } else if (options != null && options.hasNext()) {
                option = options.next();
                if (option.remainder() != null && !option.key().equals(what) && !option.key().equals(option.remainder())
                    && !refills.containsKey(option.key())) {
                    sources = job.getCraftingFor(option.key());
                    producer = 0;
                }
            } else if (refillSlots != null && refillSlots.hasNext()) {
                var slot = refillSlots.next();
                if (slot.options().size() > 1) options = slot.options().iterator();
            } else if (recipes.hasNext()) refillSlots = recipes.next().inputs().iterator();
            else return true;
            return false;
        }

        /** Validate fixed producers before allocating them in priority order. */
        private final class Fixed {
            final Set<AEKey> extraOutputs = new ObjectOpenHashSet<>();
            final KeyCounter used = KeyCounter.checked(), outputs = KeyCounter.checked();
            final ObjectArrayList<LocalDisplayFragment.Process> processes = new ObjectArrayList<>();
            int checked, inspected, index, slot, variant;
            IPatternDetails.IInput[] slots;
            Iterator<GenericStack> products;
            enum Phase { BUILD, CHECK_INPUT, CHECK_OUTPUT, CAPACITY, TAKE, PRODUCE, COMMIT }
            Phase phase;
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
                if (products != null && pattern == null && products.hasNext()) {
                    var output = products.next();
                    if (!output.what().equals(what)) extraOutputs.add(output.what());
                } else if (checked < count) {
                    var candidate = candidates.get(checked++);
                    if (candidate instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(candidate)) return true;
                    products = candidate.getOutputs().iterator();
                } else if (slots != null && pattern == null && slot < slots.length) {
                    var input = slots[slot];
                    var options = input.possibleInputs();
                    if (input.match() != IPatternDetails.IInput.Match.EXACT || options.length == 0
                        || options[0].what().equals(what) || extraOutputs.contains(options[0].what())
                        || input.getRemainingKey(options[variant++].what()) != null) return true;
                    if (variant == options.length) {
                        slot++;
                        variant = 0;
                    }
                } else if (inspected < count) {
                    slots = candidates.get(inspected++).getInputs();
                    slot = 0;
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
                    made = 0;
                    products = pattern.getOutputs().iterator();
                    slots = pattern.getInputs();
                    slot = 0;
                    inputs = KeyCounter.checked();
                    phase = Phase.BUILD;
                } else switch (phase) {
                    case BUILD -> {
                        if (products.hasNext()) {
                            var output = products.next();
                            if (what.matches(output)) made = KeyAmounts.add(what, made, output.amount());
                        } else if (slot < slots.length) {
                            var input = slots[slot++];
                            var stack = input.possibleInputs()[0];
                            inputs.add(stack.what(), KeyAmounts.multiply(stack.what(), stack.amount(), input.getMultiplier()));
                        } else {
                            crafts = divideCeil(remaining, made);
                            costs = inputs.iterator();
                            phase = index == 0 ? Phase.CHECK_INPUT : Phase.CAPACITY;
                        }
                    }
                    case CHECK_INPUT -> {
                        if (costs.hasNext()) {
                            var entry = costs.next();
                            KeyAmounts.multiply(entry.getKey(), entry.getLongValue(), crafts);
                        } else {
                            products = pattern.getOutputs().iterator();
                            phase = Phase.CHECK_OUTPUT;
                        }
                    }
                    case CHECK_OUTPUT -> {
                        if (products.hasNext()) {
                            var output = products.next();
                            KeyAmounts.multiply(output.what(), output.amount(), crafts);
                        } else {
                            costs = inputs.iterator();
                            phase = Phase.CAPACITY;
                        }
                    }
                    case CAPACITY -> {
                        if (capacity != null) {
                            if (!capacity.advance()) return false;
                            var key = capacity.root;
                            long available = Math.max(tx.parent.getAvailableAmount(key), job.boundaryCapacities.getLong(key));
                            crafts = Math.min(crafts, Math.max(0, available - used.get(key)) / inputs.get(key));
                            capacity = null;
                        } else if (index < count && costs.hasNext()) capacity = new Capacity(costs.next().getKey());
                        else {
                            costs = inputs.iterator();
                            phase = crafts > 0 ? Phase.TAKE : Phase.COMMIT;
                        }
                    }
                    case TAKE -> {
                        if (costs.hasNext()) {
                            var entry = costs.next();
                            long needed = KeyAmounts.multiply(entry.getKey(), entry.getLongValue(), crafts);
                            used.add(entry.getKey(), needed);
                            tx.inventory.recordBoundaryRequest(entry.getKey(), needed);
                        } else {
                            products = pattern.getOutputs().iterator();
                            phase = Phase.PRODUCE;
                        }
                    }
                    case PRODUCE -> {
                        if (products.hasNext()) {
                            var output = products.next();
                            long amount = KeyAmounts.multiply(output.what(), output.amount(), crafts);
                            tx.inventory.insert(output.what(), amount, Actionable.MODULATE);
                            outputs.add(output.what(), amount);
                        } else phase = Phase.COMMIT;
                    }
                    case COMMIT -> {
                        if (crafts > 0) commit();
                        pattern = null;
                        index++;
                    }
                }
                return false;
            }

            private void commit() {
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
        Diagnosis diagnosis;
        final Map<IPatternDetails, List<Integer>> owners = new HashMap<>();
        final List<List<LocalDisplayFragment.Process>> processes = new ObjectArrayList<>();
        int candidateIndex, stepIndex, ownerIndex;

        Component(List<CraftingGraphNode> nodes, CraftingSimulationState parent) {
            this.nodes = nodes;
            marker = job.createCalculationMarker();
            tx = new Transaction(parent, true);
        }

        public LocalComponentPlan advance() throws InterruptedException, CraftBranchFailure {
            if (root < nodes.size()) {
                var node = nodes.get(root++);
                members.putIfAbsent(node.getWhat(), node);
                processes.add(new ObjectArrayList<>());
                if (node.getPattern() != null && node.getDemandAmount() > 0) {
                    tx.request(node.getWhat(), node.getDemandAmount());
                    roots.add(node.getWhat());
                }
            } else if (member < nodes.size()) {
                var node = nodes.get(member);
                if (candidateIndex < node.getPatternCandidates().size()) {
                    var pattern = node.getPatternCandidates().get(candidateIndex++);
                    var indices = owners.computeIfAbsent(pattern, ignored -> new ObjectArrayList<>());
                    if (indices.isEmpty() || indices.getLast() != member) indices.add(member);
                    return null;
                }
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
                candidateIndex = 0;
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
            } else if (diagnosis != null) {
                if (diagnosis.advance()) diagnosis = null;
            } else if (missing.hasNext()) diagnosis = new Diagnosis(missing.next());
            else if (stepIndex < result.steps().size()) recordStep();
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

        /** Trace the first internal dependency in edge order. A path may enter a different cycle. */
        private final class Diagnosis {
            final AEKey start;
            final List<AEKey> path = new ObjectArrayList<>();
            final Set<AEKey> visited = new ObjectOpenHashSet<>();
            final List<IPatternDetails> patterns = new ObjectArrayList<>();
            AEKey next;
            CraftingGraphNode current;
            int edge;

            Diagnosis(AEKey key) { start = next = key; }

            boolean advance() {
                if (current == null) {
                    if (!visited.add(next)) {
                        if (start.equals(next)) {
                            path.add(start);
                            job.unavailable(start, 0, new CraftBranchFailure(start, result.missing().get(start),
                                PlayerMessages.CraftingNoNetOutput, new NoNetOutputCycle(path, patterns)));
                        }
                        return true;
                    }
                    path.add(next);
                    current = members.get(next);
                    edge = 0;
                    return current == null;
                }
                if (edge == current.getInputs().size()) return true;
                var key = current.getInputs().get(edge++).inputKey();
                if (tx.routes.containsKey(key)) {
                    next = key;
                    patterns.add(current.getPattern());
                    current = null;
                }
                return false;
            }
        }

        /** Preserve dispatch order for every member sharing a recipe. */
        private void recordStep() {
            var step = result.steps().get(stepIndex);
            var indices = owners.get(step.pattern());
            if (indices != null) {
                processes.get(indices.get(ownerIndex++)).add(
                    new LocalDisplayFragment.Process(step.times(), step.pattern(), List.of(), Map.of(), List.of()));
                if (ownerIndex < indices.size()) return;
            }
            ownerIndex = 0;
            stepIndex++;
        }

        private void record(int index) {
            var node = nodes.get(index);
            var records = processes.get(index);
            var selected = records.isEmpty() ? null : records.getFirst().pattern();
            entries.add(new LocalComponentPlan.Entry(index, selected,
                selected == null ? 0 : tx.inventory.getCrafts().getLong(selected),
                new LocalDisplayFragment(node.getWhat(), node.getDemandAmount(),
                    result.missing().getOrDefault(node.getWhat(), 0L), records)));
        }

        private SccPlan.LocalSeeds seeds;
        private LocalComponentPlan completed;
        private int componentId;
        private Iterator<Object2LongMap.Entry<AEKey>> previous;
        private KeyCounter demands;
        private CraftingCalculation.CalculationDelta delta;

        private LocalComponentPlan finish() {
            if (seeds != null) {
                var ledger = seeds.advance(componentId);
                if (ledger == null) return null;
                job.graph.setSccPlan(componentId, ledger);
                job.attemptMetrics.recordLocalComponentPlan();
                return completed;
            }
            if (completed == null) {
                delta = tx.delta(marker, result);
                completed = new LocalComponentPlan(entries, tx.inventory.getBoundaryDemands(), tx.inventory.freezeDiff(), delta);
                if (job.graph != null && !nodes.isEmpty()) {
                    componentId = job.graph.getTopology().getComponentId(nodes.getFirst());
                    if (componentId >= 0) {
                        demands = completed.boundaryDemands();
                        var prior = nodes.getFirst().getPlannedBoundaryDemands();
                        previous = prior == null ? java.util.Collections.emptyIterator() : prior.iterator();
                        return null;
                    }
                }
                job.attemptMetrics.recordLocalComponentPlan();
                return completed;
            }
            if (previous.hasNext()) {
                var entry = previous.next();
                var key = entry.getKey();
                demands.set(key, Math.max(entry.getLongValue(), demands.get(key)));
            } else seeds = new SccPlan.LocalSeeds(job.graph.getTopology(), nodes, demands, delta);
            return null;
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
