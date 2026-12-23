package ae2.api.stacks;

import ae2.api.config.FuzzyMode;
import com.google.common.annotations.VisibleForTesting;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.AbstractCollection;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Consumer;
import java.util.function.ObjLongConsumer;

/** All variants of one primary key. Keep the common single-key case inline, including damageable items. */
final class VariantCounter implements Iterable<Object2LongMap.Entry<AEKey>>, ObjLongConsumer<AEKey> {
    private final KeyCounter.OverflowPolicy overflowPolicy;
    private @Nullable AEKey singleKey;
    private long singleAmount;
    private @Nullable AEKey2LongMap records;

    VariantCounter(KeyCounter.OverflowPolicy overflowPolicy) {
        this.overflowPolicy = overflowPolicy;
    }

    @VisibleForTesting
    @Nullable AEKey2LongMap getRecords() {
        return records;
    }

    long get(AEKey key) {
        return records != null ? records.getLong(key) : key.equals(singleKey) ? singleAmount : 0;
    }

    void add(AEKey key, long amount) {
        if (records == null) {
            if (singleKey == null) {
                singleKey = key;
                singleAmount = amount;
                return;
            }
            if (singleKey.equals(key)) {
                if (overflowPolicy == KeyCounter.OverflowPolicy.REJECT) {
                    singleAmount = KeyAmounts.add(key, singleAmount, amount);
                } else {
                    long result = singleAmount + amount;
                    if (overflowPolicy == KeyCounter.OverflowPolicy.SATURATE
                        && ((singleAmount ^ result) & (amount ^ result)) < 0) {
                        result = amount < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
                    }
                    singleAmount = result;
                }
                return;
            }
        }

        var map = writableMap(key);
        long previous = map.addTo(key, amount);
        if (overflowPolicy == KeyCounter.OverflowPolicy.WRAP) return;
        long result = previous + amount;
        if (((previous ^ result) & (amount ^ result)) < 0) {
            if (overflowPolicy == KeyCounter.OverflowPolicy.REJECT) {
                // Only an existing key can overflow. Restore its amount before reporting the failure.
                map.put(key, previous);
                KeyAmounts.add(key, previous, amount);
            } else {
                map.put(key, amount < 0 ? Long.MIN_VALUE : Long.MAX_VALUE);
            }
        }
    }

    long set(AEKey key, long amount) {
        if (records == null && (singleKey == null || singleKey.equals(key))) {
            long previous = singleAmount;
            singleKey = key;
            singleAmount = amount;
            return previous;
        }
        return writableMap(key).put(key, amount);
    }

    private AEKey2LongMap writableMap(AEKey key) {
        if (records == null) {
            records = singleKey.getFuzzySearchMaxValue() > 0 || key.getFuzzySearchMaxValue() > 0
                ? FuzzySearch.createMap2Long() : new AEKey2LongMap.OpenHashMap(2);
            records.put(singleKey, singleAmount);
            singleKey = null;
            singleAmount = 0;
        } else if (records instanceof AEKey2LongMap.OpenHashMap plain && key.getFuzzySearchMaxValue() > 0) {
            // A Forge item's maximum damage can depend on the stack's NBT, not just the item.
            var sorted = FuzzySearch.createMap2Long();
            plain.forEachEntry(sorted::put);
            records = sorted;
        }
        return records;
    }

    void remove(AEKey key) {
        if (records != null) records.removeLong(key);
        else if (key.equals(singleKey)) clear();
    }

    void addAll(VariantCounter other) {
        other.forEachEntry(this);
    }

    /** Reuse the target group as the accumulator instead of allocating one callback per group and subnet. */
    @Override
    public void accept(AEKey key, long amount) {
        add(key, amount);
    }

    void removeAll(VariantCounter other) {
        other.forEachEntry((key, amount) -> {
            if (amount == Long.MIN_VALUE) {
                if (overflowPolicy == KeyCounter.OverflowPolicy.REJECT) KeyAmounts.subtract(key, 0, amount);
                add(key, Long.MAX_VALUE);
            } else {
                add(key, -amount);
            }
        });
    }

