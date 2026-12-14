package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.helpers.patternprovider.PseudoPatternDetails;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2ObjectLinkedOpenHashMap;
import org.jetbrains.annotations.Nullable;

import java.math.BigInteger;
import java.util.RandomAccess;

/**
 * Stock-independent exact recipe metadata, shared only by explicitly immutable pattern instances.
 */
public final class CraftingPatternStructure {
    static final Object CACHE_KEY = new Object();
    final KeyCounter inputs = KeyCounter.checked(), produced = KeyCounter.checked();
    final AEKey2LongMap delta = new AEKey2LongMap.CheckedOpenHashMap();
    final boolean nonGrowing;
    final int retainedSlots;
    private final IPatternDetails pattern;
    private final GenericStack[] slots, outputs;
    private final long[] multipliers;

    private CraftingPatternStructure(IPatternDetails pattern, GenericStack[] slots, long[] multipliers, GenericStack[] outputs) {
        this.pattern = pattern;
        this.slots = slots;
        this.multipliers = multipliers;
        this.outputs = outputs;
        BigInteger in = BigInteger.ZERO, out = BigInteger.ZERO;
        for (int i = 0; i < slots.length; i++) {
            var stack = slots[i];
            long amount = KeyAmounts.multiply(stack.what(), stack.amount(), multipliers[i]);
            inputs.add(stack.what(), amount);
            delta.addTo(stack.what(), -amount);
            in = in.add(BigInteger.valueOf(amount));
        }
        for (var stack : outputs) {
            produced.add(stack.what(), stack.amount());
            delta.addTo(stack.what(), stack.amount());
            out = out.add(BigInteger.valueOf(stack.amount()));
        }
        nonGrowing = out.compareTo(in) <= 0;
        retainedSlots = slots.length + outputs.length + inputs.size() + produced.size();
    }

    static @Nullable CraftingPatternStructure capture(IPatternDetails pattern) {
        if (!pattern.supportsStaticExecution() || pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern))
            return null;
        var raw = pattern.getInputs();
        var slots = new GenericStack[raw.length];
        var multipliers = new long[raw.length];
        for (int i = 0; i < raw.length; i++) {
            var options = raw[i].possibleInputs();
            if (raw[i].match() != IPatternDetails.IInput.Match.EXACT || options.length != 1 || options[0].amount() <= 0 || raw[i].getMultiplier() <= 0
                || raw[i].getRemainingKey(options[0].what()) != null) return null;
            slots[i] = options[0];
            multipliers[i] = raw[i].getMultiplier();
        }
        var outputs = pattern.getOutputs().toArray(GenericStack[]::new);
        for (var output : outputs) if (output.amount() <= 0) return null;
        return new CraftingPatternStructure(pattern, slots, multipliers, outputs);
    }

    boolean matches() {
        if (!pattern.supportsStaticExecution()) return false;
        var current = pattern.getInputs();
        if (current.length != slots.length) return false;
        for (int i = 0; i < current.length; i++) {
            var options = current[i].possibleInputs();
            if (current[i].match() != IPatternDetails.IInput.Match.EXACT || options.length != 1 || !slots[i].equals(options[0]) || multipliers[i] != current[i].getMultiplier()
                || current[i].getRemainingKey(options[0].what()) != null) return false;
        }
        var currentOutputs = pattern.getOutputs();
        if (currentOutputs.size() != outputs.length) return false;
        if (currentOutputs instanceof ObjectArrayList<?> list) {
            Object[] elements = list.elements();
            for (int i = 0; i < outputs.length; i++) if (!outputs[i].equals(elements[i])) return false;
        } else if (currentOutputs instanceof RandomAccess) {
            for (int i = 0; i < outputs.length; i++) if (!outputs[i].equals(currentOutputs.get(i))) return false;
        } else {
            var iterator = currentOutputs.iterator();
            for (var output : outputs) if (!output.equals(iterator.next())) return false;
        }
        return true;
    }

    boolean consumes(AEKey key) {
        return inputs.get(key) > 0;
    }

    static final class Cache {
        private static final int MAX_ENTRIES = 4096, MAX_SLOTS = 131_072;
        private final Reference2ObjectLinkedOpenHashMap<IPatternDetails, CraftingPatternStructure> entries = new Reference2ObjectLinkedOpenHashMap<>();
        private int slots;

        synchronized @Nullable CraftingPatternStructure get(IPatternDetails pattern) {
            var result = entries.getAndMoveToLast(pattern);
            if (result != null && result.matches()) return result;
            if (result != null) {
                entries.remove(pattern);
                slots -= result.retainedSlots;
            }
            result = capture(pattern);
            if (result == null || result.retainedSlots > MAX_SLOTS) return result;
            int count = entries.size();
            while (count > 0 && (count >= MAX_ENTRIES || slots + result.retainedSlots > MAX_SLOTS)) {
                slots -= entries.removeFirst().retainedSlots;
                count--;
            }
            entries.put(pattern, result);
            slots += result.retainedSlots;
            return result;
        }
    }
}
