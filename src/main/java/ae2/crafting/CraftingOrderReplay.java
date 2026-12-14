package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyCounter;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.util.CollectionLoops;

import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import org.jetbrains.annotations.Nullable;

import java.math.BigInteger;
import java.util.List;
import java.util.Iterator;
import java.util.Map;
import ae2.api.stacks.GenericStack;
import it.unimi.dsi.fastutil.objects.Object2LongMap;

/**
 * Validates a compressed exact-input schedule by its net changes and maximum initial stock requirement.
 */
final class CraftingOrderReplay {
    static @Nullable KeyCounter requiredStock(ICraftingPlan plan, List<CraftingDispatchOrder.Batch> order,
                                              CraftingCalculation calculation) throws InterruptedException {
        var analysis = analyze(plan, order, calculation);
        return analysis == null ? null : analysis.required();
    }

    static @Nullable Analysis analyze(ICraftingPlan plan, List<CraftingDispatchOrder.Batch> order,
                                      CraftingCalculation calculation) throws InterruptedException {
        var cursor = new Cursor(plan, order);
        while (!cursor.advance()) calculation.handlePausing();
        return cursor.result;
    }

    /** Batch repetitions are applied algebraically. Every peak is checked against the pre-batch delta. */
    static final class Cursor {
        enum Phase { BATCH, STEP, INPUT, OUTPUT, COUNT, SUPPLY, PEAK, DELIVER }
        final ICraftingPlan plan;
        final Iterator<CraftingDispatchOrder.Batch> batches;
        final Flow flow = new Flow();
        final Object2LongOpenHashMap<IPatternDetails> counts = new Object2LongOpenHashMap<>();
        final Object2ObjectOpenHashMap<IPatternDetails, Flow> crafts = new Object2ObjectOpenHashMap<>();
        final Object2ObjectOpenHashMap<AEKey, BigInteger> supplied = new Object2ObjectOpenHashMap<>();
        final KeyCounter required = KeyCounter.checked();
        final Iterator<KeyCounter> counters;
        final ObjectOpenHashSet<AEKey> inputs = new ObjectOpenHashSet<>(), outputs = new ObjectOpenHashSet<>();
        Iterator<Object2LongMap.Entry<AEKey>> stock;
        Iterator<Map.Entry<AEKey, BigInteger>> peaks;
        Iterator<GenericStack> deliveries;
        Iterator<IPatternDetails> patterns;
        CraftingDispatchOrder.Batch batch;
        CraftingDispatchOrder.Step step;
        Phase phase = Phase.BATCH;
        int position, slot;
        Flow pass, craft;
        Append append;
        Analysis result;

        Cursor(ICraftingPlan plan, List<CraftingDispatchOrder.Batch> order) {
            this.plan = plan;
            batches = order.iterator();
            counters = List.of(plan.usedItems(), plan.emittedItems(), plan.missingItems()).iterator();
        }

