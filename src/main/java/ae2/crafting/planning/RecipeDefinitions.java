package ae2.crafting.planning;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.crafting.matching.MatchingMetrics;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Exact recipes in discovery order. Leaves have empty ranges and repeated slots retain their identity. */
public final class RecipeDefinitions {
    // Bounded pages keep material IDs and slot offsets contiguous without copying the captured prefix on growth.
    private static final int PAGE = 128;

    private static final class Materials {
        final AEKey[] keys = new AEKey[PAGE];
        final IPatternDetails[] patterns = new IPatternDetails[PAGE];
        final long[] outputs = new long[PAGE];
        final int[] offsets = new int[PAGE];
    }

    private static final class Inputs {
        final int[] ids = new int[PAGE];
        final GenericStack[] stacks = new GenericStack[PAGE];
        long[] multipliers;
    }

    private final List<Materials> materials;
    private final List<Inputs> inputs;
    private final IntArrayList dynamic;
    private final int size, inputCount;
    private final boolean distinct;
    final Map<AEKey, List<IPatternDetails>> candidates;

    private RecipeDefinitions(Builder builder, Map<AEKey, List<IPatternDetails>> candidates) {
        this.candidates = Collections.unmodifiableMap(candidates);
        size = builder.size;
        inputCount = builder.inputCount;
        materials = builder.materials;
        inputs = builder.inputs;
        dynamic = builder.dynamic;
        distinct = builder.distinct;
    }

    public int inputCount() { return inputCount; }
    public int size() { return size; }
    public AEKey key(int id) { return materials.get(id / PAGE).keys[id % PAGE]; }
    public IPatternDetails pattern(int id) { return materials.get(id / PAGE).patterns[id % PAGE]; }
    public long outputAmount(int id) { return materials.get(id / PAGE).outputs[id % PAGE]; }
    public int inputOffset(int id) { return id == size ? inputCount : materials.get(id / PAGE).offsets[id % PAGE]; }
    public int slots(int id) { return inputOffset(id + 1) - inputOffset(id); }
    public int dependency(int id, int slot) { return edgeMaterial(inputOffset(id) + slot); }

    public long inputUnit(int index) {
        return inputs.get(index / PAGE).stacks[index % PAGE].amount();
    }

    public long inputMultiplier(int index) {
        return quantity(inputs.get(index / PAGE).multipliers, index);
    }

    private static long quantity(long[] values, int index) {
        return values == null ? 1 : values[index % PAGE] + 1;
    }

    public boolean distinctInputs() { return distinct; }
    public int edgeMaterial(int edge) { return inputs.get(edge / PAGE).ids[edge % PAGE]; }
    public boolean immutable() { return dynamic.isEmpty(); }
    /** A request caches the active slot range. Live callbacks are read again after a slice boundary. */
    final class Validation {
        private int recipe, start, length, slot;
        private Materials row;
        private int index;
        private Inputs page;
        private int pageIndex = -1;
        private IPatternDetails.IInput[] live;

        boolean complete() { return recipe == dynamic.size(); }
        void pause() { live = null; }

        boolean advance(World world) {
            if (live == null) {
                int id = dynamic.getInt(recipe);
                row = materials.get(id / PAGE);
                index = id % PAGE;
                start = row.offsets[index];
                live = row.patterns[index].getInputs();
                length = inputOffset(id + 1) - start;
                if (live.length != length) return false;
            }
            if (slot == length) {
                var outputs = row.patterns[index].getOutputs();
                if (outputs.size() != 1) return false;
                var output = outputs.getFirst();
                if (output.amount() != row.outputs[index] || !row.keys[index].equals(output.what())) return false;
                recipe++;
                slot = 0;
                live = null;
                return true;
            }
            int position = start + slot;
            var input = live[slot++];
            var options = input.possibleInputs();
            int segment = position / PAGE;
            if (pageIndex != segment) {
                pageIndex = segment;
                page = inputs.get(segment);
            }
            int offset = position % PAGE;
            var expected = page.stacks[offset];
            MatchingMetrics.check();
            return input.match() == IPatternDetails.IInput.Match.EXACT && options.length == 1
                && (expected == options[0] || expected.equals(options[0]))
                && quantity(page.multipliers, offset) == input.getMultiplier()
                && input.getRemainingKey(expected.what()) == null && input.isValid(expected.what(), world);
        }
    }

    /** The snapshot relinquishes all buffers on publication to avoid a full copy on the tick thread. */
    static final class Builder {
        private final List<Materials> materials = new ArrayList<>();
        private final List<Inputs> inputs = new ArrayList<>();
        private final IntArrayList dynamic = new IntArrayList();
        private int size, inputCount, start;
        private boolean distinct = true;

        void input(int material, GenericStack stack, long multiplier, boolean repeated) {
            int slot = inputCount % PAGE;
            if (slot == 0) inputs.add(new Inputs());
            var page = inputs.getLast();
            page.ids[slot] = material;
            // The immutable stack carries the captured quantity and allows an identity check before value comparison.
            page.stacks[slot] = stack;
            if (multiplier != 1) {
                if (page.multipliers == null) page.multipliers = new long[PAGE];
                page.multipliers[slot] = multiplier - 1;
            }
            inputCount++;
            distinct &= !repeated;
        }

        void finishMaterial(AEKey key, IPatternDetails pattern, long amount) {
            if (pattern != null && !pattern.supportsStaticExecution()) dynamic.add(size);
            int index = size % PAGE;
            if (index == 0) materials.add(new Materials());
            var page = materials.getLast();
            page.keys[index] = key;
            page.patterns[index] = pattern;
            page.outputs[index] = amount;
            page.offsets[index] = start;
            start = inputCount;
            size++;
        }

        RecipeDefinitions seal(Map<AEKey, List<IPatternDetails>> candidates) {
            return new RecipeDefinitions(this, candidates);
        }
    }
}