    void invert() {
        forEachEntry((key, amount) -> set(key, overflowPolicy == KeyCounter.OverflowPolicy.REJECT
            ? KeyAmounts.subtract(key, 0, amount) : amount == Long.MIN_VALUE ? Long.MAX_VALUE : -amount));
    }

    @Override
    public void forEach(Consumer<? super Object2LongMap.Entry<AEKey>> action) {
        if (records != null) Object2LongMaps.fastForEach(records, action);
        else if (singleKey != null) action.accept(new SingleEntry(singleKey));
    }

    void forEachEntry(ObjLongConsumer<? super AEKey> action) {
        if (records != null) records.forEachEntry(action);
        else if (singleKey != null) action.accept(singleKey, singleAmount);
    }

    boolean anyMatch(KeyCounter.EntryPredicate test) {
        if (records == null) return singleKey != null && test.test(singleKey, singleAmount);
        if (records instanceof AEKey2LongMap.OpenHashMap plain) return plain.anyMatch(test);
        for (var it = Object2LongMaps.fastIterator(records); it.hasNext(); ) {
            var entry = it.next();
            if (test.test(entry.getKey(), entry.getLongValue())) return true;
        }
        return false;
    }

    int size() {
        return records != null ? records.size() : singleKey == null ? 0 : 1;
    }

    boolean isEmpty() {
        return records != null ? records.isEmpty() : singleKey == null;
    }

    void reset() {
        if (records == null) singleAmount = 0;
        else if (records instanceof AEKey2LongMap.OpenHashMap plain) plain.resetAmounts();
        else {
            for (var it = Object2LongMaps.fastIterator(records); it.hasNext(); ) it.next().setValue(0L);
        }
    }

    void clear() {
        if (records != null) records.clear();
        singleKey = null;
        singleAmount = 0;
    }

    void removeZeros() {
        if (records == null) {
            if (singleAmount == 0) singleKey = null;
            return;
        }
        // Most resets refill every key. An open table can check this without creating a removal iterator.
        if (records instanceof AEKey2LongMap.OpenHashMap plain && !plain.containsValue(0L)) return;
        for (var it = Object2LongMaps.fastIterator(records); it.hasNext(); ) {
            if (it.next().getLongValue() == 0) it.remove();
        }
    }

    boolean isPositiveSingle() {
        return records == null && singleKey != null && singleAmount > 0;
    }

    VariantCounter copy(KeyCounter.OverflowPolicy policy) {
        var result = new VariantCounter(policy);
        if (records == null) {
            result.singleKey = singleKey;
            result.singleAmount = singleAmount;
        } else if (records.size() < 2) {
            forEachEntry(result::set);
        } else if (records instanceof AEKey2LongMap.OpenHashMap plain) {
            result.records = plain.copy();
        } else {
            result.records = ((AEKey2LongMap.AVLTreeMap) records).clone();
        }
        return result;
    }

    @Nullable VariantCounter copyPositive(KeyCounter.OverflowPolicy policy) {
        if (records == null) return isPositiveSingle() ? copy(policy) : null;
        if (records instanceof AEKey2LongMap.OpenHashMap plain) {
            AEKey2LongMap.OpenHashMap copied;
            if (plain.isOversized()) {
                copied = plain.copyPositive(plain.size());
                if (copied.isEmpty()) return null;
            } else {
                int positive = plain.countPositive();
                if (positive == 0) return null;
                if (positive == plain.size()) return copy(policy);
                copied = plain.copyPositive(positive);
            }
            var result = new VariantCounter(policy);
            if (copied.size() > 1) result.records = copied;
            else copied.forEachEntry(result::set);
            return result;
        }
        int positive = 0;
        for (var it = Object2LongMaps.fastIterator(records); it.hasNext(); ) {
            if (it.next().getLongValue() > 0) positive++;
        }
        if (positive == 0) return null;
        if (positive == records.size()) return copy(policy);
        var result = new VariantCounter(policy);
        records.forEachEntry((key, amount) -> {
            if (amount > 0) result.set(key, amount);
        });
        return result;
    }

