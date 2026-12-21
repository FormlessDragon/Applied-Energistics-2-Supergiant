package ae2.worldgen.meteorite;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MeteoriteRandomTest {
    @Test
    void checkpointsPreserveTheChunkSequenceAcrossSeedOverflowAndReseeding() {
        for (long seed : new long[]{0, -1, 17, Long.MIN_VALUE, Long.MAX_VALUE,
            Long.MAX_VALUE + 341873128712L * 239 - 132897987541L * 41}) {
            var reference = new Random(seed);
            var placement = new MeteoriteRandom(seed);
            for (int i = 0; i < 128; i++) {
                assertEquals(reference.nextBoolean(), placement.nextBoolean());
                assertEquals(reference.nextInt(16), placement.nextInt(16));
                assertEquals(reference.nextInt(5), placement.nextInt(5));
                placement = MeteoriteRandom.restore(placement.state());
                assertEquals(reference.nextFloat(), placement.nextFloat());
                assertEquals(reference.nextInt(3), placement.nextInt(3));
                assertEquals(reference.nextInt(1), placement.nextInt(1));
                assertEquals(reference.nextDouble(), placement.nextDouble());
                placement = MeteoriteRandom.restore(placement.state());
                assertEquals(reference.nextLong(), placement.nextLong());
            }
            placement.setSeed(~seed);
            assertEquals(new Random(~seed).nextLong(), placement.nextLong());
        }
    }

    @Test
    void boundedDrawCheckpointsIncludeRejectedSamples() {
        int bound = (1 << 30) + 1;
        // The first 31-bit draw is outside the acceptable range for this bound.
        assertTrue((new Random(0).nextInt() >>> 1) >= bound);
        var reference = new Random(0);
        var placement = new MeteoriteRandom(0);
        assertEquals(reference.nextInt(bound), placement.nextInt(bound));
        assertEquals(reference.nextLong(), MeteoriteRandom.restore(placement.state()).nextLong());
    }

    @Test
    void onlyUnsigned48BitStatesAreValid() {
        for (long state : new long[]{0, 1, (1L << 48) - 1}) {
            assertEquals(state, MeteoriteRandom.restore(state).state());
        }
        for (long invalid : new long[]{-1, 1L << 48, Long.MIN_VALUE, Long.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> MeteoriteRandom.restore(invalid));
        }
    }
}
