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
        var flow = new Flow();
        var counts = new Object2LongOpenHashMap<IPatternDetails>();
        var crafts = new Object2ObjectOpenHashMap<IPatternDetails, Flow>();
        for (var batch : order) {
            if (!batch.ordered() && !independent(batch.steps())) return null;
            var pass = new Flow();
            for (var step : batch.steps()) {
                calculation.handlePausing();
                var pattern = step.pattern();
                if (pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern)) return null;
                var craft = crafts.get(pattern);
                if (craft == null) {
                    craft = new Flow();
                    for (var input : pattern.getInputs()) {
                        var options = input.possibleInputs();
                        if (options.length == 0) return null;
                        if (options.length > 1 && plan instanceof CraftingPlan concrete
                            && concrete.inputAllocations().containsKey(pattern)) return null;
                        var amount = BigInteger.valueOf(options[0].amount()).multiply(BigInteger.valueOf(input.getMultiplier()));
                        craft.peak.merge(options[0].what(), amount, BigInteger::add);
                        craft.delta.merge(options[0].what(), amount.negate(), BigInteger::add);
                        var remaining = input.getRemainingKey(options[0].what());
                        if (remaining != null) craft.delta.merge(remaining,
                            BigInteger.valueOf(input.getMultiplier()), BigInteger::add);
                    }
                    for (var output : pattern.getOutputs())
                        craft.delta.merge(output.what(), BigInteger.valueOf(output.amount()), BigInteger::add);
                    crafts.put(pattern, craft);
                }
                pass.append(craft, step.crafts());
                long amount = Math.multiplyExact(step.crafts(), batch.repetitions());
                counts.put(pattern, Math.addExact(counts.getLong(pattern), amount));
            }
            flow.append(pass, batch.repetitions());
        }
        if (!counts.equals(plan.patternTimes())) return null;
        var supplied = new Object2ObjectOpenHashMap<AEKey, BigInteger>();
        for (var counter : List.of(plan.usedItems(), plan.emittedItems(), plan.missingItems())) {
            counter.forEach((key, amount) -> supplied.merge(key, BigInteger.valueOf(amount), BigInteger::add));
        }
        var required = KeyCounter.checked();
        for (var iterator = Object2ObjectMaps.fastIterator(flow.peak); iterator.hasNext(); ) {
            var entry = iterator.next();
            var need = entry.getValue().max(BigInteger.ZERO);
            if (need.compareTo(supplied.getOrDefault(entry.getKey(), BigInteger.ZERO)) > 0) return null;
            if (need.signum() > 0) required.add(entry.getKey(), need.longValueExact());
        }
        var output = plan.finalOutput();
        var produced = supplied.getOrDefault(output.what(), BigInteger.ZERO).add(flow.delta.getOrDefault(output.what(), BigInteger.ZERO));
        return produced.compareTo(BigInteger.valueOf(output.amount())) >= 0
            ? new Analysis(required, Object2ObjectMaps.unmodifiable(flow.delta)) : null;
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

        void append(Flow next, long times) {
            var repeats = BigInteger.valueOf(times);
            // Each repetition starts at the previous one's final inventory. Net losses increase the last
            // repetition's peak; net gains leave the first repetition as the strictest requirement.
            for (var iterator = Object2ObjectMaps.fastIterator(next.peak); iterator.hasNext(); ) {
                var entry = iterator.next();
                var key = entry.getKey();
                var amount = entry.getValue();
                var loss = next.delta.getOrDefault(key, BigInteger.ZERO).negate().max(BigInteger.ZERO);
                var need = amount.add(loss.multiply(repeats.subtract(BigInteger.ONE)))
                                 .subtract(this.delta.getOrDefault(key, BigInteger.ZERO));
                this.peak.merge(key, need, BigInteger::max);
            }
            for (var iterator = Object2ObjectMaps.fastIterator(next.delta); iterator.hasNext(); ) {
                var entry = iterator.next();
                this.delta.merge(entry.getKey(), entry.getValue().multiply(repeats), BigInteger::add);
            }
        }
    }
}
