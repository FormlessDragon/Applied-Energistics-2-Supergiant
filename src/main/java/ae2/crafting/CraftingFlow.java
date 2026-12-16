package ae2.crafting;

import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntArrays;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.util.Arrays;

/**
 * Immutable, sparse prefix requirements for an exact sequence of processing crafts.
 */
final class CraftingFlow {
    static final CraftingFlow EMPTY = new CraftingFlow(new int[0], new long[0], new long[0], new long[0]);
    final int[] keys;
    final long[] delta;
    final long[] peak;
    final long[] rise;

    private CraftingFlow(int[] keys, long[] delta, long[] peak, long[] rise) {
        this.keys = keys;
        this.delta = delta;
        this.peak = peak;
        this.rise = rise;
    }

    static CraftingFlow of(Index index, AEKey2LongMap delta, KeyCounter peak) {
        var ids = new IntArrayList(delta.size());
        delta.forEachEntry((key, amount) -> ids.add(index.id(key)));
        int size = ids.size();
        int[] keys = ids.toIntArray();
        IntArrays.quickSort(keys);
        long[] changes = new long[size], requirements = new long[size], rises = new long[size];
        Object[] materials = index.keys.elements();
        for (int i = 0; i < size; i++) {
            var key = (AEKey) materials[keys[i]];
            changes[i] = delta.getLong(key);
            requirements[i] = Math.max(0, peak.get(key));
            rises[i] = Math.max(0, changes[i]);
        }
        return new CraftingFlow(keys, changes, requirements, rises);
    }

    static CraftingFlow append(Index index, CraftingFlow left, CraftingFlow right, long times) {
        if (times <= 0) throw new IllegalArgumentException("Non-positive flow repetition");
        if (right.keys.length == 0) return left;
        if (left.keys.length == 0 && times == 1) return right;
        if (times == 1 && Arrays.equals(left.keys, right.keys)) {
            // Consecutive passes on a stable component usually touch exactly the same keys.
            // The sorted key array belongs to an immutable summary and can be shared.
            int size = left.keys.length;
            long[] delta = new long[size], peak = new long[size], rise = new long[size];
            Object[] materials = index.keys.elements();
            for (int i = 0; i < size; i++) {
                var key = (AEKey) materials[left.keys[i]];
                long before = left.delta[i];
                peak[i] = Math.max(left.peak[i], KeyAmounts.subtract(key, right.peak[i], before));
                rise[i] = Math.max(left.rise[i], KeyAmounts.add(key, before, right.rise[i]));
                delta[i] = KeyAmounts.add(key, before, right.delta[i]);
            }
            return new CraftingFlow(left.keys, delta, peak, rise);
        }
        int a = 0, b = 0, size = 0;
        while (a < left.keys.length || b < right.keys.length) {
            if (b == right.keys.length || a < left.keys.length && left.keys[a] < right.keys[b]) a++;
            else if (a == left.keys.length || right.keys[b] < left.keys[a]) b++;
            else {
                a++;
                b++;
            }
            size++;
        }
        int[] keys = new int[size];
        long[] delta = new long[size], peak = new long[size], rise = new long[size];
        Object[] materials = index.keys.elements();
        a = 0;
        b = 0;
        for (int i = 0; i < size; i++) {
            int id = b == right.keys.length ? left.keys[a]
                : a == left.keys.length ? right.keys[b] : Math.min(left.keys[a], right.keys[b]);
            var key = (AEKey) materials[id];
            long before = a < left.keys.length && left.keys[a] == id ? left.delta[a] : 0;
            long initialRise = a < left.keys.length && left.keys[a] == id ? left.rise[a] : 0;
            long initial = a < left.keys.length && left.keys[a] == id ? left.peak[a++] : 0;
            long change = b < right.keys.length && right.keys[b] == id ? right.delta[b] : 0;
            long nextRise = b < right.keys.length && right.keys[b] == id ? right.rise[b] : 0;
            long need = b < right.keys.length && right.keys[b] == id ? right.peak[b++] : 0;
            long loss = change < 0 ? KeyAmounts.subtract(key, 0, change) : 0;
            need = KeyAmounts.add(key, need, KeyAmounts.multiply(key, loss, times - 1));
            keys[i] = id;
            peak[i] = Math.max(initial, KeyAmounts.subtract(key, need, before));
            delta[i] = KeyAmounts.add(key, before, KeyAmounts.multiply(key, change, times));
            long gain = change > 0 ? KeyAmounts.multiply(key, change, times - 1) : 0;
            rise[i] = Math.max(initialRise, KeyAmounts.add(key, before, KeyAmounts.add(key, nextRise, gain)));
        }
        return new CraftingFlow(keys, delta, peak, rise);
    }

