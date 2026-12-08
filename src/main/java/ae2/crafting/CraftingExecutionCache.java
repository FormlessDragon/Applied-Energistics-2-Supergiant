package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.helpers.patternprovider.PseudoPatternDetails;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import org.jetbrains.annotations.Nullable;

import java.util.AbstractList;
import java.util.List;
import java.util.RandomAccess;

/**
 * Bounded, grid-local proofs. Recipe selection always precedes lookup; supply is checked on every hit.
 */
final class CraftingExecutionCache {
    static final Object CACHE_KEY = new Object();
    private static final long MAX_BYTES = 32L * 1024 * 1024;
    private static final int MAX_ENTRIES = 8;
    private final ObjectArrayList<Proof> proofs = new ObjectArrayList<>();
    private long retainedBytes;

    synchronized boolean apply(CraftingPlan plan, CraftingCalculation calculation) {
        Object[] elements = proofs.elements();
        for (int i = 0, size = proofs.size(); i < size; i++) {
            var proof = (Proof) elements[i];
            if (!proof.matches(plan, calculation) || !proof.suppliedBy(plan)) continue;
            plan.recordCachedDispatchOrder(proof.order);
            // A required-items result belongs to this proof, never a mutable counter borrowed from another plan.
            var required = KeyCounter.checked();
            proof.required.forEachEntry(required::add);
            plan.recordRequiredItems(required);
            proofs.remove(i);
            proofs.add(proof);
            return true;
        }
        return false;
    }

    void remember(CraftingPlan plan, CraftingCalculation calculation) throws InterruptedException {
        try {
            rememberChecked(plan, calculation);
        } catch (ArithmeticException unusableLongProof) {
            // A proof exceeding long arithmetic cannot be reused; keep the uncached plan.
        }
    }

    private void rememberChecked(CraftingPlan plan, CraftingCalculation calculation) throws InterruptedException {
        if (plan.dispatchOrder().isEmpty() || !plan.inputAllocations().isEmpty()
            || !plan.remainderAllocations().isEmpty()) return;
        var shapes = new ObjectArrayList<Shape>();
        var counts = new Reference2LongOpenHashMap<IPatternDetails>();
        var flows = new Reference2ObjectOpenHashMap<IPatternDetails, CraftingFlow>();
        var index = new CraftingFlow.Index();
        for (var iterator = Object2LongMaps.fastIterator(plan.patternTimes()); iterator.hasNext(); ) {
            var entry = iterator.next();
            var shape = Shape.capture(entry.getKey());
            if (shape == null || entry.getLongValue() <= 0) return;
            shapes.add(shape);
            counts.put(entry.getKey(), entry.getLongValue());
            var delta = new AEKey2LongMap.CheckedOpenHashMap();
            var peak = KeyCounter.checked();
            for (int i = 0; i < shape.inputs.length; i++) {
                var stack = shape.inputs[i];
                long amount = KeyAmounts.multiply(stack.what(), stack.amount(), shape.multipliers[i]);
                delta.addTo(stack.what(), -amount);
                peak.add(stack.what(), amount);
            }
            for (var stack : shape.outputs) delta.addTo(stack.what(), stack.amount());
            flows.put(shape.pattern, CraftingFlow.of(index, delta, peak));
        }
        var totalFlow = new CraftingFlow.Builder(index);
        var pass = new CraftingFlow.Builder(index);
        var actualCounts = new Reference2LongOpenHashMap<IPatternDetails>();
        var order = plan.dispatchOrder();
        var encoded = new EncodedOrder(order, calculation);
        long bytes = 128L + 96L * counts.size() + 64L * index.keys.size() + encoded.bytes();
        if (bytes > MAX_BYTES) return;
        for (int b = 0, batches = order.size(); b < batches; b++) {
            calculation.handlePausing();
            var batch = order.get(b);
            if (!batch.ordered() && !CraftingOrderReplay.independent(batch.steps())) return;
            pass.clear();
            var steps = batch.steps();
            for (int s = 0, size = steps.size(); s < size; s++) {
                calculation.handlePausing();
                var step = steps.get(s);
                var flow = flows.get(step.pattern());
                if (flow == null) return;
                pass.append(flow, step.crafts());
                long count = Math.multiplyExact(step.crafts(), batch.repetitions());
                actualCounts.put(step.pattern(), Math.addExact(actualCounts.getLong(step.pattern()), count));
            }
            totalFlow.append(pass, batch.repetitions());
        }
        var total = totalFlow.freeze();
        Object[] materials = index.keys.elements();
        if (!counts.equals(actualCounts) || bytes > MAX_BYTES) return;
        var required = new AEKey2LongMap.CheckedOpenHashMap();
        var change = new AEKey2LongMap.CheckedOpenHashMap();
        var maximumRise = new AEKey2LongMap.CheckedOpenHashMap();
        for (int i = 0; i < total.keys.length; i++) {
            var key = (AEKey) materials[total.keys[i]];
            if (total.peak[i] > 0) required.put(key, total.peak[i]);
            if (total.delta[i] != 0) change.put(key, total.delta[i]);
            if (total.rise[i] > 0) maximumRise.put(key, total.rise[i]);
        }
        var proof = new Proof(calculation.getLevel(), calculation.executionSession(), calculation.getRecursiveIngredientReserveAmount(),
            plan.finalOutput(), shapes.toArray(Shape[]::new), counts, required, change, maximumRise, encoded, bytes);
        if (!proof.suppliedBy(plan)) return;
        synchronized (this) {
            int count = proofs.size();
            while (count > 0 && (count >= MAX_ENTRIES || retainedBytes + bytes > MAX_BYTES)) {
                retainedBytes -= proofs.removeFirst().bytes;
                count--;
            }
            proofs.add(proof);
            retainedBytes += bytes;
        }
    }

