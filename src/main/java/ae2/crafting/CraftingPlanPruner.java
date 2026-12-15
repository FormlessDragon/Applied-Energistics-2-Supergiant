package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.crafting.planning.FrozenPatternCounts;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.KeyCounter;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.api.stacks.GenericStack;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;

import java.math.BigInteger;
import java.util.Iterator;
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
        private enum Phase { START, STOCK, NETS, INPUT, OUTPUT, BALANCE, TARGETS, REDUCE, LIMIT, APPLY, COMBINED, SINGLE }

        private final CraftingPlan plan;
        private final CraftingCalculation calculation;
        private final Object2ObjectOpenHashMap<AEKey, BigInteger> balance = new Object2ObjectOpenHashMap<>();
        private final Object2ObjectOpenHashMap<IPatternDetails, Object2ObjectMap<AEKey, BigInteger>> nets =
            new Object2ObjectOpenHashMap<>();
        private final AEKey2LongMap units = new AEKey2LongMap.OpenHashMap();
        private final Object2ObjectOpenHashMap<AEKey, BigInteger> targets = new Object2ObjectOpenHashMap<>();
        private final Object2LongLinkedOpenHashMap<IPatternDetails> removals = new Object2LongLinkedOpenHashMap<>();
        private final Iterator<Iterator<Object2LongMap.Entry<AEKey>>> counters;
        private java.util.Iterator<Object2LongMap.Entry<AEKey>> stock;
        private java.util.Iterator<Object2LongMap.Entry<IPatternDetails>> patterns;
        private Phase phase = Phase.START;
        private int round, trials = 1;
        private boolean changed;
        private Removal trial;
        private IPatternDetails pattern;
        private IPatternDetails.IInput[] inputs;
        private int slot;
        private Iterator<GenericStack> outputs;
        private Object2ObjectMap<AEKey, BigInteger> net;
        private Iterator<Object2ObjectMap.Entry<AEKey, BigInteger>> deltas;
        private long count;
        private final java.util.Set<IPatternDetails> producers = new java.util.HashSet<>();

        Cursor(CraftingPlan plan, CraftingCalculation calculation) {
            this.plan = plan;
            this.calculation = calculation;
            counters = List.of(plan.usedEntries(), plan.missingEntries(), plan.emittedEntries()).iterator();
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
                    } else if (counters.hasNext()) stock = counters.next();
                    else {
                        phase = Phase.NETS;
                        patterns = Object2LongMaps.fastIterator(plan.patternTimes());
                    }
                }
                case NETS -> {
                    if (!patterns.hasNext()) {
                        stock = plan.recursiveReserveTargets().iterator();
                        phase = Phase.TARGETS;
                        break;
                    }
                    var entry = patterns.next();
                    pattern = entry.getKey();
                    if (pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern)) return plan;
                    count = entry.getLongValue();
                    inputs = pattern.getInputs();
                    slot = 0;
                    net = new Object2ObjectOpenHashMap<>();
                    phase = Phase.INPUT;
                }
                case INPUT -> {
                    if (slot == inputs.length) {
                        outputs = pattern.getOutputs().iterator();
                        phase = Phase.OUTPUT;
                        break;
                    }
                    var input = inputs[slot++];
                    var options = input.possibleInputs();
                    if (options.length != 1) return plan;
                    var first = options[0];
                    var amount = BigInteger.valueOf(first.amount()).multiply(BigInteger.valueOf(input.getMultiplier()));
                    net.merge(first.what(), amount.negate(), BigInteger::add);
                    long previous = units.getLong(first.what());
                    units.put(first.what(), previous == 0 ? first.amount() : gcd(previous, first.amount()));
                    var returned = input.getRemainingKey(first.what());
                    if (returned != null) net.merge(returned, BigInteger.valueOf(input.getMultiplier()), BigInteger::add);
                }
                case OUTPUT -> {
                    if (outputs.hasNext()) {
                        var output = outputs.next();
                        net.merge(output.what(), BigInteger.valueOf(output.amount()), BigInteger::add);
                        if (output.what().equals(plan.finalOutput().what())) producers.add(pattern);
                    } else {
                        nets.put(pattern, net);
                        deltas = Object2ObjectMaps.fastIterator(net);
                        phase = Phase.BALANCE;
                    }
                }
                case BALANCE, APPLY -> {
                    if (deltas.hasNext()) {
                        var change = deltas.next();
                        balance.merge(change.getKey(), change.getValue().multiply(BigInteger.valueOf(count)), BigInteger::add);
                    } else phase = phase == Phase.BALANCE ? Phase.NETS : Phase.REDUCE;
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
                    if (patterns.hasNext()) {
                        var entry = patterns.next();
                        pattern = entry.getKey();
                        if (producers.contains(pattern) || !removals.containsKey(pattern)
                            && removals.size() >= MAX_CHANGED_PATTERNS) break;
                        count = entry.getLongValue() - removals.getLong(pattern);
                        net = nets.get(pattern);
                        deltas = Object2ObjectMaps.fastIterator(net);
                        phase = Phase.LIMIT;
                    }
                    else if (changed && ++round < MAX_ROUNDS) {
                        changed = false;
                        patterns = Object2LongMaps.fastIterator(plan.patternTimes());
                    } else phase = Phase.COMBINED;
                }
                case LIMIT -> {
                    if (count <= 0) phase = Phase.REDUCE;
                    else if (deltas.hasNext()) {
                        var change = deltas.next();
                        if (change.getValue().signum() <= 0) break;
                        var spare = balance.getOrDefault(change.getKey(), BigInteger.ZERO)
                            .subtract(targets.getOrDefault(change.getKey(), BigInteger.ZERO)).max(BigInteger.ZERO);
                        count = spare.divide(change.getValue()).min(BigInteger.valueOf(count)).longValueExact();
                    } else {
                        removals.addTo(pattern, count);
                        count = -count;
                        changed = true;
                        deltas = Object2ObjectMaps.fastIterator(net);
                        phase = Phase.APPLY;
                    }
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

        /** A proposal owns its schedule and stock until every delivery is certified. */
        private final class Removal {
            final FrozenPatternCounts.Builder counts = new FrozenPatternCounts.Builder(plan.patternTimes().size());
            final Object2LongMap<IPatternDetails> reductions;
            CraftingPlan.Revision revision;
            CraftingPlan candidate;
            final Iterator<Object2LongMap.Entry<IPatternDetails>> original = Object2LongMaps.fastIterator(plan.patternTimes());
            ScheduleEdit edit;
            final java.util.Iterator<Object2LongMap.Entry<IPatternDetails>> changes;
            List<CraftingDispatchOrder.Batch> order = plan.dispatchOrder();
            CraftingOrderReplay.Cursor replay;
            final Object2ObjectOpenHashMap<AEKey, BigInteger> required = new Object2ObjectOpenHashMap<>();
            java.util.Iterator<Object2LongMap.Entry<AEKey>> peaks;
            java.util.Iterator<Object2ObjectMap.Entry<AEKey, BigInteger>> goals, needs;
            final KeyCounter used = KeyCounter.checked(), missing = KeyCounter.checked();
            CraftingPlan result;

            Removal(Object2LongMap<IPatternDetails> removals) {
                reductions = removals;
                changes = Object2LongMaps.fastIterator(removals);
            }

            boolean advance() {
                if (original.hasNext()) {
                    var entry = original.next();
                    long remaining = entry.getLongValue() - reductions.getLong(entry.getKey());
                    if (remaining > 0) counts.put(entry.getKey(), remaining);
                } else if (edit != null) {
                    if (!edit.advance()) return false;
                    order = edit.reversed.reversed();
                    edit = null;
                } else if (changes.hasNext()) {
                    var entry = changes.next();
                    var pattern = entry.getKey();
                    edit = new ScheduleEdit(order, pattern, entry.getLongValue());
                } else if (replay == null) {
                    if (revision == null) revision = plan.new Revision(null, null, null, counts.freeze(), calculation);
                    candidate = revision.advance();
                    if (candidate == null) return false;
                    revision = null;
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
                    var supplied = BigInteger.valueOf(plan.usedAmount(key)).add(BigInteger.valueOf(plan.missingAmount(key)))
                                             .add(BigInteger.valueOf(plan.emittedAmount(key)));
                    if (need.compareTo(supplied) > 0) return true;
                    long extracted = need.subtract(BigInteger.valueOf(plan.emittedAmount(key))).max(BigInteger.ZERO).longValueExact();
                    long stocked = Math.min(extracted, plan.usedAmount(key));
                    if (stocked > 0) used.add(key, stocked);
                    if (extracted > stocked) missing.add(key, extracted - stocked);
                } else {
                    if (revision == null) revision = candidate.new Revision(used, null, missing, candidate.patternTimes(), calculation);
                    result = revision.advance();
                    if (result == null) return false;
                    result.recordDispatchOrder(order);
                    result.recordRequiredItems(replay.result.required());
                    return true;
                }
                return false;
            }
        }
    }

    /** Walk the certificate backwards without expanding repetitions or mutating a shared batch. */
    static final class ScheduleEdit {
        final List<CraftingDispatchOrder.Batch> reversed = new java.util.ArrayList<>();
        private final List<CraftingDispatchOrder.Batch> order;
        private final IPatternDetails pattern;
        private int index, position;
        private long crafts, perRepeat, full, partial, prefix;
        private CraftingDispatchOrder.Batch batch;
        private List<CraftingDispatchOrder.Step> whole, tail;

        ScheduleEdit(List<CraftingDispatchOrder.Batch> order, IPatternDetails pattern, long crafts) {
            this.order = order;
            this.pattern = pattern;
            this.crafts = crafts;
            index = order.size();
        }

        boolean advance() {
            if (batch == null) {
                if (index == 0) {
                    if (crafts != 0) throw new IllegalStateException("Missing certified crafts to remove");
                    return true;
                }
                var next = order.get(--index);
                if (crafts == 0) reversed.add(next);
                else {
                    batch = next;
                    position = 0;
                    perRepeat = 0;
                }
            } else if (whole == null) {
                if (position < batch.steps().size()) {
                    var step = batch.steps().get(position++);
                    if (step.pattern().equals(pattern)) perRepeat = Math.addExact(perRepeat, step.crafts());
                } else if (perRepeat == 0) {
                    reversed.add(batch);
                    batch = null;
                } else {
                    long removed = Math.min(crafts, Math.multiplyExact(perRepeat, batch.repetitions()));
                    crafts -= removed;
                    full = removed / perRepeat;
                    partial = removed % perRepeat;
                    prefix = batch.repetitions() - full - (partial == 0 ? 0 : 1);
                    whole = new java.util.ArrayList<>();
                    tail = partial == 0 ? null : new java.util.ArrayList<>();
                }
            } else if (position > 0) {
                var step = batch.steps().get(--position);
                if (!step.pattern().equals(pattern)) whole.add(step);
                else if (tail != null && partial > 0) {
                    long removed = Math.min(partial, step.crafts());
                    partial -= removed;
                    if (removed == step.crafts()) return false;
                    step = new CraftingDispatchOrder.Step(pattern, step.crafts() - removed);
                }
                if (tail != null) tail.add(step);
            } else {
                if (full > 0 && !whole.isEmpty()) reversed.add(new CraftingDispatchOrder.Batch(whole.reversed(), full, true));
                if (tail != null) reversed.add(new CraftingDispatchOrder.Batch(tail.reversed(), 1, true));
                if (prefix > 0) reversed.add(new CraftingDispatchOrder.Batch(batch.steps(), prefix, true));
                batch = null;
                whole = tail = null;
            }
            return false;
        }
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
