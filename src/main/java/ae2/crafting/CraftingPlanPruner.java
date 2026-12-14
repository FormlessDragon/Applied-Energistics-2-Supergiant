package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.KeyCounter;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.util.CollectionLoops;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.math.BigInteger;
import java.util.Collections;
import java.util.List;

/**
 * Removes surplus fixed crafts only when an exact execution certificate proves the improvement.
 */
final class CraftingPlanPruner {
    private static final int MAX_ROUNDS = 16;
    private static final int MAX_CHANGED_PATTERNS = 128;
    private static final int MAX_TRIALS = 8;

    static CraftingPlan optimize(CraftingPlan plan, CraftingCalculation calculation) throws InterruptedException {
        var cursor = new Cursor(plan, calculation);
        CraftingPlan result;
        while ((result = cursor.advance()) == null) calculation.handlePausing();
        return result;
    }

    /** Retains the balance ledger and the reduction round until a replay proves a proposal. */
    static final class Cursor {
        private enum Phase { START, STOCK, NETS, TARGETS, REDUCE, COMBINED, SINGLE }

        private final CraftingPlan plan;
        private final CraftingCalculation calculation;
        private final Object2ObjectOpenHashMap<AEKey, BigInteger> balance = new Object2ObjectOpenHashMap<>();
        private final Object2ObjectOpenHashMap<IPatternDetails, Object2ObjectMap<AEKey, BigInteger>> nets =
            new Object2ObjectOpenHashMap<>();
        private final AEKey2LongMap units = new AEKey2LongMap.OpenHashMap();
        private final Object2ObjectOpenHashMap<AEKey, BigInteger> targets = new Object2ObjectOpenHashMap<>();
        private final Object2LongLinkedOpenHashMap<IPatternDetails> removals = new Object2LongLinkedOpenHashMap<>();
        private final java.util.Iterator<KeyCounter> counters;
        private java.util.Iterator<Object2LongMap.Entry<AEKey>> stock;
        private java.util.Iterator<Object2LongMap.Entry<IPatternDetails>> patterns;
        private Phase phase = Phase.START;
        private int round, trials = 1;
        private boolean changed;
        private Removal trial;

        Cursor(CraftingPlan plan, CraftingCalculation calculation) {
            this.plan = plan;
            this.calculation = calculation;
            counters = List.of(plan.usedItems(), plan.missingItems(), plan.emittedItems()).iterator();
        }

        CraftingPlan advance() throws InterruptedException {
            if (trial != null) {
                if (!trial.advance()) return null;
                var result = trial.result;
                trial = null;
                return result;
            }
            switch (phase) {
                case START -> {
                    if (plan.dispatchOrder().isEmpty() || !plan.inputAllocations().isEmpty()
                        || !plan.remainderAllocations().isEmpty()) return plan;
                    phase = Phase.STOCK;
                }
                case STOCK -> {
                    if (stock != null && stock.hasNext()) {
                        var entry = stock.next();
                        balance.merge(entry.getKey(), BigInteger.valueOf(entry.getLongValue()), BigInteger::add);
                    } else if (counters.hasNext()) stock = counters.next().iterator();
                    else {
                        phase = Phase.NETS;
                        patterns = Object2LongMaps.fastIterator(plan.patternTimes());
                    }
                }
                case NETS -> {
                    if (patterns.hasNext()) return addPattern(patterns.next());
                    stock = plan.recursiveReserveTargets().iterator();
                    phase = Phase.TARGETS;
                }
                case TARGETS -> {
                    if (stock.hasNext()) {
                        var entry = stock.next();
                        targets.put(entry.getKey(), BigInteger.valueOf(entry.getLongValue()));
                    } else {
                        targets.merge(plan.finalOutput().what(), BigInteger.valueOf(plan.finalOutput().amount()), BigInteger::max);
                        patterns = Object2LongMaps.fastIterator(plan.patternTimes());
                        phase = Phase.REDUCE;
                    }
                }
                case REDUCE -> {
                    if (patterns.hasNext()) reduce(patterns.next());
                    else if (changed && ++round < MAX_ROUNDS) {
                        changed = false;
                        patterns = Object2LongMaps.fastIterator(plan.patternTimes());
                    } else phase = Phase.COMBINED;
                }
                case COMBINED -> {
                    if (removals.isEmpty()) return plan;
                    phase = Phase.SINGLE;
                    patterns = Object2LongMaps.fastIterator(removals);
                    trial = new Removal(removals);
                }
                case SINGLE -> {
                    if (trials++ >= MAX_TRIALS || !patterns.hasNext()) return plan;
                    var entry = patterns.next();
                    var single = new Object2LongOpenHashMap<IPatternDetails>();
                    single.put(entry.getKey(), entry.getLongValue());
                    trial = new Removal(single);
                }
            }
            return null;
        }

