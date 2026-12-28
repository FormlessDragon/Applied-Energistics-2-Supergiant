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
import org.jetbrains.annotations.Nullable;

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
        if (plan.dispatchOrder().isEmpty() || !plan.inputAllocations().isEmpty()
            || !plan.remainderAllocations().isEmpty()) return plan;
        var balance = new Object2ObjectOpenHashMap<AEKey, BigInteger>();
        var nets = new Object2ObjectOpenHashMap<IPatternDetails, Object2ObjectMap<AEKey, BigInteger>>();
        for (var counter : List.of(plan.usedItems(), plan.missingItems(), plan.emittedItems()))
            counter.forEach((key, amount) -> balance.merge(key, BigInteger.valueOf(amount), BigInteger::add));
        AEKey2LongMap units = new AEKey2LongMap.OpenHashMap();
        for (var iterator = Object2LongMaps.fastIterator(plan.patternTimes()); iterator.hasNext(); ) {
            var entry = iterator.next();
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
        }
        var targets = new Object2ObjectOpenHashMap<AEKey, BigInteger>();
        plan.recursiveReserveTargets().forEach((key, amount) -> targets.put(key, BigInteger.valueOf(amount)));
        targets.merge(plan.finalOutput().what(), BigInteger.valueOf(plan.finalOutput().amount()), BigInteger::max);
        var removals = new Object2LongLinkedOpenHashMap<IPatternDetails>();
        for (int round = 0; round < MAX_ROUNDS; round++) {
            boolean changed = false;
            for (var iterator = Object2LongMaps.fastIterator(plan.patternTimes()); iterator.hasNext(); ) {
                var entry = iterator.next();
                calculation.handlePausing();
                var pattern = entry.getKey();
                // The requested output is production, not permission to deliver an existing seed instead.
                if (CollectionLoops.anyMatch(pattern.getOutputs(), output -> output.what().equals(plan.finalOutput().what())
                    || calculation.isBatchProductionTarget(output.what())))
                    continue;
                if (!removals.containsKey(pattern) && removals.size() >= MAX_CHANGED_PATTERNS) continue;
                long removable = entry.getLongValue() - removals.getLong(pattern);
                for (var netIterator = Object2ObjectMaps.fastIterator(nets.get(pattern)); netIterator.hasNext(); ) {
                    var net = netIterator.next();
                    if (net.getValue().signum() <= 0) continue;
                    var spare = balance.getOrDefault(net.getKey(), BigInteger.ZERO)
                                       .subtract(targets.getOrDefault(net.getKey(), BigInteger.ZERO)).max(BigInteger.ZERO);
                    removable = spare.divide(net.getValue()).min(BigInteger.valueOf(removable)).longValueExact();
                }
                if (removable <= 0) continue;
                removals.addTo(pattern, removable);
                var times = BigInteger.valueOf(removable);
                for (var netIterator = Object2ObjectMaps.fastIterator(nets.get(pattern)); netIterator.hasNext(); ) {
                    var net = netIterator.next();
                    balance.merge(net.getKey(), net.getValue().multiply(times).negate(), BigInteger::add);
                }
                changed = true;
            }
            if (!changed) break;
        }
        if (removals.isEmpty()) return plan;
        var improved = tryRemoval(plan, removals, units, targets, calculation);
        if (improved != null) return improved;
        // A final surplus may still be a bootstrap item earlier in the schedule. Try independent
        // reductions when the combined proposal is not executable; never replace proof with balance.
        int trials = 1;
        for (var iterator = Object2LongMaps.fastIterator(removals); iterator.hasNext(); ) {
            var entry = iterator.next();
            if (trials++ >= MAX_TRIALS) break;
            var single = new Object2LongOpenHashMap<IPatternDetails>();
            single.put(entry.getKey(), entry.getLongValue());
            improved = tryRemoval(plan, single, units, targets, calculation);
            if (improved != null) return improved;
        }
        return plan;
    }

    private static @Nullable CraftingPlan tryRemoval(CraftingPlan original,
                                                     Object2LongMap<IPatternDetails> removals, AEKey2LongMap units,
                                                     Object2ObjectMap<AEKey, BigInteger> targets, CraftingCalculation calculation) throws InterruptedException {
        var counts = new Object2LongOpenHashMap<>(original.patternTimes());
        var order = original.dispatchOrder();
        for (var iterator = Object2LongMaps.fastIterator(removals); iterator.hasNext(); ) {
            var entry = iterator.next();
            counts.addTo(entry.getKey(), -entry.getLongValue());
            order = removeLast(order, entry.getKey(), entry.getLongValue());
        }
        for (var iterator = Object2LongMaps.fastIterator(counts); iterator.hasNext(); ) {
            if (iterator.next().getLongValue() == 0) iterator.remove();
        }
        var candidate = original.withContents(original.usedItems(), original.emittedItems(), original.missingItems(), counts, calculation);
        candidate.recordDispatchOrder(order);
        var analysis = CraftingOrderReplay.analyze(candidate, order, calculation);
        if (analysis == null) return null;
        var required = new Object2ObjectOpenHashMap<AEKey, BigInteger>();
        analysis.required().forEach((key, amount) -> required.put(key, BigInteger.valueOf(amount)));
        for (var iterator = Object2ObjectMaps.fastIterator(targets); iterator.hasNext(); ) {
            var entry = iterator.next();
            required.merge(entry.getKey(), entry.getValue().subtract(analysis.delta().getOrDefault(entry.getKey(), BigInteger.ZERO))
                                                .max(BigInteger.ZERO), BigInteger::max);
        }
        var used = KeyCounter.checked();
        var missing = KeyCounter.checked();
        for (var iterator = Object2ObjectMaps.fastIterator(required); iterator.hasNext(); ) {
            var entry = iterator.next();
            var key = entry.getKey();
            var unit = BigInteger.valueOf(Math.max(1, units.getLong(key)));
            var need = entry.getValue().add(unit.subtract(BigInteger.ONE)).divide(unit).multiply(unit);
            var supplied = BigInteger.valueOf(original.usedItems().get(key)).add(BigInteger.valueOf(original.missingItems().get(key)))
                                     .add(BigInteger.valueOf(original.emittedItems().get(key)));
            if (need.compareTo(supplied) > 0) return null;
            long extracted = need.subtract(BigInteger.valueOf(original.emittedItems().get(key))).max(BigInteger.ZERO).longValueExact();
            long stocked = Math.min(extracted, original.usedItems().get(key));
            if (stocked > 0) used.add(key, stocked);
            if (extracted > stocked) missing.add(key, extracted - stocked);
        }
        // Each material's used and missing amounts are bounded by the original plan separately.
        var result = original.withContents(used, original.emittedItems(), missing, counts, calculation);
        result.recordDispatchOrder(order);
        result.recordRequiredItems(analysis.required());
        return result;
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