    private record Proof(Object world, long session, long reservePolicy, GenericStack output, Shape[] shapes,
                         Reference2LongOpenHashMap<IPatternDetails> counts, AEKey2LongMap required,
                         AEKey2LongMap delta, AEKey2LongMap rise, EncodedOrder order, long bytes) {
        boolean matches(CraftingPlan plan, CraftingCalculation calculation) {
            if (world != calculation.getLevel() || session != calculation.executionSession()
                || reservePolicy != calculation.getRecursiveIngredientReserveAmount()
                || !output.equals(plan.finalOutput()) || counts.size() != plan.patternTimes().size()
                || !plan.inputAllocations().isEmpty() || !plan.remainderAllocations().isEmpty()) return false;
            for (var iterator = Object2LongMaps.fastIterator(plan.patternTimes()); iterator.hasNext(); ) {
                var entry = iterator.next();
                if (entry.getLongValue() <= 0 || entry.getLongValue() != counts.getLong(entry.getKey())) return false;
            }
            for (var shape : shapes) if (!shape.matches()) return false;
            return true;
        }

        boolean suppliedBy(CraftingPlan plan) {
            var stock = new AEKey2LongMap.CheckedOpenHashMap();
            plan.usedItems().forEach(stock::addTo);
            plan.missingItems().forEach(stock::addTo);
            plan.emittedItems().forEach(stock::addTo);
            for (var iterator = Object2LongMaps.fastIterator(required); iterator.hasNext(); ) {
                var entry = iterator.next();
                if (stock.getLong(entry.getKey()) < entry.getLongValue()) return false;
            }
            for (var iterator = Object2LongMaps.fastIterator(stock); iterator.hasNext(); )
                if (iterator.next().getLongValue() < 0) return false;
            for (var iterator = Object2LongMaps.fastIterator(rise); iterator.hasNext(); ) {
                var entry = iterator.next();
                if (stock.getLong(entry.getKey()) > Long.MAX_VALUE - entry.getLongValue()) return false;
            }
            var output = plan.finalOutput();
            try {
                if (KeyAmounts.add(output.what(), stock.getLong(output.what()), delta.getLong(output.what())) < output.amount())
                    return false;

            } catch (ArithmeticException invalidSupply) {
                return false;
            }
            return true;
        }
    }

