package ae2.parts.reporting;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ThroughputCacheTest {
    @Test
    void retainsNewestSixHundredSamplesAndExactWindowAverages() {
        var cache = new ThroughputCache();
        var random = new Random(947);
        long[] ticks = new long[2000];
        long[] amounts = new long[ticks.length];
        double[] rates = new double[600];
        int[] windows = {10, 20, 300, 3000};
        int count = 0;
        long now = 0;
        for (int i = 0; i < ticks.length; i++) {
            now += random.nextInt(101);
            long amount = random.nextLong() & Long.MAX_VALUE;
            cache.push(amount, now);
            if (now != 0 && (count == 0 || ticks[count - 1] != now)) {
                ticks[count] = now;
                amounts[count++] = amount;
            }
            assertEquals(Math.min(600, count), cache.size());
            for (int window : windows) {
                int used = 0;
                long cutoff = now - 20L * window;
                for (int j = count - 2; j >= Math.max(0, count - 600) && ticks[j] >= cutoff; j--) {
                    rates[used++] = (amounts[j + 1] - amounts[j]) / (double) (ticks[j + 1] - ticks[j]);
                }
                double expected = 0;
                for (int j = 0; j < used; j++) expected += rates[j] / used;
                assertEquals(expected, cache.averagePerTick(now, window));
            }
        }
    }

    @Test
    void ignoresDuplicateTicksAndIncludesTheExactCutoffAfterReset() {
        var cache = new ThroughputCache();
        for (int i = 1; i <= 700; i++) cache.push(i, i);
        cache.clear();
        cache.push(50, 0);
        assertEquals(0, cache.size());
        assertEquals(0.0, cache.averagePerTick(1, 1));
        cache.push(50, 1);
        cache.push(60, 1);
        cache.push(30, 21);
        assertEquals(2, cache.size());
        assertEquals(-1.0, cache.averagePerTick(21, 1));
        assertEquals(0.0, cache.averagePerTick(22, 1));
    }
}
