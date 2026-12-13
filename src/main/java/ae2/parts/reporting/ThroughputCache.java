package ae2.parts.reporting;

import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;

final class ThroughputCache {
    private static final int MAX_SIZE = 600;
    private final LongArrayList timestamps = new LongArrayList();
    private final DoubleArrayList rates = new DoubleArrayList();
    private int newest = -1;
    private long lastAmount;

    public int size() {
        return timestamps.size();
    }

    public void push(long amount, long timestamp) {
        if (timestamp == 0) {
            return;
        }
        if (newest >= 0) {
            long previous = timestamps.getLong(newest);
            if (previous == timestamp) return;
            // Each interval is stored on its older endpoint, so overwriting the oldest sample
            // also discards exactly the interval that just left the history.
            rates.set(newest, (amount - lastAmount) / (double) (timestamp - previous));
        }
        lastAmount = amount;
        newest = newest == MAX_SIZE - 1 ? 0 : newest + 1;
        if (newest == timestamps.size()) {
            timestamps.add(timestamp);
            rates.add(0);
        } else {
            timestamps.set(newest, timestamp);
        }
    }

    public void clear() {
        timestamps.clear();
        rates.clear();
        newest = -1;
    }

    public double averagePerTick(long now, int timeLimitSeconds) {
        long timeLimit = now - timeLimitSeconds * 20L;
        long[] ticks = timestamps.elements();
        int size = timestamps.size();
        if (size < 2 || ticks[newest] < timeLimit) return 0;
        int index = newest;
        int intervals = 0;
        int count = 0;
        while (intervals < size - 1) {
            int older = index == 0 ? MAX_SIZE - 1 : index - 1;
            if (ticks[older] < timeLimit) break;
            if (ticks[index] != -1) count++;
            index = older;
            intervals++;
        }
        if (count == 0) return 0;
        // Divide each rate before adding it, in newest-first order, to preserve rounding.
        double[] values = rates.elements();
        double average = 0;
        index = newest;
        for (int i = 0; i < intervals; i++) {
            int older = index == 0 ? MAX_SIZE - 1 : index - 1;
            if (ticks[index] != -1) average += values[older] / count;
            index = older;
        }
        return average;
    }
}