    static final class Index {
        final ObjectArrayList<AEKey> keys = new ObjectArrayList<>();
        private final Object2IntOpenHashMap<AEKey> ids = new Object2IntOpenHashMap<>();

        Index() {
            ids.defaultReturnValue(-1);
        }

        int id(AEKey key) {
            int id = ids.getInt(key);
            if (id < 0) {
                id = keys.size();
                ids.put(key, id);
                keys.add(key);
            }
            return id;
        }
    }

    /**
     * Reusable scratch state; frozen summaries own their arrays and never borrow this storage.
     */
    static final class Builder {
        private final Index index;
        long[] delta = new long[0], peak = new long[0], rise = new long[0];
        private int[] stamps = new int[0], touched = new int[0];
        private int epoch = 1, size;

        Builder(Index index) {
            this.index = index;
        }

        void clear() {
            size = 0;
            if (++epoch == 0) {
                Arrays.fill(stamps, 0);
                epoch = 1;
            }
        }

        private void ensureCapacity() {
            int count = index.keys.size();
            if (count <= delta.length) return;
            int capacity = Math.max(count, Math.max(16, delta.length * 2));
            delta = Arrays.copyOf(delta, capacity);
            peak = Arrays.copyOf(peak, capacity);
            rise = Arrays.copyOf(rise, capacity);
            stamps = Arrays.copyOf(stamps, capacity);
            touched = Arrays.copyOf(touched, capacity);
        }

        private void append(int id, long change, long need, long nextRise, long times, Object[] materials) {
            if (stamps[id] != epoch) {
                stamps[id] = epoch;
                touched[size++] = id;
                if (times == 1) {
                    delta[id] = change;
                    peak[id] = need;
                    rise[id] = nextRise;
                    return;
                }
                delta[id] = peak[id] = rise[id] = 0;
            }
            var key = (AEKey) materials[id];
            if (times == 1) {
                long before = delta[id];
                peak[id] = Math.max(peak[id], KeyAmounts.subtract(key, need, before));
                rise[id] = Math.max(rise[id], KeyAmounts.add(key, before, nextRise));
                delta[id] = KeyAmounts.add(key, before, change);
                return;
            }
            long loss = change < 0 ? KeyAmounts.subtract(key, 0, change) : 0;
            need = KeyAmounts.add(key, need, KeyAmounts.multiply(key, loss, times - 1));
            peak[id] = Math.max(peak[id], KeyAmounts.subtract(key, need, delta[id]));
            long gain = change > 0 ? KeyAmounts.multiply(key, change, times - 1) : 0;
            rise[id] = Math.max(rise[id], KeyAmounts.add(key, delta[id], KeyAmounts.add(key, nextRise, gain)));
            delta[id] = KeyAmounts.add(key, delta[id], KeyAmounts.multiply(key, change, times));
        }

        void append(CraftingFlow flow, long times) {
            if (times <= 0) throw new IllegalArgumentException("Non-positive flow repetition");
            ensureCapacity();
            Object[] materials = index.keys.elements();
            for (int i = 0; i < flow.keys.length; i++)
                append(flow.keys[i], flow.delta[i], flow.peak[i], flow.rise[i], times, materials);
        }

        void append(Builder flow, long times) {
            if (times <= 0 || flow == this) throw new IllegalArgumentException("Invalid flow composition");
            ensureCapacity();
            Object[] materials = index.keys.elements();
            for (int i = 0; i < flow.size; i++) {
                int id = flow.touched[i];
                append(id, flow.delta[id], flow.peak[id], flow.rise[id], times, materials);
            }
        }

        CraftingFlow freeze() {
            int[] keys = Arrays.copyOf(touched, size);
            IntArrays.quickSort(keys);
            long[] changes = new long[size], requirements = new long[size], rises = new long[size];
            for (int i = 0; i < size; i++) {
                int id = keys[i];
                changes[i] = delta[id];
                requirements[i] = peak[id];
                rises[i] = rise[id];
            }
            return new CraftingFlow(keys, changes, requirements, rises);
        }
    }

}
