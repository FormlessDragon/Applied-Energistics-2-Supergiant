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
        StaticRecipe[] recipes;
    }

    private static final class Inputs {
        int[] ids;
        private boolean shared;
        private StaticRecipe anchor;

        Inputs(StaticRecipe anchor) {
            this.anchor = anchor;
            ids = anchor == null ? null : anchor.dependencies();
            shared = ids != null;
            if (!shared) ids = new int[PAGE];
        }

        void project(int slot, int material) {
            if (shared) {
                if (ids[slot] == material) return;
                ids = ids.clone();
                shared = false;
            }
            ids[slot] = material;
        }

        void seal() {
            if (anchor != null && !shared) anchor.publishDependencies(ids);
            anchor = null;
        }
        GenericStack[] stacks;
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

    private StaticRecipe recipe(int owner) {
        var rows = materials.get(owner / PAGE).recipes;
        return rows == null ? null : rows[owner % PAGE];
    }

    public long inputUnit(int owner, int index) {
        var shared = recipe(owner);
        if (shared != null) return shared.input(index - inputOffset(owner)).amount();
        return inputs.get(index / PAGE).stacks[index % PAGE].amount();
    }

    public long inputMultiplier(int owner, int index) {
        var shared = recipe(owner);
        if (shared != null) return shared.multiplier(index - inputOffset(owner));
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
        private int sharedPages;
        private long pageBytes;
        private final boolean measure = jdk.jfr.FlightRecorder.isInitialized()
            && jdk.jfr.EventType.getEventType(RequestTrace.class).isEnabled();

        long pageBytes() { return measure ? pageBytes : -1; }

        private void measured(long before) {
            long after = WorkerTrace.BuildStage.bytes();
            if (before < 0 || after < before) pageBytes = -1;
            else if (pageBytes >= 0) pageBytes += after - before;
        }

        int sharedPages() { return sharedPages; }
        int allocatedPages() { return inputs.size() - sharedPages; }
        long allocatedBytes() { return (long) allocatedPages() * PAGE * Integer.BYTES; }

        /** Static rows keep only request-specific material IDs in the slot pages. */
        void dependency(int material, boolean repeated, StaticRecipe anchor) {
            int slot = inputCount % PAGE;
            if (slot == 0) {
                long before = measure ? WorkerTrace.BuildStage.bytes() : 0;
                inputs.add(new Inputs(anchor));
                if (measure) measured(before);
            }
            var page = inputs.getLast();
            boolean copy = measure && page.shared && page.ids[slot] != material;
            long before = copy ? WorkerTrace.BuildStage.bytes() : 0;
            page.project(slot, material);
            if (copy) measured(before);
            if (slot == PAGE - 1) finishPage(page);
            inputCount++;
            distinct &= !repeated;
        }

        void input(int material, GenericStack stack, long multiplier, boolean repeated) {
            dependency(material, repeated, null);
            int slot = (inputCount - 1) % PAGE;
            var page = inputs.getLast();
            if (page.stacks == null) {
                long before = measure ? WorkerTrace.BuildStage.bytes() : 0;
                page.stacks = new GenericStack[PAGE];
                if (measure) measured(before);
            }
            page.stacks[slot] = stack;
            if (multiplier != 1) {
                if (page.multipliers == null) {
                    long before = measure ? WorkerTrace.BuildStage.bytes() : 0;
                    page.multipliers = new long[PAGE];
                    if (measure) measured(before);
                }
                page.multipliers[slot] = multiplier - 1;
            }
        }

        void share(StaticRecipe recipe) {
            if (recipe.size() != inputCount - start) throw new IllegalStateException("Recipe slot mismatch");
            row = recipe;
        }

        private StaticRecipe row;

        void finishMaterial(AEKey key, IPatternDetails pattern, long amount) {
            if (pattern != null && !pattern.supportsStaticExecution()) dynamic.add(size);
            int index = size % PAGE;
            if (index == 0) materials.add(new Materials());
            var page = materials.getLast();
            if (row != null) {
                if (row.pattern() != pattern) throw new IllegalStateException("Recipe owner mismatch");
                if (page.recipes == null) page.recipes = new StaticRecipe[PAGE];
                page.recipes[index] = row;
                row = null;
            }
            page.keys[index] = key;
            page.patterns[index] = pattern;
            page.outputs[index] = amount;
            page.offsets[index] = start;
            start = inputCount;
            size++;
        }

        private void finishPage(Inputs page) {
            if (page.shared) sharedPages++;
            page.seal();
        }

        RecipeDefinitions seal(Map<AEKey, List<IPatternDetails>> candidates) {
            if (inputCount % PAGE != 0) finishPage(inputs.getLast());
            return new RecipeDefinitions(this, candidates);
        }
    }
}
