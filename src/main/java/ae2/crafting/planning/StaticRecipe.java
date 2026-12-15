package ae2.crafting.planning;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.GenericStack;

/** Network-owned exact recipe. Only immutable stacks and quantities cross request boundaries. */
public final class StaticRecipe {
    private final IPatternDetails pattern;
    private final GenericStack output;
    private final GenericStack[] inputs;
    private final long[] multipliers;
    private final Object generation;
    private final int[] symbols;

    /** One bounded hint per network row. Readers compare every projected ID before reuse. */
    private volatile int[] dependencies;

    int[] dependencies() { return dependencies; }
    void publishDependencies(int[] page) { dependencies = page; }

    public Object generation() { return generation; }
    public int symbol(int slot) { return symbols[slot]; }

    private StaticRecipe(Builder builder) {
        generation = builder.generation;
        symbols = builder.symbols;
        pattern = builder.pattern;
        output = builder.output;
        inputs = builder.inputs;
        multipliers = builder.multipliers;
    }

    public IPatternDetails pattern() { return pattern; }
    public GenericStack output() { return output; }
    int size() { return inputs.length; }
    GenericStack input(int slot) { return inputs[slot]; }
    long multiplier(int slot) { return multipliers == null ? 1 : multipliers[slot] + 1; }

    /** Filled by normal budgeted slot visits. Only a complete row can transfer ownership. */
    static final class Builder {
        private final IPatternDetails pattern;
        private final GenericStack output;
        private GenericStack[] inputs;
        private long[] multipliers;
        private int size;

        private final Object generation;
        private final int[] symbols;

        Builder(IPatternDetails pattern, GenericStack output, int slots, Object generation) {
            this.generation = generation;
            symbols = new int[slots];
            this.pattern = pattern;
            this.output = output;
            inputs = new GenericStack[slots];
        }

        void append(GenericStack input, long multiplier, int symbol) {
            symbols[size] = symbol;
            inputs[size] = input;
            if (multiplier != 1 && multipliers == null) {
                multipliers = new long[inputs.length];
            }
            if (multipliers != null) multipliers[size] = multiplier - 1;
            size++;
        }

        StaticRecipe seal() {
            if (size != inputs.length) throw new IllegalStateException("Incomplete static recipe");
            var result = new StaticRecipe(this);
            inputs = null;
            multipliers = null;
            return result;
        }
    }
}