        private CraftingPlan addPattern(Object2LongMap.Entry<IPatternDetails> entry) {
            var pattern = entry.getKey();
            if (pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern)) return plan;
            var net = new Object2ObjectOpenHashMap<AEKey, BigInteger>();
            for (var input : pattern.getInputs()) {
                var options = input.possibleInputs();
                if (options.length != 1) return plan;
                var first = options[0];
                var amount = BigInteger.valueOf(first.amount()).multiply(BigInteger.valueOf(input.getMultiplier()));
                net.merge(first.what(), amount.negate(), BigInteger::add);
                long previousUnit = units.getLong(first.what());
                units.put(first.what(), previousUnit == 0 ? first.amount() : gcd(previousUnit, first.amount()));
                var returned = input.getRemainingKey(first.what());
                if (returned != null) net.merge(returned, BigInteger.valueOf(input.getMultiplier()), BigInteger::add);
            }
            for (var output : pattern.getOutputs())
                net.merge(output.what(), BigInteger.valueOf(output.amount()), BigInteger::add);
            nets.put(pattern, net);
            for (var netIterator = Object2ObjectMaps.fastIterator(net); netIterator.hasNext(); ) {
                var change = netIterator.next();
                balance.merge(change.getKey(), change.getValue().multiply(BigInteger.valueOf(entry.getLongValue())), BigInteger::add);
            }
            return null;
        }

        private void reduce(Object2LongMap.Entry<IPatternDetails> entry) {
            var pattern = entry.getKey();
            // The requested output is production, not permission to deliver an existing seed instead.
            if (CollectionLoops.anyMatch(pattern.getOutputs(), output -> output.what().equals(plan.finalOutput().what())))
                return;
            if (!removals.containsKey(pattern) && removals.size() >= MAX_CHANGED_PATTERNS) return;
            long removable = entry.getLongValue() - removals.getLong(pattern);
            for (var netIterator = Object2ObjectMaps.fastIterator(nets.get(pattern)); netIterator.hasNext(); ) {
                var net = netIterator.next();
                if (net.getValue().signum() <= 0) continue;
                var spare = balance.getOrDefault(net.getKey(), BigInteger.ZERO)
                                   .subtract(targets.getOrDefault(net.getKey(), BigInteger.ZERO)).max(BigInteger.ZERO);
                removable = spare.divide(net.getValue()).min(BigInteger.valueOf(removable)).longValueExact();
            }
            if (removable <= 0) return;
            removals.addTo(pattern, removable);
            var times = BigInteger.valueOf(removable);
            for (var netIterator = Object2ObjectMaps.fastIterator(nets.get(pattern)); netIterator.hasNext(); ) {
                var net = netIterator.next();
                balance.merge(net.getKey(), net.getValue().multiply(times).negate(), BigInteger::add);
            }
            changed = true;
        }

        /** A proposal owns its schedule and stock until every delivery is certified. */
        private final class Removal {
            final Object2LongOpenHashMap<IPatternDetails> counts = new Object2LongOpenHashMap<>(plan.patternTimes());
            final java.util.Iterator<Object2LongMap.Entry<IPatternDetails>> changes;
            List<CraftingDispatchOrder.Batch> order = plan.dispatchOrder();
            CraftingOrderReplay.Cursor replay;
            final Object2ObjectOpenHashMap<AEKey, BigInteger> required = new Object2ObjectOpenHashMap<>();
            java.util.Iterator<Object2LongMap.Entry<AEKey>> peaks;
            java.util.Iterator<Object2ObjectMap.Entry<AEKey, BigInteger>> goals, needs;
            final KeyCounter used = KeyCounter.checked(), missing = KeyCounter.checked();
            CraftingPlan result;

            Removal(Object2LongMap<IPatternDetails> removals) {
                changes = Object2LongMaps.fastIterator(removals);
            }