    void forEachFuzzy(AEKey filter, FuzzyMode mode, ObjLongConsumer<? super AEKey> action) {
        if (FuzzySearch.matchesAll(filter, mode)) {
            forEachEntry(action);
        } else if (records == null) {
            if (singleKey != null && FuzzySearch.damaged(singleKey, mode) == FuzzySearch.damaged(filter, mode)) {
                action.accept(singleKey, singleAmount);
            }
        } else if (records instanceof AEKey2LongMap.AVLTreeMap sorted) {
            boolean head = FuzzySearch.damaged(filter, mode);
            var range = head ? sorted : FuzzySearch.partition(sorted, filter, mode);
            for (var it = Object2LongMaps.fastIterator(range); it.hasNext(); ) {
                var entry = it.next();
                if (head && !FuzzySearch.damaged(entry.getKey(), mode)) break;
                action.accept(entry.getKey(), entry.getLongValue());
            }
        } else if (!FuzzySearch.damaged(filter, mode)) {
            records.forEachEntry(action);
        }
    }

    Collection<Object2LongMap.Entry<AEKey>> findFuzzy(AEKey filter, FuzzyMode mode) {
        // Views borrowed before an inline or unordered group is promoted must follow its new backing map.
        if (records instanceof AEKey2LongMap.AVLTreeMap sorted) {
            return FuzzySearch.matchesAll(filter, mode) ? sorted.object2LongEntrySet()
                : FuzzySearch.partition(sorted, filter, mode).object2LongEntrySet();
        }
        return new AbstractCollection<>() {
            private boolean includesSingle() {
                return singleKey != null && FuzzySearch.matches(singleKey, filter, mode);
            }

            private Object2LongMap<AEKey> matches() {
                if (FuzzySearch.matchesAll(filter, mode)) return records;
                if (records instanceof AEKey2LongMap.AVLTreeMap sorted) return FuzzySearch.partition(sorted, filter, mode);
                return FuzzySearch.damaged(filter, mode) ? Object2LongMaps.emptyMap() : records;
            }

            @Override
            public int size() {
                return records != null ? matches().size() : includesSingle() ? 1 : 0;
            }

            @Override
            public @NotNull Iterator<Object2LongMap.Entry<AEKey>> iterator() {
                // A public view must return independent, writable entries, not a reused fast-iterator cursor.
                if (records != null) return matches().object2LongEntrySet().iterator();
                return includesSingle() ? new SingleEntry(singleKey) : Collections.emptyIterator();
            }
        };
    }

    @Override
    public @NotNull Iterator<Object2LongMap.Entry<AEKey>> iterator() {
        if (records != null) return Object2LongMaps.fastIterator(records);
        return singleKey == null ? Collections.emptyIterator() : new SingleEntry(singleKey);
    }

    /** One live entry doubles as its iterator, so borrowing an entry never forces the group into a map. */
    private final class SingleEntry implements Object2LongMap.Entry<AEKey>, Iterator<Object2LongMap.Entry<AEKey>> {
        private final AEKey key;
        private boolean consumed;
        private boolean removable;

        private SingleEntry(AEKey key) {
            this.key = key;
        }

        @Override
        public AEKey getKey() {
            return key;
        }

        @Override
        public long getLongValue() {
            return get(key);
        }

        @Override
        public long setValue(long value) {
            return set(key, value);
        }

        @Override
        public boolean hasNext() {
            return !consumed;
        }

        @Override
        public Object2LongMap.Entry<AEKey> next() {
            if (consumed) throw new NoSuchElementException();
            consumed = removable = true;
            return this;
        }

        @Override
        public void remove() {
            if (!removable) throw new IllegalStateException();
            VariantCounter.this.remove(key);
            removable = false;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Map.Entry<?, ?> entry && key.equals(entry.getKey())
                && entry.getValue() instanceof Long value && getLongValue() == value;
        }

        @Override
        public int hashCode() {
            return key.hashCode() ^ Long.hashCode(getLongValue());
        }
    }
}
