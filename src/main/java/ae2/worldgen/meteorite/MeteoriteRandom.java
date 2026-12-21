package ae2.worldgen.meteorite;

import java.util.Random;

/**
 * Server-thread placement RNG with the same 48-bit state transition as {@link Random}.
 * The checkpoint excludes the Gaussian cache, which meteorite generation never uses.
 */
final class MeteoriteRandom extends Random {
    private static final long MULTIPLIER = 0x5DEECE66DL;
    private static final long MASK = (1L << 48) - 1;
    private long state;

    MeteoriteRandom(long seed) {
        super(seed);
    }

    @Override
    public void setSeed(long seed) {
        super.setSeed(seed);
        state = (seed ^ MULTIPLIER) & MASK;
    }

    @Override
    protected int next(int bits) {
        state = (state * MULTIPLIER + 11) & MASK;
        return (int) (state >>> (48 - bits));
    }

    long state() {
        return state;
    }

    static MeteoriteRandom restore(long state) {
        if ((state & ~MASK) != 0) {
            throw new IllegalArgumentException("Invalid 48-bit meteorite random state");
        }
        return new MeteoriteRandom(state ^ MULTIPLIER);
    }
}