        boolean advance() {
            if (append != null) {
                if (append.advance()) append = null;
                return false;
            }
            switch (phase) {
                case BATCH -> {
                    if (!batches.hasNext()) {
                        if (counts.size() != plan.patternTimes().size()) return true;
                        patterns = counts.keySet().iterator();
                        phase = Phase.COUNT;
                        break;
                    }
                    batch = batches.next();
                    position = 0;
                    pass = new Flow();
                    inputs.clear();
                    outputs.clear();
                    phase = Phase.STEP;
                }
                case STEP -> {
                    if (position == batch.steps().size()) {
                        append = new Append(flow, pass, batch.repetitions());
                        phase = Phase.BATCH;
                        break;
                    }
                    step = batch.steps().get(position++);
                    var pattern = step.pattern();
                    if (pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern)
                        || !batch.ordered() && !pattern.supportsStaticExecution()) return true;
                    long amount = Math.multiplyExact(step.crafts(), batch.repetitions());
                    counts.put(pattern, Math.addExact(counts.getLong(pattern), amount));
                    craft = batch.ordered() ? crafts.get(pattern) : null;
                    if (craft != null) append = new Append(pass, craft, step.crafts());
                    else {
                        craft = new Flow();
                        slot = 0;
                        phase = Phase.INPUT;
                    }
                }
                case INPUT -> {
                    var slots = step.pattern().getInputs();
                    if (slot == slots.length) {
                        slot = 0;
                        phase = Phase.OUTPUT;
                        break;
                    }
                    var input = slots[slot++];
                    var options = input.possibleInputs();
                    if (options.length == 0 || options.length > 1 && (!batch.ordered() || plan instanceof CraftingPlan concrete
                        && concrete.inputAllocations().containsKey(step.pattern()))) return true;
                    var key = options[0].what();
                    var remaining = input.getRemainingKey(key);
                    if (!batch.ordered()) {
                        if (remaining != null || outputs.contains(key)) return true;
                        inputs.add(key);
                    }
                    var amount = BigInteger.valueOf(options[0].amount()).multiply(BigInteger.valueOf(input.getMultiplier()));
                    craft.peak.merge(key, amount, BigInteger::add);
                    craft.delta.merge(key, amount.negate(), BigInteger::add);
                    if (remaining != null) craft.delta.merge(remaining, BigInteger.valueOf(input.getMultiplier()), BigInteger::add);
                }
                case OUTPUT -> {
                    var made = step.pattern().getOutputs();
                    if (slot == made.size()) {
                        crafts.put(step.pattern(), craft);
                        append = new Append(pass, craft, step.crafts());
                        phase = Phase.STEP;
                        break;
                    }
                    var output = made.get(slot++);
                    if (!batch.ordered()) {
                        if (inputs.contains(output.what())) return true;
                        outputs.add(output.what());
                    }
                    craft.delta.merge(output.what(), BigInteger.valueOf(output.amount()), BigInteger::add);
                }
                case COUNT -> {
                    if (!patterns.hasNext()) phase = Phase.SUPPLY;
                    else {
                        var pattern = patterns.next();
                        if (!plan.patternTimes().containsKey(pattern)
                            || counts.getLong(pattern) != plan.patternTimes().getLong(pattern)) return true;
                    }
                }
                case SUPPLY -> {
                    if (stock != null && stock.hasNext()) {
                        var entry = stock.next();
                        supplied.merge(entry.getKey(), BigInteger.valueOf(entry.getLongValue()), BigInteger::add);
                    } else if (counters.hasNext()) stock = counters.next().iterator();
                    else {
                        peaks = flow.peak.entrySet().iterator();
                        phase = Phase.PEAK;
                    }
                }
                case PEAK -> {
                    if (!peaks.hasNext()) {
                        deliveries = CraftingPlan.deliveries(plan).iterator();
                        phase = Phase.DELIVER;
                        break;
                    }
                    var entry = peaks.next();
                    var need = entry.getValue().max(BigInteger.ZERO);
                    if (need.compareTo(supplied.getOrDefault(entry.getKey(), BigInteger.ZERO)) > 0) return true;
                    if (need.signum() > 0) required.add(entry.getKey(), need.longValueExact());
                }
                case DELIVER -> {
                    if (!deliveries.hasNext()) {
                        result = new Analysis(required, Object2ObjectMaps.unmodifiable(flow.delta));
                        return true;
                    }
                    var output = deliveries.next();
                    var produced = supplied.getOrDefault(output.what(), BigInteger.ZERO)
                        .add(flow.delta.getOrDefault(output.what(), BigInteger.ZERO));
                    if (produced.compareTo(BigInteger.valueOf(output.amount())) < 0) return true;
                }
            }
            return false;
        }
    }

    /**
     * An unordered block must not produce any key that any of its steps consumes.
     */
    static boolean independent(List<CraftingDispatchOrder.Step> steps) {
        var inputs = new ObjectOpenHashSet<AEKey>();
        for (int i = 0, size = steps.size(); i < size; i++) {
            var pattern = steps.get(i).pattern();
            if (!pattern.supportsStaticExecution() || pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern))
                return false;
            for (var input : pattern.getInputs()) {
                var options = input.possibleInputs();
                if (options.length != 1 || input.getRemainingKey(options[0].what()) != null) return false;
                inputs.add(options[0].what());
            }
        }
        for (int i = 0, size = steps.size(); i < size; i++) {
            var outputs = steps.get(i).pattern().getOutputs();
            if (CollectionLoops.anyMatch(outputs, output -> inputs.contains(output.what()))) return false;
        }
        return true;
    }

    record Analysis(KeyCounter required, Object2ObjectMap<AEKey, BigInteger> delta) {
    }

    private static final class Flow {
        final Object2ObjectMap<AEKey, BigInteger> delta = new Object2ObjectOpenHashMap<>();
        final Object2ObjectMap<AEKey, BigInteger> peak = new Object2ObjectOpenHashMap<>();

    }

    private static final class Append {
        final Flow target, next;
        final BigInteger repeats;
        final Iterator<Map.Entry<AEKey, BigInteger>> peaks, changes;

        Append(Flow target, Flow next, long times) {
            this.target = target;
            this.next = next;
            repeats = BigInteger.valueOf(times);
            peaks = next.peak.entrySet().iterator();
            changes = next.delta.entrySet().iterator();
        }

        boolean advance() {
            if (peaks.hasNext()) {
                var entry = peaks.next();
                var key = entry.getKey();
                var loss = next.delta.getOrDefault(key, BigInteger.ZERO).negate().max(BigInteger.ZERO);
                var need = entry.getValue().add(loss.multiply(repeats.subtract(BigInteger.ONE)))
                    .subtract(target.delta.getOrDefault(key, BigInteger.ZERO));
                target.peak.merge(key, need, BigInteger::max);
            } else if (changes.hasNext()) {
                var entry = changes.next();
                target.delta.merge(entry.getKey(), entry.getValue().multiply(repeats), BigInteger::add);
            } else return true;
            return false;
        }
    }
}