    static final class EncodedOrder extends AbstractList<CraftingDispatchOrder.Batch> implements RandomAccess {
        private final CraftingDispatchOrder.Step[] table;
        private final int[] steps, offsets;
        private final long[] repetitions;
        private final CraftingDispatchOrder.Batch[] batches;

        EncodedOrder(List<CraftingDispatchOrder.Batch> order, CraftingCalculation calculation) throws InterruptedException {
            int batches = order.size();
            offsets = new int[batches + 1];
            repetitions = new long[batches];
            var ordered = new boolean[batches];
            var indices = new Object2IntOpenHashMap<CraftingDispatchOrder.Step>();
            indices.defaultReturnValue(-1);
            var unique = new ObjectArrayList<CraftingDispatchOrder.Step>();
            var encoded = new IntArrayList();
            for (int i = 0; i < batches; i++) {
                var batch = order.get(i);
                var list = batch.steps();
                offsets[i] = encoded.size();
                repetitions[i] = batch.repetitions();
                ordered[i] = batch.ordered();
                for (int s = 0, size = list.size(); s < size; s++) {
                    calculation.handlePausing();
                    var step = list.get(s);
                    int id = indices.getInt(step);
                    if (id < 0) {
                        id = unique.size();
                        indices.put(step, id);
                        unique.add(step);
                    }
                    encoded.add(id);
                }
            }
            offsets[batches] = encoded.size();
            steps = encoded.toIntArray();
            table = unique.toArray(CraftingDispatchOrder.Step[]::new);
            this.batches = new CraftingDispatchOrder.Batch[batches];
            for (int b = 0; b < batches; b++) {
                calculation.handlePausing();
                this.batches[b] = new CraftingDispatchOrder.Batch(
                    new CraftingDispatchOrder.PackedSteps(table, steps, offsets[b], offsets[b + 1]), repetitions[b], ordered[b]);
            }
        }

        long bytes() {
            return 128L + 64L * table.length + 4L * steps.length + 4L * offsets.length + 96L * repetitions.length;
        }

        @Override
        public int size() {
            return batches.length;
        }

        @Override
        public CraftingDispatchOrder.Batch get(int index) {
            return batches[index];
        }
    }

    private record Shape(IPatternDetails pattern, GenericStack[] inputs, long[] multipliers, GenericStack[] outputs) {
        static @Nullable Shape capture(IPatternDetails pattern) {
            if (!pattern.supportsStaticExecution() || pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern))
                return null;
            var slots = pattern.getInputs();
            var inputs = new GenericStack[slots.length];
            long[] multipliers = new long[slots.length];
            for (int i = 0; i < slots.length; i++) {
                var options = slots[i].possibleInputs();
                if (options.length != 1 || slots[i].getRemainingKey(options[0].what()) != null) return null;
                inputs[i] = options[0];
                multipliers[i] = slots[i].getMultiplier();
                if (inputs[i].amount() <= 0 || multipliers[i] <= 0) return null;
            }
            var outputs = pattern.getOutputs().toArray(GenericStack[]::new);
            for (var output : outputs) if (output.amount() <= 0) return null;
            return new Shape(pattern, inputs, multipliers, outputs);
        }

        boolean matches() {
            if (!pattern.supportsStaticExecution()) return false;
            var slots = pattern.getInputs();
            if (slots.length != inputs.length) return false;
            for (int i = 0; i < slots.length; i++) {
                var options = slots[i].possibleInputs();
                if (options.length != 1 || !inputs[i].equals(options[0]) || multipliers[i] != slots[i].getMultiplier()
                    || slots[i].getRemainingKey(options[0].what()) != null) return false;
            }
            var current = pattern.getOutputs();
            if (current.size() != outputs.length) return false;
            if (current instanceof ObjectArrayList<?> list) {
                Object[] elements = list.elements();
                for (int i = 0; i < outputs.length; i++) if (!outputs[i].equals(elements[i])) return false;
            } else if (current instanceof RandomAccess) {
                for (int i = 0; i < outputs.length; i++) if (!outputs[i].equals(current.get(i))) return false;
            } else {
                var iterator = current.iterator();
                for (var output : outputs) if (!output.equals(iterator.next())) return false;
            }
            return true;
        }
    }
}