            boolean advance() {
                if (changes.hasNext()) {
                    var entry = changes.next();
                    var pattern = entry.getKey();
                    counts.addTo(pattern, -entry.getLongValue());
                    if (counts.getLong(pattern) == 0) counts.removeLong(pattern);
                    order = removeLast(order, pattern, entry.getLongValue());
                } else if (replay == null) {
                    var candidate = plan.withContents(plan.usedItems(), plan.emittedItems(), plan.missingItems(), counts, calculation);
                    replay = new CraftingOrderReplay.Cursor(candidate, order);
                } else if (peaks == null) {
                    if (!replay.advance()) return false;
                    if (replay.result == null) return true;
                    peaks = replay.result.required().iterator();
                    goals = Object2ObjectMaps.fastIterator(targets);
                } else if (peaks.hasNext()) {
                    var entry = peaks.next();
                    required.put(entry.getKey(), BigInteger.valueOf(entry.getLongValue()));
                } else if (goals.hasNext()) {
                    var entry = goals.next();
                    var delta = replay.result.delta().getOrDefault(entry.getKey(), BigInteger.ZERO);
                    required.merge(entry.getKey(), entry.getValue().subtract(delta).max(BigInteger.ZERO), BigInteger::max);
                } else if (needs == null) {
                    needs = Object2ObjectMaps.fastIterator(required);
                } else if (needs.hasNext()) {
                    var entry = needs.next();
                    var key = entry.getKey();
                    var unit = BigInteger.valueOf(Math.max(1, units.getLong(key)));
                    var need = entry.getValue().add(unit.subtract(BigInteger.ONE)).divide(unit).multiply(unit);
                    var supplied = BigInteger.valueOf(plan.usedItems().get(key)).add(BigInteger.valueOf(plan.missingItems().get(key)))
                                             .add(BigInteger.valueOf(plan.emittedItems().get(key)));
                    if (need.compareTo(supplied) > 0) return true;
                    long extracted = need.subtract(BigInteger.valueOf(plan.emittedItems().get(key))).max(BigInteger.ZERO).longValueExact();
                    long stocked = Math.min(extracted, plan.usedItems().get(key));
                    if (stocked > 0) used.add(key, stocked);
                    if (extracted > stocked) missing.add(key, extracted - stocked);
                } else {
                    result = plan.withContents(used, plan.emittedItems(), missing, counts, calculation);
                    result.recordDispatchOrder(order);
                    result.recordRequiredItems(replay.result.required());
                    return true;
                }
                return false;
            }
        }
    }

    private static List<CraftingDispatchOrder.Batch> removeLast(List<CraftingDispatchOrder.Batch> order,
                                                                IPatternDetails pattern, long crafts) {
        var reversed = new ObjectArrayList<CraftingDispatchOrder.Batch>();
        for (int i = order.size() - 1; i >= 0; i--) {
            var batch = order.get(i);
            long perRepeat = 0;
            for (var step : batch.steps())
                if (step.pattern().equals(pattern)) perRepeat = Math.addExact(perRepeat, step.crafts());
            if (crafts == 0 || perRepeat == 0) {
                reversed.add(batch);
                continue;
            }
            long removed = Math.min(crafts, Math.multiplyExact(perRepeat, batch.repetitions()));
            long full = removed / perRepeat, partial = removed % perRepeat;
            long prefix = batch.repetitions() - full - (partial == 0 ? 0 : 1);
            if (full > 0) {
                var steps = removeSteps(batch.steps(), pattern, perRepeat);
                if (!steps.isEmpty()) reversed.add(new CraftingDispatchOrder.Batch(steps, full, true));
            }
            if (partial > 0)
                reversed.add(new CraftingDispatchOrder.Batch(removeSteps(batch.steps(), pattern, partial), 1, true));
            if (prefix > 0) reversed.add(new CraftingDispatchOrder.Batch(batch.steps(), prefix, true));
            crafts -= removed;
        }
        if (crafts != 0) throw new IllegalStateException("Missing certified crafts to remove");
        Collections.reverse(reversed);
        return reversed;
    }

    private static List<CraftingDispatchOrder.Step> removeSteps(List<CraftingDispatchOrder.Step> steps,
                                                                IPatternDetails pattern, long crafts) {
        var result = new ObjectArrayList<>(steps);
        for (int i = result.size() - 1; i >= 0 && crafts > 0; i--) {
            var step = result.get(i);
            if (!step.pattern().equals(pattern)) continue;
            long removed = Math.min(crafts, step.crafts());
            if (removed == step.crafts()) result.remove(i);
            else result.set(i, new CraftingDispatchOrder.Step(pattern, step.crafts() - removed));
            crafts -= removed;
        }
        return result;
    }

    private static long gcd(long left, long right) {
        while (right != 0) {
            long remainder = left % right;
            left = right;
            right = remainder;
        }
        return left;
    }
}
